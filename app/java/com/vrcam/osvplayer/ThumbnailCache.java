package com.vrcam.osvplayer;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaCodec;
import android.media.MediaDataSource;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.LruCache;
import android.widget.ImageView;

import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.lang.ref.WeakReference;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Disk + memory thumbnail cache. Extracts one frame from the first video track (one channel).
 */
public final class ThumbnailCache {
    private static final String TAG = "OsvThumb";
    /**
     * Longest side kept after crop. Half of the previous 1024 cap so each thumb
     * decodes fewer pixels; still near the Quest grid cell size.
     */
    private static final int MAX_EDGE = 512;
    /**
     * Decode box before crop. SBS thumbs keep only the center quarter of the width,
     * so the frame must be decoded wider than {@link #MAX_EDGE}.
     */
    private static final int DECODE_EDGE = 1024;
    /** Short covers are only shown in ~96 dp cards; keep them small in memory. */
    private static final int MAX_COVER_EDGE = 256;
    /** Disk thumbnail directory cap. Oldest last-used files are deleted past this. */
    private static final long MAX_DISK_BYTES = 200L * 1024L * 1024L;
    /** Bump to invalidate previously saved bad SMB/local thumbs. */
    private static final String KEY_VER = "v9:";
    /** Short covers are cached by content UID + start time, not by path. */
    private static final String COVER_VER = "short:v2:";
    /** Center crop relative to fisheye diameter (keep inside the circle). */
    private static final float FISHEYE_CROP_FRAC = 0.58f;
    /** One retry only — repeated seeks were blocking the rest of the folder. */
    private static final int MAX_EXTRACT_ATTEMPTS = 2;
    private static final long RETRY_BASE_MS = 400L;
    /**
     * Only one MediaCodec 4K decode at a time. On PICO OS 6 mediaserver the
     * parallel 3840x3840 HEVC decodes used by the 3-thread thumb pool can wedge
     * the codec service; serialising keeps thumb extraction lightweight.
     */
    private static final Semaphore CODEC_GATE = new Semaphore(1);

    private final Context appCtx;
    private final File dir;
    private final LruCache<String, Bitmap> memory;
    private final ExecutorService pool = Executors.newFixedThreadPool(3);
    /** Latest ImageView waiting for a key (cells get rebound while a fetch is in flight). */
    private final ConcurrentHashMap<String, WeakReference<ImageView>> targets = new ConcurrentHashMap<>();
    private final Set<String> inflight = ConcurrentHashMap.newKeySet();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Object diskMu = new Object();
    /** True while VR/SMB playback owns the network — skip new thumb fetches. */
    private final AtomicBoolean paused = new AtomicBoolean(false);
    private final AtomicInteger pauseGen = new AtomicInteger(0);
    /** Network/extract jobs deferred while {@link #paused}; flushed on resume. */
    private final List<PendingThumb> pending = new ArrayList<>();

    private static final class PendingThumb {
        final WeakReference<ImageView> viewRef;
        final BrowserEntry entry;
        final SmbPlayCache playCache;
        final String playUrlOrNull;
        final boolean smb;
        final String key;
        final int attempts;

        PendingThumb(ImageView view, BrowserEntry entry, SmbPlayCache playCache,
                     String playUrlOrNull, boolean smb, String key, int attempts) {
            this.viewRef = new WeakReference<>(view);
            this.entry = entry;
            this.playCache = playCache;
            this.playUrlOrNull = playUrlOrNull;
            this.smb = smb;
            this.key = key;
            this.attempts = attempts;
        }
    }

    /** Pause thumbnail SMB/local work so play prefetch is not starved. */
    public void pauseForPlayback() {
        paused.set(true);
        pauseGen.incrementAndGet();
        DurationCache.pauseForPlayback();
        Log.i(TAG, "paused for playback");
    }

    public void resumeAfterPlayback() {
        paused.set(false);
        DurationCache.resumeAfterPlayback();
        Log.i(TAG, "resumed after playback");
        flushPending();
    }

    private boolean thumbWorkAllowed(int gen) {
        return !paused.get() && gen == pauseGen.get();
    }

    private void enqueuePending(ImageView view, BrowserEntry entry, SmbPlayCache playCache,
                                String playUrlOrNull, boolean smb, String key, int attempts) {
        if (view == null || entry == null || key == null) return;
        synchronized (pending) {
            for (Iterator<PendingThumb> it = pending.iterator(); it.hasNext(); ) {
                PendingThumb p = it.next();
                if (key.equals(p.key)) it.remove();
            }
            pending.add(new PendingThumb(view, entry, playCache, playUrlOrNull, smb, key, attempts));
        }
    }

    private void flushPending() {
        final List<PendingThumb> copy;
        synchronized (pending) {
            if (pending.isEmpty()) return;
            copy = new ArrayList<>(pending);
            pending.clear();
        }
        for (PendingThumb p : copy) {
            ImageView v = p.viewRef.get();
            if (v == null) continue;
            main.post(() -> {
                if (!p.key.equals(v.getTag())) return;
                if (p.smb) {
                    extractSmbAsync(v, p.entry, p.playCache, p.key, p.attempts);
                } else {
                    requestExtract(v, p.entry, p.playUrlOrNull, p.attempts);
                }
            });
        }
    }

    private void scheduleRetry(ImageView view, BrowserEntry entry, SmbPlayCache playCache,
                               String playUrlOrNull, boolean smb, String key, int nextAttempt) {
        if (nextAttempt >= MAX_EXTRACT_ATTEMPTS) return;
        long delay = RETRY_BASE_MS * (1L << Math.min(nextAttempt, 2));
        main.postDelayed(() -> {
            if (!key.equals(view.getTag())) return;
            if (paused.get()) {
                enqueuePending(view, entry, playCache, playUrlOrNull, smb, key, nextAttempt);
                return;
            }
            if (smb) {
                extractSmbAsync(view, entry, playCache, key, nextAttempt);
            } else {
                requestExtract(view, entry, playUrlOrNull, nextAttempt);
            }
        }, delay);
    }

    public ThumbnailCache(Context context) {
        appCtx = context.getApplicationContext();
        dir = new File(context.getCacheDir(), "osv_thumbs");
        if (!dir.exists()) dir.mkdirs();
        // Drop legacy v1/v2 jpg once (best-effort)
        File[] old = dir.listFiles();
        if (old != null) {
            for (File f : old) {
                // Keep files; key change alone invalidates. Optional cleanup of tiny broken thumbs.
                if (f.isFile() && f.length() > 0 && f.length() < 3000) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }
        }
        final int cacheKb = (int) (Runtime.getRuntime().maxMemory() / 1024 / 8);
        memory = new LruCache<String, Bitmap>(cacheKb) {
            @Override
            protected int sizeOf(String key, Bitmap value) {
                return value.getByteCount() / 1024;
            }
        };
        pool.execute(this::trimDiskIfNeeded);
    }

    private String cacheKey(BrowserEntry entry) {
        // path+size only (mtime from SMB jitters); versioned to drop bad caches
        return KEY_VER + (entry.smb ? "smb:" : "local:") + entry.path + "|" + entry.size;
    }

    public boolean hasCached(BrowserEntry entry) {
        String key = cacheKey(entry);
        Bitmap mem = memory.get(key);
        if (mem != null && !mem.isRecycled()) return true;
        return diskFile(key).exists();
    }

    /** Memory or disk thumbnail only. Does not decode the media file. */
    public Bitmap loadCached(BrowserEntry entry) {
        if (entry == null || entry.isDir()) return null;
        String key = cacheKey(entry);
        Bitmap mem = memory.get(key);
        if (mem != null && !mem.isRecycled()) {
            touch(diskFile(key));
            return mem;
        }
        File disk = diskFile(key);
        if (!disk.exists()) return null;
        Bitmap b = BitmapFactory.decodeFile(disk.getAbsolutePath());
        if (b == null) return null;
        touch(disk);
        memory.put(key, b);
        return b;
    }

    public void bind(ImageView view, BrowserEntry entry, String playUrlOrNull) {
        final String key = cacheKey(entry);
        view.setTag(key);
        Bitmap mem = memory.get(key);
        if (mem != null && !mem.isRecycled()) {
            touch(diskFile(key));
            view.setImageBitmap(mem);
            return;
        }
        view.setImageBitmap(null);
        // Keep parent/rounded plate; do not replace with a square ColorDrawable.
        File disk = diskFile(key);
        if (disk.exists()) {
            trackTarget(key, view);
            pool.execute(() -> {
                Bitmap b = BitmapFactory.decodeFile(disk.getAbsolutePath());
                if (b != null) {
                    touch(disk);
                    deliver(key, b);
                } else {
                    //noinspection ResultOfMethodCallIgnored
                    disk.delete();
                    requestExtract(view, entry, playUrlOrNull, 0);
                }
            });
            return;
        }
        requestExtract(view, entry, playUrlOrNull, 0);
    }

    /** Async SMB thumbnail (complete local cache or on-demand SMB read). */
    public void bindSmb(ImageView view, BrowserEntry entry, SmbPlayCache playCache) {
        final String key = cacheKey(entry);
        view.setTag(key);
        Bitmap mem = memory.get(key);
        if (mem != null && !mem.isRecycled()) {
            touch(diskFile(key));
            view.setImageBitmap(mem);
            return;
        }
        view.setImageBitmap(null);
        File disk = diskFile(key);
        if (disk.exists()) {
            trackTarget(key, view);
            pool.execute(() -> {
                Bitmap b = BitmapFactory.decodeFile(disk.getAbsolutePath());
                if (b != null) {
                    touch(disk);
                    deliver(key, b);
                } else {
                    //noinspection ResultOfMethodCallIgnored
                    disk.delete();
                    extractSmbAsync(view, entry, playCache, key, 0);
                }
            });
            return;
        }
        extractSmbAsync(view, entry, playCache, key, 0);
    }

    private void extractSmbAsync(ImageView view, BrowserEntry entry, SmbPlayCache playCache,
                                 String key, int attempt) {
        trackTarget(key, view);
        if (paused.get()) {
            enqueuePending(view, entry, playCache, null, true, key, attempt);
            return;
        }
        if (!inflight.add(key)) return;
        final int gen = pauseGen.get();
        pool.execute(() -> {
            boolean retry = false;
            try {
                if (!thumbWorkAllowed(gen)) {
                    enqueuePending(view, entry, playCache, null, true, key, attempt);
                    return;
                }
                Bitmap b = null;
                try {
                    DurationCache.beginNote(entry.prefsKey());
                    b = SmbThumbFetcher.fetch(appCtx, entry, playCache);
                } catch (Throwable e) {
                    Log.w(TAG, "smb thumb: " + e.getMessage());
                } finally {
                    DurationCache.endNote();
                }
                if (!thumbWorkAllowed(gen)) {
                    enqueuePending(view, entry, playCache, null, true, key, attempt);
                    return;
                }
                if (b == null) {
                    retry = true;
                    return;
                }
                deliver(key, b);
            } finally {
                inflight.remove(key);
            }
            if (retry) scheduleRetry(view, entry, playCache, null, true, key, attempt + 1);
        });
    }

    private void trackTarget(String key, ImageView view) {
        targets.put(key, new WeakReference<>(view));
    }

    /** Cache and paint whichever cell currently shows this key. */
    private void deliver(String key, Bitmap b) {
        memory.put(key, b);
        saveDisk(key, b);
        main.post(() -> {
            WeakReference<ImageView> ref = targets.get(key);
            ImageView v = ref != null ? ref.get() : null;
            if (v != null && key.equals(v.getTag())) v.setImageBitmap(b);
        });
    }

    private void requestExtract(ImageView view, BrowserEntry entry, String playUrlOrNull, int attempt) {
        if (entry.isDir()) return;
        final String key = cacheKey(entry);
        final String localPath = !entry.smb ? entry.path : null;
        final String httpUrl = entry.smb ? playUrlOrNull : null;
        if (localPath == null && (httpUrl == null || httpUrl.isEmpty())) return;
        trackTarget(key, view);
        if (paused.get()) {
            enqueuePending(view, entry, null, playUrlOrNull, false, key, attempt);
            return;
        }
        if (!inflight.add(key)) return;
        final int gen = pauseGen.get();
        final String prefsKey = entry.prefsKey();
        pool.execute(() -> {
            boolean retry = false;
            try {
                if (!thumbWorkAllowed(gen)) {
                    enqueuePending(view, entry, null, playUrlOrNull, false, key, attempt);
                    return;
                }
                Bitmap b = null;
                try {
                    DurationCache.beginNote(prefsKey);
                    b = localPath != null ? extractFile(localPath) : extractHttp(httpUrl);
                } catch (Throwable e) {
                    Log.w(TAG, "extract: " + e.getMessage());
                } finally {
                    DurationCache.endNote();
                }
                if (!thumbWorkAllowed(gen)) {
                    enqueuePending(view, entry, null, playUrlOrNull, false, key, attempt);
                    return;
                }
                if (b == null) {
                    retry = true;
                    return;
                }
                deliver(key, b);
            } finally {
                inflight.remove(key);
            }
            if (retry) scheduleRetry(view, entry, null, playUrlOrNull, false, key, attempt + 1);
        });
    }

    public void prefetchLocal(BrowserEntry entry) {
        if (entry == null || entry.isDir() || entry.smb) return;
        if (paused.get()) return;
        String key = cacheKey(entry);
        if (memory.get(key) != null || diskFile(key).exists()) return;
        final int gen = pauseGen.get();
        final String prefsKey = entry.prefsKey();
        pool.execute(() -> {
            if (!thumbWorkAllowed(gen)) return;
            Bitmap b;
            DurationCache.beginNote(prefsKey);
            try {
                b = extractFile(entry.path);
            } finally {
                DurationCache.endNote();
            }
            if (!thumbWorkAllowed(gen)) return;
            if (b == null || !isUsefulFrame(b)) return;
            memory.put(key, b);
            saveDisk(key, b);
        });
    }

    static Bitmap extractJpegBytes(byte[] jpeg) {
        try {
            Bitmap b = PhotoSession.decodeThumb(jpeg);
            if (b == null) return null;
            return processFrame(b);
        } catch (Throwable e) {
            Log.w(TAG, "extract jpeg bytes failed: " + e.getMessage());
            return null;
        }
    }

    /** Still JPEG/PNG from a path — subsample via BitmapFactory, never readAllBytes. */
    static Bitmap extractStillFile(String localPath) {
        try {
            Bitmap b = PhotoSession.decodeThumbFile(localPath);
            if (b == null) return null;
            return processFrame(b);
        } catch (Throwable e) {
            Log.w(TAG, "extract still file failed: " + e.getMessage());
            return null;
        }
    }

    private static boolean isJpegPath(String path) {
        return BrowserEntry.isStillImageName(path);
    }

    static Bitmap extractFile(String localPath) {
        if (isJpegPath(localPath)) {
            return extractStillFile(localPath);
        }
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        Bitmap b = null;
        try {
            r.setDataSource(localPath);
            b = pickFrame(r);
        } catch (Exception e) {
            Log.w(TAG, "extract file failed: " + e.getMessage());
        } finally {
            releaseQuiet(r);
        }
        if (b != null) return b;
        // PICO OS 6 / Android 16: MediaMetadataRetriever's frame decoder cannot
        // handle 4K HEVC (fisheye .osv / VR180 .mp4) — every option returns null
        // with "all codecs failed to extract frame" in logcat. Fall back to a
        // direct MediaCodec decode of a single frame, the same path the native
        // player uses, which works on OS 6.
        return extractFrameWithCodec(localPath);
    }

    static Bitmap extractFd(FileDescriptor fd) {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(fd);
            return pickFrame(r);
        } catch (Exception e) {
            Log.w(TAG, "extract fd failed: " + e.getMessage());
            return null;
        } finally {
            releaseQuiet(r);
        }
    }

    /** One frame at (or just before) {@code timeUs}, cropped exactly like a grid thumb. */
    static Bitmap extractVideoAtFile(String localPath, long timeUs) {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(localPath);
            return pickFrameAt(r, timeUs);
        } catch (Exception e) {
            Log.w(TAG, "extract at file failed: " + e.getMessage());
            return null;
        } finally {
            releaseQuiet(r);
        }
    }

    /** SMB / MediaDataSource variant of {@link #extractVideoAtFile}. */
    static Bitmap extractVideoAtMediaDataSource(MediaDataSource ds, long timeUs) {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(ds);
            return pickFrameAt(r, timeUs);
        } catch (Exception e) {
            Log.w(TAG, "extract at source failed: " + e.getMessage());
            return null;
        } finally {
            releaseQuiet(r);
        }
    }

    /**
     * Short cover (clip opening frame). Keyed by the video UID and start time so a
     * moved/renamed source still hits the same cover.
     */
    Bitmap loadCover(String uid, long startUs) {
        File f = coverFile(uid, startUs);
        if (f == null || !f.isFile()) return null;
        return BitmapFactory.decodeFile(f.getAbsolutePath());
    }

    void saveCover(String uid, long startUs, Bitmap b) {
        if (b == null) return;
        File f = coverFile(uid, startUs);
        if (f == null) return;
        try (FileOutputStream fos = new FileOutputStream(f)) {
            b.compress(Bitmap.CompressFormat.JPEG, 92, fos);
        } catch (Exception e) {
            Log.w(TAG, "save cover: " + e.getMessage());
        }
    }

    private File coverFile(String uid, long startUs) {
        if (uid == null || uid.isEmpty()) return null;
        File coverDir = new File(appCtx.getCacheDir(), "osv_shorts");
        if (!coverDir.isDirectory() && !coverDir.mkdirs()) return null;
        return new File(coverDir, md5(COVER_VER + uid + "|" + startUs) + ".jpg");
    }

    /** SMB video thumbs: seekable source without ProxyFileDescriptor. */
    static Bitmap extractMediaDataSource(MediaDataSource ds) {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(ds);
            // Skip getEmbeddedPicture — rare on camera VR files and adds costly SMB seeks.
            return pickFrame(r);
        } catch (Exception e) {
            Log.w(TAG, "extract MediaDataSource failed: " + e.getMessage());
            return null;
        } finally {
            releaseQuiet(r);
        }
    }

    private static Bitmap extractHttp(String httpUrl) {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(httpUrl, new java.util.HashMap<>());
            return pickFrame(r);
        } catch (Exception e) {
            Log.w(TAG, "extract http failed: " + e.getMessage());
            return null;
        } finally {
            releaseQuiet(r);
        }
    }

    /** Fractions of duration. Nearest keyframe; at most three seeks. */
    private static final float[] THUMB_FRACTIONS = {0.30f, 0.50f, 0.80f};

    private static Bitmap pickFrame(MediaMetadataRetriever r) {
        long durUs = durationUs(r);
        DurationCache.noteDurationUs(durUs);
        if (durUs <= 0) {
            Log.w(TAG, "thumb skip: no duration");
            return null;
        }
        for (int i = 0; i < THUMB_FRACTIONS.length; i++) {
            long t = (long) (durUs * THUMB_FRACTIONS[i]);
            if (t >= durUs) t = durUs - 1;
            Bitmap frame = frameAt(r, t);
            if (frame == null) continue;
            boolean last = i == THUMB_FRACTIONS.length - 1;
            if (!last && !isUsefulFrame(frame)) {
                frame.recycle();
                continue;
            }
            return processFrame(frame);
        }
        return null;
    }

    /** Exact-time cover for a short; same crop / downscale path as browse thumbs. */
    private static Bitmap pickFrameAt(MediaMetadataRetriever r, long timeUs) {
        long durUs = durationUs(r);
        DurationCache.noteDurationUs(durUs);
        long t = Math.max(0L, timeUs);
        if (durUs > 0L && t >= durUs) t = durUs - 1;
        Bitmap frame = frameAt(r, t);
        if (frame == null) return null;
        return processFrameTo(frame, MAX_COVER_EDGE);
    }

    /** Container duration in microseconds. METADATA_KEY_DURATION is milliseconds. */
    private static long durationUs(MediaMetadataRetriever r) {        try {
            String dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (dur == null) return 0L;
            long ms = Long.parseLong(dur.trim());
            return ms > 0 ? ms * 1000L : 0L;
        } catch (Exception e) {
            return 0L;
        }
    }

    private static Bitmap frameAt(MediaMetadataRetriever r, long timeUs) {
        // PICO OS 6 / Android 16: getScaledFrameAtTime() routes through the codec's
        // thumbnail_mode, which cannot decode 3840x3840 HEVC fisheye frames
        // (logcat: "all codecs failed to extract frame" / "extractInternal error -38").
        // That failure throws; a single outer catch would swallow it and skip the
        // full-resolution getFrameAtTime() fallback entirely. Try each decode path
        // independently so a broken scaled decoder cannot kill the whole thumbnail.
        if (Build.VERSION.SDK_INT >= 27) {
            try {
                Bitmap scaled = r.getScaledFrameAtTime(
                        timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, DECODE_EDGE, DECODE_EDGE);
                if (scaled != null) return scaled;
            } catch (Throwable t) {
                Log.w(TAG, "scaled frame failed: " + t);
            }
        }
        // Full-resolution decode: reliable on OS6 where thumbnail_mode is broken.
        try {
            Bitmap full = r.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            if (full != null) return full;
        } catch (Throwable t) {
            Log.w(TAG, "full frame failed: " + t);
        }
        // Last resort: closest frame with no sync-option constraint.
        try {
            return r.getFrameAtTime();
        } catch (Throwable t) {
            Log.w(TAG, "fallback frame failed: " + t);
            return null;
        }
    }

    /**
     * Decode one frame with MediaCodec directly. Used when MediaMetadataRetriever
     * cannot decode 4K HEVC on PICO OS 6. Selects the first video track (an .osv
     * has two HEVC tracks; either lens is fine for a thumbnail), seeks near the
     * requested time, and renders one output frame into an ImageReader.
     */
    private static Bitmap extractFrameWithCodec(String path) {
        boolean locked = false;
        try {
            locked = CODEC_GATE.tryAcquire(15, TimeUnit.SECONDS);
            if (!locked) {
                Log.w(TAG, "codec gate timeout " + path);
                return null;
            }
            return extractFrameWithCodecLocked(path);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            if (locked) CODEC_GATE.release();
        }
    }

    private static Bitmap extractFrameWithCodecLocked(String path) {
        MediaExtractor ex = new MediaExtractor();
        MediaCodec codec = null;
        ImageReader reader = null;
        try {
            ex.setDataSource(path);
            int track = -1;
            MediaFormat fmt = null;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    track = i;
                    fmt = f;
                    break;
                }
            }
            if (track < 0 || fmt == null) return null;
            int width = fmt.getInteger(MediaFormat.KEY_WIDTH);
            int height = fmt.getInteger(MediaFormat.KEY_HEIGHT);
            if (width <= 0 || height <= 0 || width > 8192 || height > 8192) return null;

            ex.selectTrack(track);
            long durUs = 0;
            if (fmt.containsKey(MediaFormat.KEY_DURATION)) {
                durUs = fmt.getLong(MediaFormat.KEY_DURATION);
            }
            long seekUs = durUs > 0 ? (long) (durUs * 0.30) : 0L;
            ex.seekTo(seekUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC);

            String mime = fmt.getString(MediaFormat.KEY_MIME);
            codec = MediaCodec.createDecoderByType(mime);
            reader = ImageReader.newInstance(width, height,
                    ImageFormat.YUV_420_888, 2);
            codec.configure(fmt, reader.getSurface(), null, 0);
            codec.start();

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            final long timeoutUs = 2_000_000L;
            boolean inputEos = false;
            boolean done = false;
            int maxFrames = 0;
            Bitmap result = null;
            while (!done) {
                // Feed decoded input.
                if (!inputEos) {
                    int inIdx = codec.dequeueInputBuffer(timeoutUs);
                    if (inIdx >= 0) {
                        java.nio.ByteBuffer in = codec.getInputBuffer(inIdx);
                        int n = in == null ? 0 : ex.readSampleData(in, 0);
                        if (n < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputEos = true;
                        } else {
                            long pts = ex.getSampleTime();
                            codec.queueInputBuffer(inIdx, 0, n, pts, 0);
                            ex.advance();
                        }
                    }
                }
                int outIdx = codec.dequeueOutputBuffer(info, timeoutUs);
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED
                        || outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    continue;
                }
                if (outIdx < 0) continue;
                // Render this frame to the ImageReader surface.
                codec.releaseOutputBuffer(outIdx, true);
                Image img = reader.acquireLatestImage();
                if (img != null) {
                    try {
                        Bitmap frame = imageToBitmap(img);
                        if (frame != null && isUsefulFrame(frame)) {
                            result = processFrame(frame);
                            done = true;
                        } else if (frame != null) {
                            frame.recycle();
                        }
                    } finally {
                        img.close();
                    }
                }
                if (++maxFrames > 24) break; // don't spin through a whole clip
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
            }
            if (result == null) Log.w(TAG, "codec frame: no usable frame " + path);
            return result;
        } catch (Throwable t) {
            Log.w(TAG, "codec frame failed: " + t);
            return null;
        } finally {
            if (codec != null) {
                try { codec.stop(); } catch (Throwable ignored) {}
                try { codec.release(); } catch (Throwable ignored) {}
            }
            if (reader != null) {
                try { reader.close(); } catch (Throwable ignored) {}
            }
            ex.release();
        }
    }

    /** Convert a YUV420 ImageReader frame into an RGB Bitmap, subsampled to a
     *  bounded size so a 4K decode never allocates a 60 MB int[] for a thumb. */
    private static Bitmap imageToBitmap(Image image) {
        Image.Plane[] planes = image.getPlanes();
        if (planes == null || planes.length < 3) return null;
        int sw = image.getWidth();
        int sh = image.getHeight();
        if (sw <= 0 || sh <= 0) return null;
        float scale = Math.min(1f, DECODE_EDGE / (float) Math.max(sw, sh));
        int w = Math.max(1, Math.round(sw * scale));
        int h = Math.max(1, Math.round(sh * scale));
        int[] argb = new int[w * h];
        java.nio.ByteBuffer yBuf = planes[0].getBuffer();
        java.nio.ByteBuffer uBuf = planes[1].getBuffer();
        java.nio.ByteBuffer vBuf = planes[2].getBuffer();
        int yRow = planes[0].getRowStride();
        int uRow = planes[1].getRowStride();
        int vRow = planes[2].getRowStride();
        int yPix = planes[0].getPixelStride();
        int uPix = planes[1].getPixelStride();
        int vPix = planes[2].getPixelStride();
        for (int j = 0; j < h; j++) {
            int sy = Math.min(sh - 1, Math.round(j / scale));
            int yOff = sy * yRow;
            int uvOff = (sy / 2) * uRow;
            for (int i = 0; i < w; i++) {
                int sx = Math.min(sw - 1, Math.round(i / scale));
                int y = yBuf.get(yOff + sx * yPix) & 0xff;
                int u = uBuf.get(uvOff + (sx / 2) * uPix) & 0xff;
                int v = vBuf.get(uvOff + (sx / 2) * vPix) & 0xff;
                int c = y - 16;
                if (c < 0) c = 0;
                int d = u - 128;
                int e = v - 128;
                int r = clamp255((298 * c + 409 * e + 128) >> 8);
                int g = clamp255((298 * c - 100 * d - 208 * e + 128) >> 8);
                int b = clamp255((298 * c + 516 * d + 128) >> 8);
                argb[j * w + i] = 0xFF000000 | (r << 16) | (g << 8) | b;
            }
        }
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        out.setPixels(argb, 0, w, 0, 0, w, h);
        return out;
    }

    private static int clamp255(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }

    /** Reject solid black / near-empty decode failures. */
    static boolean isUsefulFrame(Bitmap b) {
        if (b == null || b.getWidth() < 8 || b.getHeight() < 8) return false;
        int w = b.getWidth();
        int h = b.getHeight();
        int samples = 0;
        long lumSum = 0;
        int nonBlack = 0;
        // Sample a grid in the center (fisheye content lives there)
        for (int y = h / 4; y < h * 3 / 4; y += Math.max(1, h / 16)) {
            for (int x = w / 4; x < w * 3 / 4; x += Math.max(1, w / 16)) {
                int c = b.getPixel(x, y);
                int l = (Color.red(c) * 3 + Color.green(c) * 6 + Color.blue(c)) / 10;
                lumSum += l;
                if (l > 14) nonBlack++;
                samples++;
            }
        }
        if (samples < 4) return false;
        double avg = lumSum / (double) samples;
        double ratio = nonBlack / (double) samples;
        // Slightly looser than before — dark fisheye intros were rejected too often.
        return avg > 8.0 && ratio > 0.05;
    }

    /** Dark corners + brighter center ≈ circular fisheye in a rectangular frame. */
    private static boolean looksLikeFisheye(Bitmap b) {
        int w = b.getWidth();
        int h = b.getHeight();
        if (w < 32 || h < 32) return false;
        int inset = Math.max(1, Math.min(w, h) / 32);
        int[] corners = new int[]{
                lumAt(b, inset, inset),
                lumAt(b, w - 1 - inset, inset),
                lumAt(b, inset, h - 1 - inset),
                lumAt(b, w - 1 - inset, h - 1 - inset)
        };
        int cornerAvg = (corners[0] + corners[1] + corners[2] + corners[3]) / 4;
        int center = lumAt(b, w / 2, h / 2);
        // Typical OSV: near-black outside the circle, content in the middle.
        return cornerAvg < 28 && center > cornerAvg + 25;
    }

    private static int lumAt(Bitmap b, int x, int y) {
        int c = b.getPixel(x, y);
        return (Color.red(c) * 3 + Color.green(c) * 6 + Color.blue(c)) / 10;
    }

    /**
     * Crop a rectangle from the fisheye circle center (least distortion), then downscale.
     * Non-fisheye frames are only scaled.
     */
    private static Bitmap processFrame(Bitmap src) {
        return processFrameTo(src, MAX_EDGE);
    }

    /** Same crop rules as {@link #processFrame}, but to a caller-chosen longest side. */
    private static Bitmap processFrameTo(Bitmap src, int maxEdge) {
        Bitmap work = src;
        int w = src.getWidth();
        int h = src.getHeight();
        // Q3U-style TB dual fisheye: height == 2*width → use top square.
        if (w >= 16 && h == w * 2) {
            Bitmap top = Bitmap.createBitmap(src, 0, 0, w, w);
            if (top != src) src.recycle();
            work = looksLikeFisheye(top) ? cropFisheyeCenter(top) : top;
        } else if (looksLikeFisheye(src)) {
            work = cropFisheyeCenter(src);
        } else if (Mp4Probe.isApproxSbsErpAspect(w, h)) {
            // VR180 SBS ERP (~2:1): left eye, then center strip at half that width.
            int leftW = w / 2;
            int cropW = Math.max(1, leftW / 2);
            int x = Math.max(0, (leftW - cropW) / 2);
            if (x + cropW > w) cropW = w - x;
            Bitmap center = Bitmap.createBitmap(src, x, 0, cropW, h);
            if (center != src) src.recycle();
            work = center;
        }
        return scaleDown(work, maxEdge);
    }

    /**
     * Take a landscape rectangle inside the inscribed fisheye circle.
     * Diameter ≈ min(w,h); crop ~58% of that as width, 3:4 aspect (fills square cells well).
     */
    private static Bitmap cropFisheyeCenter(Bitmap src) {
        int w = src.getWidth();
        int h = src.getHeight();
        int diam = Math.min(w, h);
        int cropW = Math.max(16, Math.round(diam * FISHEYE_CROP_FRAC));
        // Slightly taller than wide so the square thumb cell stays filled after CENTER_CROP.
        int cropH = Math.max(16, Math.round(cropW * 0.85f));
        if (cropW > w) cropW = w;
        if (cropH > h) cropH = h;
        int left = (w - cropW) / 2;
        int top = (h - cropH) / 2;
        Bitmap cropped = Bitmap.createBitmap(src, left, top, cropW, cropH);
        if (cropped != src) src.recycle();
        return cropped;
    }

    private static Bitmap scaleDown(Bitmap src, int maxEdge) {
        int w = src.getWidth();
        int h = src.getHeight();
        float scale = Math.min(1f, maxEdge / (float) Math.max(w, h));
        if (scale >= 0.999f) return src;
        int nw = Math.max(1, Math.round(w * scale));
        int nh = Math.max(1, Math.round(h * scale));
        Bitmap out = Bitmap.createScaledBitmap(src, nw, nh, true);
        if (out != src) src.recycle();
        return out;
    }

    private File diskFile(String key) {
        return new File(dir, md5(key) + ".jpg");
    }

    private void touch(File disk) {
        if (disk == null) return;
        synchronized (diskMu) {
            if (!disk.exists()) return;
            //noinspection ResultOfMethodCallIgnored
            disk.setLastModified(System.currentTimeMillis());
        }
    }

    private void saveDisk(String key, Bitmap b) {
        synchronized (diskMu) {
            try (FileOutputStream fos = new FileOutputStream(diskFile(key))) {
                b.compress(Bitmap.CompressFormat.JPEG, 92, fos);
            } catch (Exception e) {
                Log.w(TAG, "save thumb: " + e.getMessage());
                return;
            }
            trimDiskIfNeeded();
        }
    }

    /** Delete least-recently-used thumbnails until the directory is within {@link #MAX_DISK_BYTES}. */
    private void trimDiskIfNeeded() {
        synchronized (diskMu) {
            trimDiskLocked();
        }
    }

    private void trimDiskLocked() {
        File[] files = dir.listFiles();
        if (files == null || files.length == 0) return;
        long total = 0;
        List<File> thumbs = new ArrayList<>();
        for (File f : files) {
            if (f == null || !f.isFile()) continue;
            total += f.length();
            thumbs.add(f);
        }
        if (total <= MAX_DISK_BYTES) return;
        Collections.sort(thumbs, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
        int removed = 0;
        for (File f : thumbs) {
            if (total <= MAX_DISK_BYTES) break;
            long len = f.length();
            if (f.delete()) {
                total -= len;
                removed++;
            }
        }
        Log.i(TAG, "trimmed thumbs removed=" + removed + " remainBytes=" + total);
    }

    private static void releaseQuiet(MediaMetadataRetriever r) {
        try {
            r.release();
        } catch (Exception ignored) {
        }
    }

    private static String md5(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] d = md.digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) sb.append(String.format(Locale.US, "%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode());
        }
    }
}
