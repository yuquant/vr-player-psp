package com.vrcam.osvplayer;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.Locale;

/**
 * Local cache for SMB files. {@code .ok} means fully downloaded and safe for path-based play.
 * Streaming may pre-allocate the same file without {@code .ok}.
 */
public final class SmbPlayCache {
    private static final String TAG = "OsvSmbCache";

    /**
     * TEMP debug switch: set {@code true} to re-enable SMB play cache / local hit path.
     * When false: never treat files as ready, never write {@code .ok}, streaming ignores old cache.
     */
    public static final boolean ENABLED = false;

    public interface Progress {
        void onProgress(long loaded, long total);
    }

    private final File root;

    public SmbPlayCache(Context context) {
        File base = context.getExternalCacheDir();
        if (base == null) base = context.getCacheDir();
        root = new File(base, "smb_play");
        if (!root.exists()) root.mkdirs();
        if (!ENABLED) {
            Log.w(TAG, "SMB play cache DISABLED (debug) — clearing existing play cache");
            clearAll();
        }
    }

    public File resolve(BrowserEntry entry) {
        return new File(root, md5(cacheKey(entry)) + "_" + safeName(entry.name));
    }

    public File okMarker(File cacheFile) {
        return new File(cacheFile.getAbsolutePath() + ".ok");
    }

    public boolean isReady(BrowserEntry entry) {
        if (!ENABLED) return false;
        File f = resolve(entry);
        return okMarker(f).exists() && f.exists() && entry.size > 0 && f.length() == entry.size;
    }

    public void markReady(File cacheFile) {
        if (!ENABLED) return;
        try {
            File ok = okMarker(cacheFile);
            if (!ok.exists()) {
                //noinspection ResultOfMethodCallIgnored
                ok.createNewFile();
            }
            Log.i(TAG, "marked ready " + cacheFile.getName());
        } catch (IOException e) {
            Log.w(TAG, "markReady: " + e.getMessage());
        }
    }

    /** Delete SMB play/stream cache files. Thumbnails live in a separate dir and are kept. */
    public void clearAll() {
        File[] files = root.listFiles();
        int n = 0;
        if (files != null) {
            for (File f : files) {
                if (f != null && f.isFile() && f.delete()) n++;
            }
        }
        Log.i(TAG, "cleared play cache files=" + n + " dir=" + root.getAbsolutePath());
    }

    public File ensureLocal(BrowserEntry entry, Progress progress) throws IOException {
        if (!ENABLED) {
            throw new IOException("SMB play cache disabled (debug)");
        }
        File out = resolve(entry);
        if (isReady(entry)) {
            Log.i(TAG, "cache hit " + out.getAbsolutePath());
            return out;
        }
        if (out.exists()) {
            //noinspection ResultOfMethodCallIgnored
            out.delete();
        }
        File ok = okMarker(out);
        if (ok.exists()) {
            //noinspection ResultOfMethodCallIgnored
            ok.delete();
        }
        File tmp = new File(out.getAbsolutePath() + ".part");
        if (tmp.exists()) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }

        LocalRangeProxy.ContentSource src = SmbRepository.get().openContentSource(entry.path);
        try {
            long total = src.length();
            if (total <= 0) total = entry.size;
            Log.i(TAG, "downloading " + entry.path + " bytes=" + total);
            byte[] buf = new byte[256 * 1024];
            long loaded = 0;
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                while (true) {
                    if (total > 0 && loaded >= total) break;
                    int want = buf.length;
                    if (total > 0) want = (int) Math.min(want, total - loaded);
                    int n = src.readAt(loaded, buf, 0, want);
                    if (n <= 0) break;
                    fos.write(buf, 0, n);
                    loaded += n;
                    if (progress != null) progress.onProgress(loaded, total > 0 ? total : loaded);
                }
                fos.flush();
            }
            if (total > 0 && loaded != total) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                throw new IOException("下载不完整: " + loaded + "/" + total);
            }
            if (loaded <= 0) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                throw new IOException("下载为空");
            }
            if (!tmp.renameTo(out)) {
                try (FileOutputStream fos = new FileOutputStream(out);
                     FileInputStream fis = new FileInputStream(tmp)) {
                    int n;
                    while ((n = fis.read(buf)) > 0) fos.write(buf, 0, n);
                }
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
            markReady(out);
            Log.i(TAG, "cached " + out.getAbsolutePath() + " size=" + out.length());
            return out;
        } finally {
            src.close();
        }
    }

    private static String cacheKey(BrowserEntry entry) {
        return (entry.smb ? "smb:" : "local:") + entry.path + "|" + entry.size;
    }

    private static String safeName(String name) {
        if (name == null || name.isEmpty()) return "video.osv";
        return name.replaceAll("[^a-zA-Z0-9._\\-\\u4e00-\\u9fff]", "_");
    }

    private static String md5(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] d = md.digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) sb.append(String.format(Locale.US, "%02x", b));
            return sb.toString().substring(0, 12);
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode());
        }
    }
}
