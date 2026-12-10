package com.vrcam.osvplayer;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.MediaDataSource;
import android.media.MediaMetadataRetriever;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Browse-grid media duration: memory + prefs, filled by thumb extract or async probe.
 */
public final class DurationCache {
    private static final String TAG = "OsvDur";
    private static final String PREFS = "osv_duration";

    public interface Listener {
        void onDuration(long durationUs);
    }

    private static final ConcurrentHashMap<String, Long> memory = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, List<Listener>> watchers = new ConcurrentHashMap<>();
    private static final Set<String> inflight = ConcurrentHashMap.newKeySet();
    private static final ExecutorService pool = Executors.newFixedThreadPool(2);
    private static final Handler main = new Handler(Looper.getMainLooper());
    /** Set around thumb extract so {@link #noteDurationUs} can store without a key arg. */
    private static final ThreadLocal<String> noteKey = new ThreadLocal<>();
    private static final AtomicBoolean paused = new AtomicBoolean(false);

    private static volatile SharedPreferences prefs;

    private DurationCache() {}

    public static void pauseForPlayback() {
        paused.set(true);
    }

    public static void resumeAfterPlayback() {
        paused.set(false);
    }

    public static void beginNote(String key) {
        if (key != null && !key.isEmpty()) noteKey.set(key);
    }

    public static void endNote() {
        noteKey.remove();
    }

    /** Called from thumbnail pickFrame on the extract thread. */
    public static void noteDurationUs(long durationUs) {
        if (durationUs <= 0) return;
        String key = noteKey.get();
        if (key == null || key.isEmpty()) return;
        put(null, key, durationUs);
    }

    public static void put(Context ctx, String key, long durationUs) {
        if (key == null || key.isEmpty() || durationUs <= 0) return;
        Long prev = memory.put(key, durationUs);
        SharedPreferences sp = sp(ctx);
        if (sp != null) {
            try {
                sp.edit().putLong(key, durationUs).apply();
            } catch (Exception ignored) {
            }
        }
        // Notify once when first known (or value changes).
        if (prev == null || prev.longValue() != durationUs) {
            notifyWatchers(key, durationUs);
        }
    }

    /**
     * Known duration in microseconds, or 0. Checks memory, disk prefs, then VideoPrefs.
     */
    public static long get(Context ctx, BrowserEntry entry) {
        if (entry == null || !entry.isVideo()) return 0L;
        return get(ctx, entry.prefsKey());
    }

    public static long get(Context ctx, String key) {
        if (key == null || key.isEmpty()) return 0L;
        Long mem = memory.get(key);
        if (mem != null && mem > 0L) return mem;
        SharedPreferences sp = sp(ctx);
        if (sp != null) {
            try {
                long disk = sp.getLong(key, 0L);
                if (disk > 0L) {
                    memory.put(key, disk);
                    return disk;
                }
            } catch (Exception ignored) {
            }
        }
        if (ctx != null) {
            VideoPrefs.State s = VideoPrefs.load(ctx, key);
            if (s != null && s.durationUs > 0L) {
                put(ctx, key, s.durationUs);
                return s.durationUs;
            }
        }
        return 0L;
    }

    /** H:MM:SS or M:SS (YouTube-style). */
    public static String formatUs(long durationUs) {
        if (durationUs <= 0L) return "";
        long sec = durationUs / 1_000_000L;
        long h = sec / 3600L;
        long m = (sec % 3600L) / 60L;
        long s = sec % 60L;
        if (h > 0L) {
            return String.format(Locale.US, "%d:%02d:%02d", h, m, s);
        }
        return String.format(Locale.US, "%d:%02d", m, s);
    }

    /**
     * Watch for duration and probe if still unknown.
     * SMB network probe only when {@code thumbCached} — otherwise thumb extract
     * will call {@link #noteDurationUs} and we avoid a second SMB open.
     */
    public static void request(Context ctx, BrowserEntry entry, SmbPlayCache playCache,
                               boolean thumbCached, Listener listener) {
        if (ctx == null || entry == null || !entry.isVideo() || listener == null) return;
        final String key = entry.prefsKey();
        addWatcher(key, listener);
        long known = get(ctx, key);
        if (known > 0L) {
            main.post(() -> listener.onDuration(known));
            return;
        }
        if (paused.get()) return;
        if (!inflight.add(key)) return;
        final Context app = ctx.getApplicationContext();
        final BrowserEntry e = entry;
        final SmbPlayCache cache = playCache;
        final boolean allowSmbProbe = thumbCached;
        pool.execute(() -> {
            long us = 0L;
            try {
                if (paused.get()) return;
                // Thumb extract may have filled cache while we were queued.
                us = get(app, key);
                if (us > 0L) return;
                if (!e.smb) {
                    us = probeLocal(e.path);
                } else if (cache != null && cache.isReady(e)) {
                    us = probeLocal(cache.resolve(e).getAbsolutePath());
                } else if (allowSmbProbe) {
                    us = probeSmb(e);
                }
                if (us > 0L) put(app, key, us);
            } catch (Throwable t) {
                Log.w(TAG, "probe failed " + e.name + ": " + t.getMessage());
            } finally {
                inflight.remove(key);
            }
        });
    }

    private static void addWatcher(String key, Listener listener) {
        watchers.compute(key, (k, list) -> {
            List<Listener> out = list != null ? list : new ArrayList<>();
            // Keep only the latest cell for this key (grid rebuild).
            out.clear();
            out.add(listener);
            return out;
        });
    }

    private static void notifyWatchers(String key, long durationUs) {
        List<Listener> list = watchers.get(key);
        if (list == null || list.isEmpty()) return;
        final Listener[] copy;
        synchronized (list) {
            copy = list.toArray(new Listener[0]);
        }
        main.post(() -> {
            for (Listener l : copy) {
                try {
                    l.onDuration(durationUs);
                } catch (Exception ignored) {
                }
            }
        });
    }

    private static SharedPreferences sp(Context ctx) {
        if (prefs != null) return prefs;
        if (ctx == null) return null;
        synchronized (DurationCache.class) {
            if (prefs == null) {
                prefs = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            }
            return prefs;
        }
    }

    private static long probeLocal(String path) {
        if (path == null || path.isEmpty()) return 0L;
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(path);
            return readDurationUs(r);
        } catch (Exception e) {
            return 0L;
        } finally {
            releaseQuiet(r);
        }
    }

    private static long probeSmb(BrowserEntry entry) {
        if (entry == null || !SmbRepository.get().isConnected()) return 0L;
        LocalRangeProxy.ContentSource src = null;
        try {
            src = SmbRepository.get().openContentSource(entry.path);
            final LocalRangeProxy.ContentSource source = src;
            final long fileSize = src.length() > 0 ? src.length() : entry.size;
            if (fileSize <= 0) return 0L;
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
                }
            };
            MediaMetadataRetriever r = new MediaMetadataRetriever();
            try {
                r.setDataSource(ds);
                return readDurationUs(r);
            } finally {
                releaseQuiet(r);
            }
        } catch (Throwable e) {
            Log.w(TAG, "smb probe: " + e.getMessage());
            return 0L;
        } finally {
            if (src != null) {
                try {
                    src.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    static long readDurationUs(MediaMetadataRetriever r) {
        try {
            String dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (dur == null) return 0L;
            long ms = Long.parseLong(dur.trim());
            return ms > 0 ? ms * 1000L : 0L;
        } catch (Exception e) {
            return 0L;
        }
    }

    private static void releaseQuiet(MediaMetadataRetriever r) {
        try {
            r.release();
        } catch (Exception ignored) {
        }
    }
}
