package com.vrcam.osvplayer;

import android.util.Log;

import com.hierynomus.msdtyp.AccessMask;
import com.hierynomus.msdtyp.FileTime;
import com.hierynomus.msfscc.FileAttributes;
import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation;
import com.hierynomus.mserref.NtStatus;
import com.hierynomus.mssmb2.SMB2CreateDisposition;
import com.hierynomus.mssmb2.SMB2CreateOptions;
import com.hierynomus.mssmb2.SMB2ShareAccess;
import com.hierynomus.mssmb2.SMBApiException;
import com.hierynomus.smbj.SMBClient;
import com.hierynomus.smbj.SmbConfig;
import com.hierynomus.smbj.auth.AuthenticationContext;
import com.hierynomus.smbj.connection.Connection;
import com.hierynomus.smbj.session.Session;
import com.hierynomus.smbj.share.DiskShare;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import com.rapid7.client.dcerpc.mssrvs.ServerService;
import com.rapid7.client.dcerpc.mssrvs.dto.NetShareInfo0;
import com.rapid7.client.dcerpc.mssrvs.dto.NetShareInfo1;
import com.rapid7.client.dcerpc.transport.RPCTransport;
import com.rapid7.client.dcerpc.transport.SMBTransportFactories;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;

/**
 * SMB2/3 browse + ranged read via open-source smbj (hierynomus).
 */
public final class SmbRepository {
    private static final String TAG = "OsvSmb";
    private static final SmbRepository INSTANCE = new SmbRepository();
    /** Extra TCP pipes opened after the first (does not block start). */
    private static final int EXTRA_PLAY_PIPES = 3;
    private static final long BIG_FILE_FOR_MULTI_PIPE = 32L * 1024 * 1024;
    /** A delete can hit STATUS_SHARING_VIOLATION while a play pipe is still closing. */
    private static final int DELETE_SHARING_RETRIES = 8;
    private static final long DELETE_RETRY_DELAY_MS = 200L;
    /** {@link PlayPipe#close()} runs on helper threads; the delete path waits for them. */
    private static final Object PIPE_CLOSE_LOCK = new Object();
    private static int sPipesClosing = 0;

    public static SmbRepository get() {
        return INSTANCE;
    }

    private final Object lock = new Object();
    /** Directory / share RPCs. Not the lock {@link #isConnected()} used to take. */
    private final Object browseIo = new Object();
    private SMBClient client;
    private volatile Connection connection;
    private Session session;
    /** Separate fat-pipe session for media reads. Browse stays on 1MB so SRVSVC works. */
    private SMBClient playClient;
    private Connection playConnection;
    private Session playSession;
    /** Host exactly as entered (may be "ip:port"); identity for credentials/favorites/state. */
    private String host;
    /** Address + TCP port used by smbj, split from {@link #host}. */
    private String address;
    private int port = SmbNetwork.DEFAULT_SMB_PORT;
    private String username;
    private String password = "";
    private String domain = "";
    /** True after a successful login until the user explicitly {@link #disconnect()}s. */
    private boolean sessionWanted;
    private DiskShare openShare;
    private String openShareName;
    private volatile int maxReadSize = 1024 * 1024;
    private volatile int playMaxReadSize = 8 * 1024 * 1024;
    /** Config that successfully opened a play pipe (reused for lazy extras). */
    private volatile SmbConfig playPipeConfig;
    private final ExecutorService pipeExpandPool = Executors.newFixedThreadPool(3, r -> {
        Thread t = new Thread(r, "osv-smb-pipe");
        t.setDaemon(true);
        return t;
    });

    private SmbRepository() {}

    /** Best read size for streaming (prefer play session). */
    public int getMaxReadSize() {
        return Math.max(maxReadSize, playMaxReadSize);
    }

    private static SmbConfig browseConfig() {
        // 1MB keeps Windows named-pipe IOCTL / NetShareEnum working.
        // soTimeout 0: the packet reader treats a read timeout as a dead socket.
        // Playback uses other TCP pipes, so this browse socket sits idle; a 30s
        // timeout was closing it mid-video and the next open looked like a disconnect.
        return SmbConfig.builder()
                .withSocketFactory(SmbNetwork.lanSocketFactory(8000))
                .withBufferSize(1024 * 1024)
                .withEncryptData(false)
                .withSigningRequired(false)
                .withTimeout(30, TimeUnit.SECONDS)
                .withSoTimeout(0, TimeUnit.MILLISECONDS)
                .build();
    }

    private static SmbConfig playConfig() {
        // soTimeout 0: once the 20s cushion is full the play sockets sit idle.
        // A 30s read timeout was treated as a dead socket and closed the share.
        // Play and seek then failed until the video was opened again.
        return SmbConfig.builder()
                .withSocketFactory(SmbNetwork.lanSocketFactory(8000))
                .withBufferSize(8 * 1024 * 1024)
                .withEncryptData(false)
                .withSigningRequired(false)
                .withTimeout(30, TimeUnit.SECONDS)
                .withSoTimeout(0, TimeUnit.MILLISECONDS)
                .build();
    }

    public void connect(String host, String username, String password, String domain) throws IOException {
        synchronized (lock) {
            closeSocketsLocked();
            this.host = host != null ? host.trim() : "";
            // Manual add accepts "ip:port" in the same host field; keep the raw
            // string as the identity and only split it for the TCP connection.
            SmbNetwork.HostPort hp = SmbNetwork.parseHostPort(this.host);
            this.address = hp.address;
            this.port = hp.port;
            this.username = username != null ? username.trim() : "";
            this.password = password != null ? password : "";
            this.domain = domain != null ? domain.trim() : "";
            this.sessionWanted = true;
            try {
                client = new SMBClient(browseConfig());
                connection = client.connect(this.address, this.port);
                AuthenticationContext auth = new AuthenticationContext(
                        this.username, this.password.toCharArray(), this.domain);
                session = connection.authenticate(auth);
                try {
                    maxReadSize = connection.getNegotiatedProtocol().getMaxReadSize();
                } catch (Exception e) {
                    maxReadSize = 1024 * 1024;
                }
                if (maxReadSize <= 0) maxReadSize = 1024 * 1024;
                // Browse pipe uses 1MB; play session may still negotiate up to 8MB
                playMaxReadSize = Math.min(8 * 1024 * 1024, Math.max(maxReadSize, 1024 * 1024));
                Log.i(TAG, "connected to " + this.address + ":" + this.port
                        + " as " + this.username
                        + " browseMaxRead=" + maxReadSize
                        + " dialect=" + connection.getNegotiatedProtocol().getDialect());
            } catch (IOException e) {
                closeSocketsLocked();
                throw e;
            }
        }
    }

    /** Fat-pipe session for streaming reads only. */
    private Session ensurePlaySession() throws IOException {
        ensureSession();
        if (playSession != null && playConnection != null && playConnection.isConnected()) {
            return playSession;
        }
        closePlayLocked();
        Log.i(TAG, "creating play session to " + this.host);
        playClient = new SMBClient(playConfig());
        playConnection = playClient.connect(this.address, this.port);
        playSession = playConnection.authenticate(new AuthenticationContext(
                this.username, this.password.toCharArray(), this.domain));
        try {
            playMaxReadSize = playConnection.getNegotiatedProtocol().getMaxReadSize();
        } catch (Exception e) {
            playMaxReadSize = 8 * 1024 * 1024;
        }
        if (playMaxReadSize <= 0) playMaxReadSize = 8 * 1024 * 1024;
        if (playMaxReadSize > 8 * 1024 * 1024) playMaxReadSize = 8 * 1024 * 1024;
        Log.i(TAG, "play session ready maxRead=" + playMaxReadSize
                + " dialect=" + playConnection.getNegotiatedProtocol().getDialect());
        return playSession;
    }

    private void closePlayLocked() {
        try {
            if (playSession != null) playSession.close();
        } catch (Exception ignored) {
        }
        playSession = null;
        try {
            if (playConnection != null) playConnection.close();
        } catch (Exception ignored) {
        }
        playConnection = null;
        if (playClient != null) {
            try {
                playClient.close();
            } catch (Exception ignored) {
            }
        }
        playClient = null;
    }

    /** Lock-free so the UI thread is not stuck behind an in-flight directory listing. */
    public boolean isConnected() {
        Connection c = connection;
        if (c == null) return false;
        try {
            return c.isConnected();
        } catch (Exception e) {
            return false;
        }
    }

    public String getHost() {
        return host;
    }

    /** TCP port chosen for the current host (445 unless "ip:port" was entered). */
    public int getPort() {
        return port;
    }

    public void disconnect() {
        synchronized (lock) {
            sessionWanted = false;
            closeSocketsLocked();
            password = "";
        }
    }

    /** Close browse/play sockets. Keeps host and password so a dropped link can reconnect. */
    private void closeSocketsLocked() {
        closePlayLocked();
        playPipeConfig = null;
        // Wait out an in-flight list() so the share is not closed under its RPC.
        // Callers on the UI thread must not invoke disconnect() directly.
        synchronized (browseIo) {
            try {
                if (openShare != null) openShare.close();
            } catch (Exception ignored) {
            }
            openShare = null;
            openShareName = null;
        }
        try {
            if (session != null) session.close();
        } catch (Exception ignored) {
        }
        session = null;
        try {
            if (connection != null) connection.close();
        } catch (Exception ignored) {
        }
        connection = null;
        if (client != null) {
            try {
                client.close();
            } catch (Exception ignored) {
            }
        }
        client = null;
    }

    public DiskShare openShare(String shareName) throws IOException {
        synchronized (lock) {
            ensureSession();
            if (openShare != null && shareName.equalsIgnoreCase(openShareName)) {
                return openShare;
            }
            if (openShare != null) {
                try {
                    openShare.close();
                } catch (Exception ignored) {
                }
                openShare = null;
                openShareName = null;
            }
            openShare = (DiskShare) session.connectShare(shareName);
            openShareName = shareName;
            return openShare;
        }
    }

    /**
     * List disk shares on the connected host (hides IPC$/ADMIN$/C$/…).
     * Uses SRVSVC NetShareEnum on the browse (1MB) session.
     */
    public List<BrowserEntry> listShares() throws IOException {
        synchronized (lock) {
            ensureSession();
            List<BrowserEntry> out = new ArrayList<>();
            Exception last = null;
            try {
                RPCTransport transport = SMBTransportFactories.SRVSVC.getTransport(session);
                ServerService serverService = new ServerService(transport);
                try {
                    for (NetShareInfo1 info : serverService.getShares1()) {
                        addShareIfVisible(out, info.getNetName(), info.getType());
                    }
                } catch (Exception e1) {
                    last = e1;
                    Log.w(TAG, "getShares1 failed: " + e1.getMessage());
                    for (NetShareInfo0 info : serverService.getShares0()) {
                        addShareIfVisible(out, info.getNetName(), 0);
                    }
                    last = null;
                }
            } catch (Exception e) {
                last = e;
                Log.w(TAG, "listShares RPC failed: " + e.getMessage());
            }
            if (out.isEmpty() && last != null) {
                for (String name : new String[]{"vr_cam_player", "3ERP", "share", "public", "videos", "media", "Users", "Shared"}) {
                    try {
                        DiskShare s = (DiskShare) session.connectShare(name);
                        s.close();
                        out.add(new BrowserEntry(BrowserEntry.Kind.SHARE, name, name, 0, 0, true));
                    } catch (Exception ignored) {
                    }
                }
                if (out.isEmpty()) {
                    throw new IOException("无法枚举共享: " + last.getMessage());
                }
            }
            Collections.sort(out, (a, b) -> a.name.compareToIgnoreCase(b.name));
            Log.i(TAG, "shares=" + out.size());
            for (BrowserEntry e : out) {
                Log.i(TAG, "share visible: " + e.name);
            }
            return out;
        }
    }

    private static void addShareIfVisible(List<BrowserEntry> out, String name, long type) {
        if (name == null || name.isEmpty()) return;
        int baseType = (int) (type & 0x0F);
        Log.i(TAG, "share enum name=[" + name + "] type=0x" + Long.toHexString(type));
        // 0=disk (also when OR'd with HIDDEN/TEMPORARY high bits). Skip print/device/IPC.
        if (baseType == 1 || baseType == 2 || baseType == 3) return;
        if (name.endsWith("$")) return;
        for (BrowserEntry e : out) {
            if (e.name.equalsIgnoreCase(name)) return;
        }
        out.add(new BrowserEntry(BrowserEntry.Kind.SHARE, name, name, 0, 0, true));
    }

    public List<BrowserEntry> list(String shareName, String path) throws IOException {
        DiskShare share = openShare(shareName);
        String dir = normalizeDir(path);
        List<BrowserEntry> out = new ArrayList<>();
        List<FileIdBothDirectoryInformation> files;
        synchronized (browseIo) {
            files = new ArrayList<>(share.list(dir));
        }
        for (FileIdBothDirectoryInformation f : files) {
            String name = f.getFileName();
            if (name == null || name.equals(".") || name.equals("..")) continue;
            if (name.startsWith(".")) continue;
            boolean isDir = (f.getFileAttributes() & FileAttributes.FILE_ATTRIBUTE_DIRECTORY.getValue()) != 0;
            String childPath = dir.isEmpty() ? name : (dir + "\\" + name);
            String full = shareName + "/" + childPath.replace('\\', '/');
            long mtime = fileTimeMillis(f.getLastWriteTime());
            long ctime = fileTimeMillis(f.getCreationTime());
            long atime = fileTimeMillis(f.getLastAccessTime());
            if (isDir) {
                out.add(new BrowserEntry(BrowserEntry.Kind.DIR, name, full, 0, mtime, ctime, atime, true));
            } else if (name.toLowerCase(Locale.US).endsWith(".osv")) {
                out.add(new BrowserEntry(BrowserEntry.Kind.OSV, name, full,
                        f.getEndOfFile(), mtime, ctime, atime, true));
            } else if (name.toLowerCase(Locale.US).endsWith(".mp4")) {
                out.add(new BrowserEntry(BrowserEntry.Kind.MP4, name, full,
                        f.getEndOfFile(), mtime, ctime, atime, true));
            } else if (BrowserEntry.isStillImageName(name)) {
                out.add(new BrowserEntry(BrowserEntry.Kind.JPG, name, full,
                        f.getEndOfFile(), mtime, ctime, atime, true));
            }
        }
        return out;
    }

    private static long fileTimeMillis(FileTime t) {
        if (t == null) return 0L;
        long ms = t.toEpochMillis();
        return ms > 0 ? ms : 0L;
    }

    /** Thrown when SMB delete/write is rejected (share is read-only or ACL denies write). */
    public static final class AccessDeniedException extends IOException {
        public AccessDeniedException(Throwable cause) {
            super("ACCESS_DENIED", cause);
        }
    }

    /** Windows refuses a delete while another handle on the file lacks share-delete. */
    public static boolean isSharingViolation(Throwable t) {
        int guard = 0;
        while (t != null && guard++ < 8) {
            if (t instanceof SMBApiException) {
                SMBApiException api = (SMBApiException) t;
                long code = api.getStatusCode();
                if (code == 0xC0000043L || code == 0xC0000054L || code == 0xC0000055L) return true;
            }
            String m = t.getMessage();
            if (m != null) {
                String u = m.toUpperCase(Locale.US);
                if (u.contains("SHARING_VIOLATION") || u.contains("0XC0000043")
                        || u.contains("LOCK_VIOLATION") || u.contains("0XC0000054")
                        || u.contains("FILE_LOCK_CONFLICT") || u.contains("0XC0000055")) {
                    return true;
                }
            }
            t = t.getCause();
        }
        return false;
    }

    /** True if {@code t} or any cause is SMB STATUS_ACCESS_DENIED / our marker. */
    public static boolean isAccessDenied(Throwable t) {
        while (t != null) {
            if (t instanceof AccessDeniedException) return true;
            if (t instanceof SMBApiException) {
                SMBApiException api = (SMBApiException) t;
                if (api.getStatusCode() == 0xC0000022L) return true;
                try {
                    if (api.getStatus() == NtStatus.STATUS_ACCESS_DENIED) return true;
                } catch (Throwable ignored) {
                    // status enum lookup can fail for unknown codes
                }
            }
            String m = t.getMessage();
            if (m != null) {
                String u = m.toUpperCase(Locale.US);
                if (u.contains("ACCESS_DENIED") || u.contains("STATUS_ACCESS_DENIED")
                        || u.contains("0xC0000022") || u.contains("NT_STATUS_ACCESS")
                        || u.contains("PERMISSION DENIED") || u.contains("ACCESS IS DENIED")) {
                    return true;
                }
            }
            t = t.getCause();
        }
        return false;
    }

    /**
     * Delete a file or directory under an SMB share.
     * {@code smbPath} is {@code share/rel/path}; share root itself cannot be deleted.
     */
    public void delete(String smbPath, boolean directory) throws IOException {
        Parsed p = parse(smbPath);
        String relative = p.relative == null ? "" : p.relative.trim();
        if (relative.isEmpty()) {
            throw new IOException("不能删除共享根目录");
        }
        final String filePath = normalizeDir(relative);
        if (filePath.isEmpty()) {
            throw new IOException("不能删除共享根目录");
        }
        final long startNs = System.nanoTime();
        for (int attempt = 0; ; attempt++) {
            try {
                deleteOnce(p, filePath, directory);
                if (attempt > 0) {
                    Log.i(TAG, "delete ok after " + msSince(startNs) + "ms attempts=" + (attempt + 1)
                            + " " + smbPath);
                }
                return;
            } catch (AccessDeniedException denied) {
                throw denied;
            } catch (IOException e) {
                // STATUS_SHARING_VIOLATION: another handle still holds the file. The play
                // pipes are closed on helper threads right after the player stops, and the
                // server may also hold it briefly (thumbnail handler, indexer). Marking the
                // file delete-on-close only succeeds once every holder allows it, so retry.
                if (!isSharingViolation(e) || attempt >= DELETE_SHARING_RETRIES) throw e;
                Log.w(TAG, "delete busy, retry " + (attempt + 1) + "/" + DELETE_SHARING_RETRIES
                        + " after " + msSince(startNs) + "ms: " + e.getMessage());
                awaitPlayPipeCloses(600);
                try {
                    Thread.sleep(DELETE_RETRY_DELAY_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    private void deleteOnce(Parsed p, String filePath, boolean directory) throws IOException {
        synchronized (lock) {
            ensureSession();
            DiskShare share = openShare(p.share);
            try {
                if (directory) {
                    share.rmdir(filePath, true);
                } else {
                    share.rm(filePath);
                }
            } catch (Exception e) {
                if (isAccessDenied(e)) {
                    throw new AccessDeniedException(e);
                }
                String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                if (e instanceof IOException) throw (IOException) e;
                throw new IOException(msg, e);
            }
        }
    }

    private static long msSince(long startNs) {
        return (System.nanoTime() - startNs) / 1_000_000L;
    }

    /** Play pipes whose close is still running on a helper thread. */
    public static int pendingPipeCloses() {
        synchronized (PIPE_CLOSE_LOCK) {
            return sPipesClosing;
        }
    }

    /**
     * Wait (bounded) until every in-flight {@link PlayPipe#close()} finished, so the
     * server has really seen the handles go away before a delete is attempted.
     */
    public static void awaitPlayPipeCloses(long timeoutMs) {
        final long deadline = System.nanoTime() + Math.max(0L, timeoutMs) * 1_000_000L;
        synchronized (PIPE_CLOSE_LOCK) {
            while (sPipesClosing > 0) {
                long left = (deadline - System.nanoTime()) / 1_000_000L;
                if (left <= 0) {
                    Log.w(TAG, "play pipe close still running: " + sPipesClosing);
                    return;
                }
                try {
                    PIPE_CLOSE_LOCK.wait(Math.min(50L, Math.max(1L, left)));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    /** Single-pipe open for thumbnails / full download (no background expand). */
    public LocalRangeProxy.ContentSource openContentSource(String smbPath) throws IOException {
        return openContentSource(smbPath, false);
    }

    /**
     * path format: share/dir/file.osv
     * @param multiPipe if true, open one pipe immediately then lazily add extras for play.
     */
    public LocalRangeProxy.ContentSource openContentSource(String smbPath, boolean multiPipe)
            throws IOException {
        Parsed p = parse(smbPath);
        String filePath = p.relative.replace('/', '\\');
        synchronized (lock) {
            ensureSession();
        }
        Log.i(TAG, "openContentSource " + smbPath + " multi=" + multiPipe);
        PlayPipe first = openPlayPipeFirst(p.share, filePath);
        int readCap = playMaxReadSize > 0 ? playMaxReadSize : 8 * 1024 * 1024;
        MultiplexSource mux = new MultiplexSource(first, readCap, p.share, filePath, playPipeConfig);
        Log.i(TAG, "opened(play) " + filePath + " size=" + first.size
                + " readCap=" + readCap + " pipes=1");
        if (multiPipe && first.size >= BIG_FILE_FOR_MULTI_PIPE) {
            expandPipesAsync(mux, p.share, filePath, EXTRA_PLAY_PIPES);
        }
        return mux;
    }

    /**
     * Separate multiplex for djmd. Pipes are opened together so the first
     * seconds of samples can be in flight at once. Not the video prefetch set.
     */
    public LocalRangeProxy.ContentSource openSideSource(String smbPath, int pipes) throws IOException {
        Parsed p = parse(smbPath);
        String filePath = p.relative.replace('/', '\\');
        synchronized (lock) {
            ensureSession();
        }
        int n = Math.max(1, Math.min(pipes, 4));
        SmbConfig cfg = playPipeConfig != null ? playPipeConfig : playConfig();
        ExecutorService pool = Executors.newFixedThreadPool(n, r -> {
            Thread t = new Thread(r, "osv-stab-pipe");
            t.setDaemon(true);
            return t;
        });
        List<CompletableFuture<PlayPipe>> futs = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            futs.add(CompletableFuture.supplyAsync(() -> {
                try {
                    return openPlayPipeWith(cfg, p.share, filePath);
                } catch (Exception e) {
                    Log.w(TAG, "side pipe: " + e.getMessage());
                    return null;
                }
            }, pool));
        }
        pool.shutdown();
        long start = System.nanoTime();
        long deadline = start + 8_000_000_000L;
        while (System.nanoTime() < deadline) {
            int done = 0;
            for (CompletableFuture<PlayPipe> f : futs) {
                if (f.isDone()) done++;
            }
            if (done == futs.size()) break;
            if (done >= 1 && System.nanoTime() - start > 800_000_000L) break;
            try {
                Thread.sleep(15);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        List<PlayPipe> opened = new ArrayList<>();
        for (CompletableFuture<PlayPipe> f : futs) {
            if (!f.isDone()) {
                f.whenComplete((pipe, err) -> {
                    if (pipe != null) pipe.close();
                });
                continue;
            }
            PlayPipe pipe;
            try {
                pipe = f.getNow(null);
            } catch (Exception e) {
                pipe = null;
            }
            if (pipe != null) opened.add(pipe);
        }
        if (opened.isEmpty()) throw new IOException("SMB 姿态连接失败");
        int readCap = playMaxReadSize > 0 ? playMaxReadSize : 8 * 1024 * 1024;
        MultiplexSource mux = new MultiplexSource(opened.get(0), readCap, p.share, filePath, cfg);
        for (int i = 1; i < opened.size(); i++) {
            if (!mux.addPipe(opened.get(i))) opened.get(i).close();
        }
        Log.i(TAG, "stab side pipes=" + mux.pipeCount() + " " + filePath);
        return mux;
    }

    private void expandPipesAsync(MultiplexSource mux, String share, String filePath, int extra) {
        final SmbConfig cfg = playPipeConfig != null ? playPipeConfig : playConfig();
        for (int i = 0; i < extra; i++) {
            pipeExpandPool.execute(() -> {
                if (mux.isClosed()) return;
                PlayPipe pipe = null;
                try {
                    pipe = openPlayPipeWith(cfg, share, filePath);
                    if (mux.isClosed() || !mux.addPipe(pipe)) {
                        pipe.close();
                        return;
                    }
                    pipe = null;
                    Log.i(TAG, "extra play pipe ready pipes=" + mux.pipeCount());
                } catch (Exception e) {
                    Log.w(TAG, "extra play pipe failed: " + e.getMessage());
                    if (pipe != null) {
                        try {
                            pipe.close();
                        } catch (Exception ignored) {
                        }
                    }
                }
            });
        }
    }

    private PlayPipe openPlayPipeFirst(String shareName, String filePath) throws IOException {
        // First pipe: proven default dialects so open never hangs.
        PlayPipe pipe = openPlayPipeWith(playConfig(), shareName, filePath);
        playPipeConfig = playConfig();
        Log.i(TAG, "play pipe ready");
        return pipe;
    }

    private PlayPipe openPlayPipeWith(SmbConfig cfg, String shareName, String filePath)
            throws IOException {
        SMBClient c = null;
        Connection conn = null;
        Session sess = null;
        DiskShare share = null;
        com.hierynomus.smbj.share.File file = null;
        try {
            String h;
            int p;
            String u;
            String pw;
            String d;
            synchronized (lock) {
                ensureSession();
                h = this.address;
                p = this.port;
                u = this.username;
                pw = this.password;
                d = this.domain;
            }
            AuthenticationContext auth = new AuthenticationContext(u, pw.toCharArray(), d);
            c = new SMBClient(cfg);
            conn = c.connect(h, p);
            sess = conn.authenticate(auth);
            try {
                int mr = conn.getNegotiatedProtocol().getMaxReadSize();
                if (mr > 0) {
                    playMaxReadSize = Math.min(8 * 1024 * 1024, Math.max(playMaxReadSize, mr));
                }
            } catch (Exception ignored) {
            }
            share = (DiskShare) sess.connectShare(shareName);
            file = share.openFile(
                    filePath,
                    EnumSet.of(
                            AccessMask.FILE_READ_DATA,
                            AccessMask.FILE_READ_ATTRIBUTES,
                            AccessMask.FILE_READ_EA,
                            AccessMask.SYNCHRONIZE),
                    null,
                    // FILE_SHARE_DELETE is what lets the HUD delete succeed while this
                    // read handle is still open (or still closing). Without it Windows
                    // answers STATUS_SHARING_VIOLATION to share.rm() and the file stays.
                    EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE,
                            SMB2ShareAccess.FILE_SHARE_DELETE),
                    SMB2CreateDisposition.FILE_OPEN,
                    EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE));
            long size = file.getFileInformation().getStandardInformation().getEndOfFile();
            PlayPipe pipe = new PlayPipe(c, conn, sess, share, file, size);
            c = null;
            conn = null;
            sess = null;
            share = null;
            file = null;
            return pipe;
        } catch (Exception e) {
            if (file != null) try { file.close(); } catch (Exception ignored) {}
            if (share != null) try { share.close(); } catch (Exception ignored) {}
            if (sess != null) try { sess.close(); } catch (Exception ignored) {}
            if (conn != null) try { conn.close(); } catch (Exception ignored) {}
            if (c != null) try { c.close(); } catch (Exception ignored) {}
            if (e instanceof IOException) throw (IOException) e;
            throw new IOException(e);
        }
    }

    private static final class PlayPipe {
        final SMBClient client;
        final Connection connection;
        final Session session;
        final DiskShare share;
        final com.hierynomus.smbj.share.File file;
        final long size;
        final ReentrantLock lock = new ReentrantLock();

        PlayPipe(SMBClient client, Connection connection, Session session,
                 DiskShare share, com.hierynomus.smbj.share.File file, long size) {
            this.client = client;
            this.connection = connection;
            this.session = session;
            this.share = share;
            this.file = file;
            this.size = size;
        }

        int readAt(long offset, byte[] buf, int off, int len, int chunkMax) throws IOException {
            if (len <= 0) return 0;
            int total = 0;
            while (total < len) {
                int want = Math.min(len - total, chunkMax);
                int n;
                try {
                    n = file.read(buf, offset + total, off + total, want);
                } catch (RuntimeException e) {
                    throw new IOException("SMB read failed: " + e.getMessage(), e);
                }
                if (n < 0) return total > 0 ? total : -1;
                if (n == 0) break;
                total += n;
                if (n < want) break;
            }
            return total;
        }

        void close() {
            // Socket first, on another thread. connection.close() from the thread
            // that must return to the launcher can wait forever on the reader
            // stuck inside file.read(), which is the black-screen exit hang.
            synchronized (PIPE_CLOSE_LOCK) {
                sPipesClosing++;
            }
            Thread t = new Thread(() -> {
                final long startNs = System.nanoTime();
                try {
                    try { connection.close(); } catch (Exception ignored) {}
                    try { file.close(); } catch (Exception ignored) {}
                    try { share.close(); } catch (Exception ignored) {}
                    try { session.close(); } catch (Exception ignored) {}
                    try { client.close(); } catch (Exception ignored) {}
                } finally {
                    synchronized (PIPE_CLOSE_LOCK) {
                        sPipesClosing--;
                        PIPE_CLOSE_LOCK.notifyAll();
                    }
                    Log.i(TAG, "play pipe closed in " + msSince(startNs) + "ms");
                }
            }, "smb-pipe-close");
            t.setDaemon(true);
            t.start();
        }
    }

    /** Grows from 1→N TCP sessions; reads pick a free pipe so prefetch overlaps. */
    static final class MultiplexSource implements LocalRangeProxy.ContentSource {
        private final CopyOnWriteArrayList<PlayPipe> pipes = new CopyOnWriteArrayList<>();
        private final long size;
        private final int chunkMax;
        private final AtomicInteger rr = new AtomicInteger();
        private final AtomicReference<Boolean> closed = new AtomicReference<>(false);
        private final String shareName;
        private final String filePath;
        private final SmbConfig openConfig;
        private final Object reviveLock = new Object();
        private long revivedAtNs;

        MultiplexSource(PlayPipe first, int readCap, String shareName, String filePath, SmbConfig openConfig) {
            pipes.add(first);
            this.size = first.size;
            this.chunkMax = Math.max(64 * 1024, readCap);
            this.shareName = shareName;
            this.filePath = filePath;
            this.openConfig = openConfig != null ? openConfig : playConfig();
        }

        boolean isClosed() {
            return Boolean.TRUE.equals(closed.get());
        }

        int pipeCount() {
            return pipes.size();
        }

        boolean addPipe(PlayPipe pipe) {
            if (isClosed()) return false;
            pipes.add(pipe);
            return true;
        }

        @Override
        public long length() {
            return size;
        }

        @Override
        public int readAt(long offset, byte[] buf, int off, int len) throws IOException {
            try {
                return readAtOnce(offset, buf, off, len);
            } catch (IOException e) {
                if (isClosed() || !isDeadPipe(e) || !revive()) throw e;
                return readAtOnce(offset, buf, off, len);
            }
        }

        private static boolean isDeadPipe(IOException e) {
            String m = e.getMessage();
            if (m == null) return false;
            String l = m.toLowerCase(Locale.US);
            return l.contains("already been closed")
                    || l.contains("socket")
                    || l.contains("transport")
                    || l.contains("broken pipe")
                    || l.contains("connection reset")
                    || l.contains("connection closed");
        }

        /** Replace pipes whose share was closed (idle timeout or a dropped link). */
        private boolean revive() {
            synchronized (reviveLock) {
                if (isClosed() || shareName == null || filePath == null) return false;
                long now = System.nanoTime();
                if (!pipes.isEmpty() && now - revivedAtNs < 1_500_000_000L) return true;
                Log.w(TAG, "SMB play pipe closed, reopening " + filePath);
                PlayPipe fresh;
                try {
                    fresh = SmbRepository.get().openPlayPipeWith(openConfig, shareName, filePath);
                } catch (Exception e) {
                    revivedAtNs = now;
                    Log.w(TAG, "reopen play pipe failed: " + e.getMessage());
                    return false;
                }
                PlayPipe[] old = pipes.toArray(new PlayPipe[0]);
                pipes.clear();
                if (!addPipe(fresh)) {
                    fresh.close();
                    return false;
                }
                revivedAtNs = System.nanoTime();
                for (PlayPipe p : old) {
                    try {
                        p.close();
                    } catch (Exception ignored) {
                    }
                }
            }
            if (!isClosed()) SmbRepository.get().expandPipesAsync(this, shareName, filePath, EXTRA_PLAY_PIPES);
            return true;
        }

        private int readAtOnce(long offset, byte[] buf, int off, int len) throws IOException {
            if (isClosed()) throw new IOException("SMB file closed");
            if (len <= 0) return 0;
            long deadline = System.nanoTime() + 8_000_000_000L;
            while (!isClosed()) {
                PlayPipe[] cur = pipes.toArray(new PlayPipe[0]);
                if (cur.length == 0) throw new IOException("SMB file closed");
                int start = Math.floorMod(rr.getAndIncrement(), cur.length);
                // Prefer idle pipes; never unbounded lock() — exit must not hang forever
                for (int a = 0; a < cur.length; a++) {
                    if (isClosed()) throw new IOException("SMB file closed");
                    PlayPipe pipe = cur[(start + a) % cur.length];
                    boolean got;
                    try {
                        got = pipe.lock.tryLock(40, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new IOException("interrupted");
                    }
                    if (!got) continue;
                    try {
                        if (isClosed()) throw new IOException("SMB file closed");
                        return pipe.readAt(offset, buf, off, len, chunkMax);
                    } finally {
                        pipe.lock.unlock();
                    }
                }
                if (System.nanoTime() > deadline) {
                    throw new IOException("SMB read timeout");
                }
            }
            throw new IOException("SMB file closed");
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) return;
            PlayPipe[] cur = pipes.toArray(new PlayPipe[0]);
            pipes.clear();
            for (PlayPipe p : cur) {
                try {
                    p.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private void ensureSession() throws IOException {
        if (session != null && connection != null && connection.isConnected()) {
            return;
        }
        // Idle browse socket (or a Wi-Fi blip) dropped. Same login, no LAN rescan.
        if (!sessionWanted || host == null || host.isEmpty()) {
            throw new IOException("未连接 SMB");
        }
        Log.i(TAG, "browse session dropped, reconnecting to " + host);
        connect(host, username, password, domain);
    }

    private static String normalizeDir(String path) {
        if (path == null) return "";
        String p = path.replace('/', '\\').trim();
        while (p.startsWith("\\")) p = p.substring(1);
        while (p.endsWith("\\")) p = p.substring(0, p.length() - 1);
        return p;
    }

    public static final class Parsed {
        public final String share;
        public final String relative;

        Parsed(String share, String relative) {
            this.share = share;
            this.relative = relative;
        }
    }

    public static Parsed parse(String smbPath) {
        String p = smbPath.replace('\\', '/');
        while (p.startsWith("/")) p = p.substring(1);
        int slash = p.indexOf('/');
        if (slash < 0) return new Parsed(p, "");
        return new Parsed(p.substring(0, slash), p.substring(slash + 1));
    }

    public static String parentPath(String smbPath) {
        Parsed p = parse(smbPath);
        if (p.relative.isEmpty()) return "";
        int idx = p.relative.lastIndexOf('/');
        if (idx < 0) return p.share;
        return p.share + "/" + p.relative.substring(0, idx);
    }
}
