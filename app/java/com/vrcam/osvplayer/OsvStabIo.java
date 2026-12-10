package com.vrcam.osvplayer;

import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;

/**
 * Side reader for IMU / metadata (OSV {@code djmd}, Q3U {@code kvar}).
 * Local files use a second FileChannel. SMB uses its own pipe. Content URIs
 * from the system file browser reopen via {@link android.content.ContentResolver}
 * so seeks never move the player FD.
 */
final class OsvStabIo {
    private static final String TAG = "OsvStab";

    private final Object lock = new Object();
    private RandomAccessFile raf;
    private ParcelFileDescriptor pfd;
    private FileChannel channel;
    private LocalRangeProxy.ContentSource smb;
    private long length;
    private boolean closed;

    private OsvStabIo() {}

    static OsvStabIo openForCurrentPlayback(Context ctx) throws IOException {
        String key = VrActivity.videoKey != null ? VrActivity.videoKey : "";
        String videoPath = VrActivity.videoPath != null ? VrActivity.videoPath : "";
        if (key.startsWith("smb:")) {
            String body = key.substring(4);
            int bar = body.lastIndexOf('|');
            String smbPath = bar >= 0 ? body.substring(0, bar) : body;
            if (smbPath.isEmpty()) throw new IOException("empty smb path");
            LocalRangeProxy.ContentSource src = SmbRepository.get().openSideSource(smbPath, 4);
            OsvStabIo io = new OsvStabIo();
            io.smb = src;
            io.length = src.length();
            Log.i(TAG, "smb side reader " + smbPath + " size=" + io.length);
            return io;
        }

        Uri content = resolveContentUri(key);
        if (content != null) {
            if (ctx == null) throw new IOException("no context for content uri");
            Context app = ctx.getApplicationContext();
            ParcelFileDescriptor opened = app.getContentResolver().openFileDescriptor(content, "r");
            if (opened == null) throw new IOException("open content uri failed");
            OsvStabIo io = new OsvStabIo();
            io.pfd = opened;
            io.channel = new FileInputStream(opened.getFileDescriptor()).getChannel();
            io.length = io.channel.size();
            Log.i(TAG, "content uri side reader " + content + " size=" + io.length);
            return io;
        }

        File file = new File(videoPath);
        if (!file.isFile() && key.startsWith("local:")) {
            String body = key.substring("local:".length());
            int bar = body.lastIndexOf('|');
            String path = bar >= 0 ? body.substring(0, bar) : body;
            file = new File(path);
        }
        if (!file.isFile()) throw new IOException("no local osv file");
        OsvStabIo io = new OsvStabIo();
        io.raf = new RandomAccessFile(file, "r");
        io.channel = io.raf.getChannel();
        io.length = io.channel.size();
        Log.i(TAG, "local side reader " + file.getAbsolutePath() + " size=" + io.length);
        return io;
    }

    /**
     * {@code VrActivity.contentUri}, or {@code local:uri:content://…|size} from
     * {@link VideoPrefs#keyForPath}.
     */
    private static Uri resolveContentUri(String key) {
        String raw = VrActivity.contentUri != null ? VrActivity.contentUri.trim() : "";
        if (raw.isEmpty() && key != null && key.startsWith("local:")) {
            String body = key.substring("local:".length());
            int bar = body.lastIndexOf('|');
            String path = bar >= 0 ? body.substring(0, bar) : body;
            if (path.startsWith("uri:")) raw = path.substring(4);
        }
        if (raw.isEmpty()) return null;
        if (!raw.startsWith("content:") && !raw.startsWith("file:")) return null;
        try {
            return Uri.parse(raw);
        } catch (Exception e) {
            return null;
        }
    }

    long length() {
        return length;
    }

    int read(long offset, byte[] dst, int len) throws IOException {
        if (dst == null || len <= 0 || offset < 0) return -1;
        int want = Math.min(len, dst.length);
        LocalRangeProxy.ContentSource src;
        FileChannel ch;
        synchronized (lock) {
            if (closed) return -1;
            src = smb;
            ch = channel;
        }
        if (src != null) return src.readAt(offset, dst, 0, want);
        if (ch == null) return -1;
        ByteBuffer bb = ByteBuffer.wrap(dst, 0, want);
        int n = ch.read(bb, offset);
        return n;
    }

    /** Unblocks a stuck SMB read. Safe to call while {@link #read} is in progress. */
    void close() {
        LocalRangeProxy.ContentSource src;
        RandomAccessFile file;
        ParcelFileDescriptor fd;
        FileChannel ch;
        synchronized (lock) {
            if (closed) return;
            closed = true;
            src = smb;
            smb = null;
            file = raf;
            raf = null;
            fd = pfd;
            pfd = null;
            ch = channel;
            channel = null;
        }
        if (src != null) {
            try {
                src.close();
            } catch (Exception ignored) {
            }
        }
        if (ch != null) {
            try {
                ch.close();
            } catch (Exception ignored) {
            }
        }
        if (fd != null) {
            try {
                fd.close();
            } catch (Exception ignored) {
            }
        }
        if (file != null) {
            try {
                file.close();
            } catch (Exception ignored) {
            }
        }
    }
}
