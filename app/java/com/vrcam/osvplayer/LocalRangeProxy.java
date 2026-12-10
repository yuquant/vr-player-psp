package com.vrcam.osvplayer;

import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Tiny localhost HTTP/1.1 Range server so MediaExtractor can stream SMB (or other) sources.
 * Open-source approach inspired by common local proxy patterns; no third-party HTTP stack required.
 */
public final class LocalRangeProxy {
    private static final String TAG = "OsvRangeProxy";
    private static final LocalRangeProxy INSTANCE = new LocalRangeProxy();

    public interface ContentSource {
        long length() throws IOException;

        int readAt(long offset, byte[] buf, int off, int len) throws IOException;

        default void close() {}
    }

    public static LocalRangeProxy get() {
        return INSTANCE;
    }

    private final Map<String, ContentSource> mounts = new ConcurrentHashMap<>();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private ServerSocket server;
    private ExecutorService pool;
    private int port = -1;

    private LocalRangeProxy() {}

    public synchronized String mount(ContentSource source) throws IOException {
        ensureStarted();
        String id = Long.toHexString(System.nanoTime()) + Integer.toHexString(source.hashCode());
        mounts.put(id, source);
        return String.format(Locale.US, "http://127.0.0.1:%d/v/%s/video.osv", port, id);
    }

    public synchronized void unmountByUrl(String url) {
        if (url == null) return;
        int i = url.indexOf("/v/");
        if (i < 0) return;
        String rest = url.substring(i + 3);
        int slash = rest.indexOf('/');
        String id = slash >= 0 ? rest.substring(0, slash) : rest;
        ContentSource src = mounts.remove(id);
        if (src != null) {
            try {
                src.close();
            } catch (Exception ignored) {
            }
        }
    }

    public synchronized void clear() {
        for (ContentSource src : mounts.values()) {
            try {
                src.close();
            } catch (Exception ignored) {
            }
        }
        mounts.clear();
    }

    private void ensureStarted() throws IOException {
        if (running.get()) return;
        server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
        port = server.getLocalPort();
        pool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "osv-range-proxy");
            t.setDaemon(true);
            return t;
        });
        running.set(true);
        Thread acceptor = new Thread(this::acceptLoop, "osv-range-accept");
        acceptor.setDaemon(true);
        acceptor.start();
        Log.i(TAG, "listening on 127.0.0.1:" + port);
    }

    private void acceptLoop() {
        while (running.get()) {
            try {
                Socket socket = server.accept();
                pool.execute(() -> handleClient(socket));
            } catch (SocketException e) {
                if (running.get()) Log.w(TAG, "accept: " + e.getMessage());
                break;
            } catch (IOException e) {
                if (running.get()) Log.w(TAG, "accept error", e);
            }
        }
    }

    private void handleClient(Socket socket) {
        try (Socket s = socket;
             InputStream rawIn = new BufferedInputStream(s.getInputStream());
             OutputStream rawOut = new BufferedOutputStream(s.getOutputStream())) {
            String requestLine = readLine(rawIn);
            if (requestLine == null || requestLine.isEmpty()) return;
            long rangeStart = -1;
            long rangeEnd = -1;
            while (true) {
                String h = readLine(rawIn);
                if (h == null || h.isEmpty()) break;
                String lower = h.toLowerCase(Locale.US);
                if (lower.startsWith("range:")) {
                    String v = h.substring(6).trim();
                    if (v.toLowerCase(Locale.US).startsWith("bytes=")) {
                        String spec = v.substring(6).trim();
                        int dash = spec.indexOf('-');
                        if (dash >= 0) {
                            String a = spec.substring(0, dash).trim();
                            String b = spec.substring(dash + 1).trim();
                            if (!a.isEmpty()) rangeStart = Long.parseLong(a);
                            if (!b.isEmpty()) rangeEnd = Long.parseLong(b);
                        }
                    }
                }
            }

            String[] parts = requestLine.split(" ");
            if (parts.length < 2 || !"GET".equalsIgnoreCase(parts[0])) {
                writeSimple(rawOut, 405, "Method Not Allowed", "text/plain", "GET only");
                return;
            }
            String path = parts[1];
            int q = path.indexOf('?');
            if (q >= 0) path = path.substring(0, q);
            String id = null;
            if (path.startsWith("/v/")) {
                String rest = path.substring(3);
                int slash = rest.indexOf('/');
                id = slash >= 0 ? rest.substring(0, slash) : rest;
            }
            ContentSource src = id != null ? mounts.get(id) : null;
            if (src == null) {
                writeSimple(rawOut, 404, "Not Found", "text/plain", "not mounted");
                return;
            }

            long length = src.length();
            if (length <= 0) {
                writeSimple(rawOut, 500, "Error", "text/plain", "empty");
                return;
            }

            long start = 0;
            long end = length - 1;
            boolean partial = false;
            if (rangeStart >= 0) {
                partial = true;
                start = rangeStart;
                if (rangeEnd >= 0) end = rangeEnd;
                if (start >= length) {
                    String headers = "HTTP/1.1 416 Range Not Satisfiable\r\n"
                            + "Content-Range: bytes */" + length + "\r\n"
                            + "Content-Length: 0\r\n"
                            + "Connection: close\r\n\r\n";
                    rawOut.write(headers.getBytes("UTF-8"));
                    rawOut.flush();
                    return;
                }
                if (end >= length) end = length - 1;
                if (end < start) end = start;
            }

            long contentLen = end - start + 1;
            StringBuilder hdr = new StringBuilder();
            if (partial) {
                hdr.append("HTTP/1.1 206 Partial Content\r\n");
                hdr.append("Content-Range: bytes ").append(start).append('-').append(end)
                        .append('/').append(length).append("\r\n");
            } else {
                hdr.append("HTTP/1.1 200 OK\r\n");
            }
            hdr.append("Content-Type: video/mp4\r\n");
            hdr.append("Accept-Ranges: bytes\r\n");
            hdr.append("Content-Length: ").append(contentLen).append("\r\n");
            hdr.append("Connection: close\r\n\r\n");
            rawOut.write(hdr.toString().getBytes("UTF-8"));
            rawOut.flush();

            byte[] buf = new byte[64 * 1024];
            long remaining = contentLen;
            long offset = start;
            while (remaining > 0) {
                int want = (int) Math.min(buf.length, remaining);
                int n = src.readAt(offset, buf, 0, want);
                if (n <= 0) break;
                rawOut.write(buf, 0, n);
                offset += n;
                remaining -= n;
            }
            rawOut.flush();
        } catch (Exception e) {
            Log.w(TAG, "client error: " + e.getMessage());
        }
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder(128);
        int prev = -1;
        while (true) {
            int c = in.read();
            if (c < 0) {
                return sb.length() == 0 ? null : sb.toString();
            }
            if (c == '\n') {
                if (prev == '\r' && sb.length() > 0) sb.setLength(sb.length() - 1);
                return sb.toString();
            }
            sb.append((char) c);
            prev = c;
            if (sb.length() > 8192) throw new IOException("header too long");
        }
    }

    private static void writeSimple(OutputStream out, int code, String reason, String mime, String body)
            throws IOException {
        byte[] data = body.getBytes("UTF-8");
        String headers = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: " + mime + "\r\n"
                + "Content-Length: " + data.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(headers.getBytes("UTF-8"));
        out.write(data);
        out.flush();
    }
}
