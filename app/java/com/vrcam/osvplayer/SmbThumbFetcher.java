package com.vrcam.osvplayer;

import android.content.Context;
import android.graphics.Bitmap;
import android.media.MediaDataSource;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Locale;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * SMB thumbnails. Videos use {@link MediaDataSource} (not ProxyFileDescriptor) so
 * MediaMetadataRetriever can seek moov/keyframes over SMB more reliably.
 * Concurrent opens are limited — many parallel TCP sessions often fail silently.
 */
final class SmbThumbFetcher {
    private static final String TAG = "OsvSmbThumb";
    /** Below this, a single heap buffer is fine; above, spill to disk then subsample. */
    private static final long HEAP_THUMB_MAX = 2L * 1024L * 1024L;
    /** A few SMB thumb sessions in parallel. One-at-a-time made a folder feel stuck. */
    private static final Semaphore GATE = new Semaphore(3);

    private SmbThumbFetcher() {}

    static Bitmap fetch(Context context, BrowserEntry entry, SmbPlayCache playCache) {
        return fetch(context, entry, playCache, -1L);
    }

    /**
     * SMB thumb, or one frame at {@code timeUs} (short cover). {@code timeUs < 0}
     * keeps the regular 30/50/80% pick.
     */
    static Bitmap fetch(Context context, BrowserEntry entry, SmbPlayCache playCache, long timeUs) {
        if (entry == null || entry.isDir()) return null;
        if (entry.isPhoto()) return fetchStill(context, entry);
        if (playCache != null && playCache.isReady(entry)) {
            String cached = playCache.resolve(entry).getAbsolutePath();
            return timeUs >= 0L
                    ? ThumbnailCache.extractVideoAtFile(cached, timeUs)
                    : ThumbnailCache.extractFile(cached);
        }
        if (!SmbRepository.get().isConnected()) {
            Log.w(TAG, "skip video thumb: SMB not connected");
            return null;
        }
        boolean locked = false;
        try {
            locked = GATE.tryAcquire(40, TimeUnit.SECONDS);
            if (!locked) {
                Log.e(TAG, "thumb gate timeout " + entry.name);
                return null;
            }
            return fetchVideo(entry, timeUs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            Log.w(TAG, "thumb interrupted " + entry.name);
            return null;
        } finally {
            if (locked) GATE.release();
        }
    }

    private static Bitmap fetchVideo(BrowserEntry entry, long timeUs) {
        LocalRangeProxy.ContentSource src = null;
        try {
            src = SmbRepository.get().openContentSource(entry.path);
            final LocalRangeProxy.ContentSource source = src;
            final long fileSize = src.length() > 0 ? src.length() : entry.size;
            if (fileSize <= 0) {
                Log.e(TAG, "bad size " + entry.path);
                return null;
            }

            MediaDataSource ds = new MediaDataSource() {
                @Override
                public int readAt(long position, byte[] buffer, int offset, int size)
                        throws IOException {
                    if (position < 0 || buffer == null) {
                        throw new IOException("bad readAt args");
                    }
                    if (position >= fileSize) return -1;
                    int want = (int) Math.min(size, fileSize - position);
                    want = Math.min(want, buffer.length - offset);
                    if (want <= 0) return -1;
                    int n = source.readAt(position, buffer, offset, want);
                    return n <= 0 ? -1 : n;
                }

                @Override
                public long getSize() {
                    return fileSize;
                }

                @Override
                public void close() {
                    // ContentSource closed by fetchVideo finally.
                }
            };

            Bitmap b = timeUs >= 0L
                    ? ThumbnailCache.extractVideoAtMediaDataSource(ds, timeUs)
                    : ThumbnailCache.extractMediaDataSource(ds);
            if (b == null) {
                Log.e(TAG, "no frame " + entry.name + " size=" + fileSize + " t=" + timeUs);
            } else {
                Log.i(TAG, "ok " + entry.name + " " + b.getWidth() + "x" + b.getHeight());
            }
            return b;
        } catch (Throwable e) {
            Log.e(TAG, "fetch failed " + entry.path + ": " + e.getMessage());
            return null;
        } finally {
            if (src != null) {
                try {
                    src.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    /**
     * Still JPEG/PNG thumbs. Never allocate a multi‑hundred‑MB byte[] — that OOMs
     * after VR exit when the heap is already tight.
     */
    private static Bitmap fetchStill(Context context, BrowserEntry entry) {
        if (!SmbRepository.get().isConnected()) {
            Log.w(TAG, "skip still thumb: SMB not connected");
            return null;
        }
        boolean locked = false;
        LocalRangeProxy.ContentSource src = null;
        File tmp = null;
        try {
            locked = GATE.tryAcquire(40, TimeUnit.SECONDS);
            if (!locked) {
                Log.e(TAG, "still gate timeout " + entry.name);
                return null;
            }
            src = SmbRepository.get().openContentSource(entry.path);
            long size = src.length() > 0 ? src.length() : entry.size;
            if (size <= 0 || size > Integer.MAX_VALUE) {
                Log.e(TAG, "bad still size " + entry.path + " size=" + size);
                return null;
            }

            if (size <= HEAP_THUMB_MAX) {
                byte[] data = new byte[(int) size];
                byte[] chunk = new byte[256 * 1024];
                int off = 0;
                while (off < data.length) {
                    int want = Math.min(chunk.length, data.length - off);
                    int n = src.readAt(off, chunk, 0, want);
                    if (n <= 0) break;
                    System.arraycopy(chunk, 0, data, off, n);
                    off += n;
                }
                if (off <= 0) {
                    Log.e(TAG, "still empty read " + entry.name);
                    return null;
                }
                if (off < data.length) {
                    byte[] trimmed = new byte[off];
                    System.arraycopy(data, 0, trimmed, 0, off);
                    data = trimmed;
                }
                Bitmap b = ThumbnailCache.extractJpegBytes(data);
                if (b == null) Log.e(TAG, "still decode null " + entry.name);
                return b;
            }

            File dir = new File(context.getCacheDir(), "smb_thumb");
            if (!dir.isDirectory() && !dir.mkdirs()) return null;
            tmp = File.createTempFile("still_", suffixOf(entry), dir);
            byte[] chunk = new byte[256 * 1024];
            long written = 0;
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                while (written < size) {
                    int want = (int) Math.min(chunk.length, size - written);
                    int n = src.readAt(written, chunk, 0, want);
                    if (n <= 0) break;
                    fos.write(chunk, 0, n);
                    written += n;
                }
            }
            if (written <= 0) {
                Log.e(TAG, "still spill empty " + entry.name);
                return null;
            }
            Bitmap b = ThumbnailCache.extractStillFile(tmp.getAbsolutePath());
            if (b == null) Log.e(TAG, "still file decode null " + entry.name);
            return b;
        } catch (Throwable e) {
            Log.e(TAG, "still thumb failed " + entry.path + ": " + e.getMessage());
            return null;
        } finally {
            if (tmp != null) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
            if (src != null) {
                try {
                    src.close();
                } catch (Exception ignored) {
                }
            }
            if (locked) GATE.release();
        }
    }

    private static String suffixOf(BrowserEntry entry) {
        String name = entry.name != null ? entry.name : entry.path;
        if (name == null) return ".img";
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0 && slash < name.length() - 1) name = name.substring(slash + 1);
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot >= name.length() - 1) return ".img";
        String s = name.substring(dot).toLowerCase(Locale.US);
        if (s.length() > 8) return ".img";
        return s;
    }
}
