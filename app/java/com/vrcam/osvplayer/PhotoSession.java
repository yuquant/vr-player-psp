package com.vrcam.osvplayer;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Still VR180 photos. SMB opens the current file, then prefetches the next five.
 * Large PNG/JPEG never sit fully in the Java heap — decode from path / disk spill.
 */
final class PhotoSession {
    private static final String TAG = "OsvPhoto";
    private static final int PREFETCH = 5;
    private static final int MAX_EDGE = 8192;
    /** Half of the previous 2048 thumb decode, matching the video thumb box. */
    private static final int THUMB_MAX_EDGE = 1024;
    /** Compressed blobs larger than this stay on disk only (avoids OOM on big PNG). */
    private static final int HEAP_CACHE_MAX = 8 * 1024 * 1024;

    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "osv-photo");
        t.setPriority(Thread.NORM_PRIORITY - 1);
        return t;
    });

    private static final Map<String, byte[]> CACHE = new LinkedHashMap<>(8, 0.75f, true);
    private static final AtomicInteger GEN = new AtomicInteger();

    private PhotoSession() {}

    static void openCurrent(Context context) {
        final int gen = GEN.incrementAndGet();
        final int index = VrActivity.playQueueIndex;
        EXEC.execute(() -> {
            if (gen != GEN.get()) return;
            show(context, index, gen);
            prefetchAhead(context, index, gen);
        });
    }

    static void shift(Context context, int delta) {
        if (delta == 0) return;
        int next = VrActivity.playQueueIndex + delta;
        if (next < 0 || next >= VrActivity.playQueue.size()) return;
        VrActivity.playQueueIndex = next;
        BrowserEntry entry = VrActivity.playQueue.get(next);
        if (entry != null) VrActivity.videoKey = entry.prefsKey();
        final int gen = GEN.incrementAndGet();
        final int index = next;
        EXEC.execute(() -> {
            if (gen != GEN.get()) return;
            show(context, index, gen);
            prefetchAhead(context, index, gen);
        });
    }

    private static void show(Context context, int index, int gen) {
        if (index < 0 || index >= VrActivity.playQueue.size()) return;
        BrowserEntry entry = VrActivity.playQueue.get(index);
        try {
            if (!entry.smb) {
                if (!new File(entry.path).isFile()) return;
                if (gen != GEN.get()) return;
                submitFile(entry.path);
            } else {
                synchronized (CACHE) {
                    byte[] hit = CACHE.get(entry.path);
                    if (hit != null) {
                        if (gen != GEN.get()) return;
                        submitBytes(hit);
                        trimCache(index);
                        return;
                    }
                }
                File spilled = spillFile(context, entry);
                if (gen != GEN.get() || spilled == null) return;
                submitFile(spilled.getAbsolutePath());
            }
            trimCache(index);
        } catch (Throwable e) {
            Log.w(TAG, "show failed " + entry.name + ": " + e.getMessage());
        }
    }

    private static void prefetchAhead(Context context, int index, int gen) {
        boolean anySmb = false;
        for (int i = 1; i <= PREFETCH; i++) {
            int j = index + i;
            if (j >= VrActivity.playQueue.size()) break;
            if (VrActivity.playQueue.get(j).smb) anySmb = true;
        }
        if (!anySmb) return;
        for (int i = 1; i <= PREFETCH; i++) {
            if (gen != GEN.get()) return;
            int j = index + i;
            if (j >= VrActivity.playQueue.size()) break;
            BrowserEntry entry = VrActivity.playQueue.get(j);
            if (!entry.smb) continue;
            try {
                spillFile(context, entry);
            } catch (Throwable e) {
                Log.w(TAG, "prefetch failed " + entry.name + ": " + e.getMessage());
            }
        }
        trimCache(index);
    }

    private static void trimCache(int index) {
        List<String> keep = new ArrayList<>();
        for (int i = index; i <= index + PREFETCH && i < VrActivity.playQueue.size(); i++) {
            if (i < 0) continue;
            keep.add(VrActivity.playQueue.get(i).path);
        }
        synchronized (CACHE) {
            Iterator<String> it = CACHE.keySet().iterator();
            while (it.hasNext()) {
                if (!keep.contains(it.next())) it.remove();
            }
        }
    }

    private static File spillFile(Context context, BrowserEntry entry) throws Exception {
        File out = photoCacheFile(context, entry);
        if (out.isFile() && out.length() > 0
                && (entry.size <= 0 || out.length() == entry.size)) {
            maybeHeapCache(entry, out);
            return out;
        }
        LocalRangeProxy.ContentSource src = SmbRepository.get().openContentSource(entry.path);
        try {
            long size = src.length() > 0 ? src.length() : entry.size;
            if (size <= 0 || size > Integer.MAX_VALUE) return null;
            File dir = out.getParentFile();
            if (dir != null && !dir.isDirectory() && !dir.mkdirs()) return null;
            File partial = new File(out.getAbsolutePath() + ".part");
            byte[] chunk = new byte[256 * 1024];
            long written = 0;
            try (FileOutputStream fos = new FileOutputStream(partial)) {
                while (written < size) {
                    int want = (int) Math.min(chunk.length, size - written);
                    int n = src.readAt(written, chunk, 0, want);
                    if (n <= 0) break;
                    fos.write(chunk, 0, n);
                    written += n;
                }
            }
            if (written <= 0) {
                //noinspection ResultOfMethodCallIgnored
                partial.delete();
                return null;
            }
            if (out.exists()) {
                //noinspection ResultOfMethodCallIgnored
                out.delete();
            }
            if (!partial.renameTo(out)) {
                //noinspection ResultOfMethodCallIgnored
                partial.delete();
                return null;
            }
            maybeHeapCache(entry, out);
            return out;
        } finally {
            try {
                src.close();
            } catch (Exception ignored) {
            }
        }
    }

    private static void maybeHeapCache(BrowserEntry entry, File out) {
        if (out.length() <= 0 || out.length() > HEAP_CACHE_MAX) return;
        synchronized (CACHE) {
            if (CACHE.containsKey(entry.path)) return;
        }
        try {
            byte[] data = readLocal(out.getAbsolutePath());
            if (data == null || data.length == 0) return;
            synchronized (CACHE) {
                CACHE.put(entry.path, data);
            }
        } catch (Exception ignored) {
        }
    }

    private static File photoCacheFile(Context context, BrowserEntry entry) throws Exception {
        File dir = new File(context.getCacheDir(), "osv_photo");
        String key = entry.path + "|" + entry.size + "|" + entry.mtime;
        MessageDigest md = MessageDigest.getInstance("MD5");
        byte[] dig = md.digest(key.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder(32);
        for (byte b : dig) sb.append(String.format(Locale.US, "%02x", b));
        String suffix = ".img";
        String name = entry.name != null ? entry.name : entry.path;
        int dot = name.lastIndexOf('.');
        if (dot >= 0 && dot < name.length() - 1) {
            suffix = name.substring(dot).toLowerCase(Locale.US);
            if (suffix.length() > 8) suffix = ".img";
        }
        return new File(dir, sb + suffix);
    }

    private static byte[] readLocal(String path) throws Exception {
        File f = new File(path);
        long len = f.length();
        if (len <= 0 || len > HEAP_CACHE_MAX) return null;
        byte[] data = new byte[(int) len];
        try (FileInputStream in = new FileInputStream(f)) {
            int off = 0;
            while (off < data.length) {
                int n = in.read(data, off, data.length - off);
                if (n < 0) break;
                off += n;
            }
            if (off < data.length) {
                byte[] trimmed = new byte[off];
                System.arraycopy(data, 0, trimmed, 0, off);
                return trimmed;
            }
        }
        return data;
    }

    private static void submitFile(String path) {
        Bitmap bmp = decodeSampledFile(path, MAX_EDGE);
        if (bmp == null) return;
        submitBitmap(bmp);
    }

    private static void submitBytes(byte[] data) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return;
            int sample = sampleForMaxEdge(bounds.outWidth, bounds.outHeight, MAX_EDGE);
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            Bitmap bmp = BitmapFactory.decodeByteArray(data, 0, data.length, opts);
            if (bmp == null) return;
            submitBitmap(bmp);
        } catch (Throwable e) {
            Log.w(TAG, "submit bytes failed: " + e.getMessage());
        }
    }

    private static void submitBitmap(Bitmap bmp) {
        try {
            int w = bmp.getWidth();
            int h = bmp.getHeight();
            VrActivity.videoMode = Mp4Probe.modeForAspect(w, h);
            ByteBuffer buf = ByteBuffer.allocateDirect(w * h * 4);
            bmp.copyPixelsToBuffer(buf);
            buf.rewind();
            VrActivity.nativeSubmitStillImage(w, h, buf);
            Log.i(TAG, "photo " + w + "x" + h + " mode=" + VrActivity.videoMode);
        } catch (Throwable e) {
            Log.w(TAG, "submit failed: " + e.getMessage());
        } finally {
            bmp.recycle();
        }
    }

    /** Browser thumbnail: left-eye center crop is applied by {@link ThumbnailCache}. */
    static Bitmap decodeThumb(byte[] jpeg) {
        if (jpeg == null || jpeg.length == 0) return null;
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, bounds);
            int sample = sampleForMaxEdge(bounds.outWidth, bounds.outHeight, THUMB_MAX_EDGE);
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            return BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, opts);
        } catch (Throwable e) {
            Log.w(TAG, "decodeThumb bytes failed: " + e.getMessage());
            return null;
        }
    }

    /** Thumbnail / still decode from a filesystem path (no full-file byte[]). */
    static Bitmap decodeThumbFile(String path) {
        return decodeSampledFile(path, THUMB_MAX_EDGE);
    }

    private static Bitmap decodeSampledFile(String path, int maxEdge) {
        if (path == null || path.isEmpty()) return null;
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
            int sample = sampleForMaxEdge(bounds.outWidth, bounds.outHeight, maxEdge);
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            return BitmapFactory.decodeFile(path, opts);
        } catch (Throwable e) {
            Log.w(TAG, "decode file failed: " + e.getMessage());
            return null;
        }
    }

    private static int sampleForMaxEdge(int w, int h, int maxEdge) {
        int sample = 1;
        int max = Math.max(w, h);
        while (max / sample > maxEdge) sample *= 2;
        return Math.max(1, sample);
    }
}
