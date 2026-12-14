package com.vrcam.osvplayer;

import android.app.AlertDialog;
import android.app.NativeActivity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.Log;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public class VrActivity extends NativeActivity {
    private static final String TAG = "OsvVr";
    public static final String EXTRA_VIDEO_PATH = "video_path";
    public static final String EXTRA_VIDEO_FD = "video_fd";

    static {
        System.loadLibrary("openxr_loader");
        System.loadLibrary("player");
    }

    /** Set by Launcher before startActivity (same process). */
    public static String videoPath = "";
    public static int videoFd = -1;
    /** Stable prefs key: (smb|local):path|size — set by Launcher before VR. */
    public static String videoKey = "";
    /**
     * Content URI from the system file browser ({@code content://…}).
     * Stab / side readers reopen this; the display name in {@link #videoPath} is not a path.
     */
    public static String contentUri = "";
    /** 190-FISHEYE (.osv), 200-FISHEYE-TB (Q3U), SBS-ERP-VR180 (~2:1), 2D (other MP4/JPEG). */
    public static String videoMode = "190-FISHEYE";
    /** Still photo browse (SBS ERP or flat 2D by aspect) instead of a video decoder. */
    public static boolean photoMode = false;
    /**
     * When set (≥0) the next playback starts at this media time instead of the saved
     * resume point. Used by the Shorts page to jump to a clip's opening frame.
     * Consumed by {@link #getResumePositionUs()} once.
     */
    public static volatile long pendingStartPositionUs = -1L;

    /** Current-folder .osv playlist (browse order). Set by Launcher before VR. */
    public static final List<BrowserEntry> playQueue = new ArrayList<>();
    public static int playQueueIndex = -1;

    /**
     * One Shorts-page clip: the source video plus the media range it plays.
     * {@link #uid} keeps cover-cache keys stable, {@link #host} remembers the SMB
     * server so a later reconnect can find the file again.
     */
    public static final class ShortClip {
        public final String uid;
        public final BrowserEntry entry;
        public final long startUs;
        public final long endUs;
        public final String host;

        public ShortClip(String uid, BrowserEntry entry, long startUs, long endUs, String host) {
            this.uid = uid != null ? uid : "";
            this.entry = entry;
            this.startUs = startUs;
            this.endUs = endUs;
            this.host = host != null ? host : "";
        }
    }

    /**
     * Shorts-page clip queue in grid order, set only when playback was opened from the
     * Shorts page. While it is active the HUD prev/next buttons walk the clips
     * ({@link #shortsQueueIndex} ± 1) instead of the folder the source file lives in.
     */
    public static final List<ShortClip> shortsQueue = new ArrayList<>();
    /** Written from the VR (GL) thread by feed-loop advance, read by the launcher. */
    public static volatile int shortsQueueIndex = -1;
    /**
     * True from the moment a Shorts clip is opened until a normal (folder / external)
     * playback replaces it. Deliberately independent of {@link #shortsQueue} contents:
     * if the queue were ever emptied by accident, the HUD prev/next buttons must merely
     * go disabled — never fall through to the source file's folder queue.
     */
    public static volatile boolean shortsPlayback = false;
    /**
     * Non-zero after HUD prev/next: Launcher should play queue[index + delta].
     * Written from VR thread / UI; consumed on launcher resume.
     */
    public static final AtomicInteger pendingPlayDelta = new AtomicInteger(0);
    /**
     * Feed-loop hand-off: native reached the end of a clip and the next clip lives in
     * another file, so playback must exit and the launcher should reopen
     * {@code shortsQueue[shortsQueueIndex]} (the index was already advanced).
     */
    public static final AtomicBoolean pendingShortLoopNext = new AtomicBoolean(false);
    /**
     * After HUD delete of a video (or last photo): Launcher should open
     * {@link #playQueue}[{@link #playQueueIndex}] if the queue is non-empty.
     */
    public static final AtomicBoolean pendingPlayCurrent = new AtomicBoolean(false);
    /** After a successful HUD delete, launcher should refresh the folder listing. */
    public static final AtomicBoolean pendingBrowseReload = new AtomicBoolean(false);

    /**
     * Set when VR exits back to the launcher so the 2D browse window (hidden by
     * LauncherActivity.launchVrNow on OS 6) is restored exactly once, and not by
     * the extra onResume that fires while the VR session is still starting.
     */
    public static final AtomicBoolean returnedFromVr = new AtomicBoolean(false);
    /** Path removed by HUD delete — launcher drops it from folder playlists before next play. */
    public static volatile String pendingDeletedPath = null;
    /**
     * Video entry queued by HUD delete. Launcher unlinks it only after the native
     * loop has stopped and released the decoder/SMB handle; deleting on the GL
     * thread while the file is still open is what used to freeze playback.
     */
    public static volatile BrowserEntry pendingDeleteEntry = null;

    /** {@link #deleteCurrentMedia()} results for native HUD. */
    public static final int DELETE_OK_STAY = 0;
    public static final int DELETE_OK_EXIT = 1;
    public static final int DELETE_SMB_DENIED = 2;
    public static final int DELETE_FAILED = 3;
    public static final int DELETE_NONE = 4;

    /** Native android_main still running — Launcher must wait before next startVr. */
    private static final AtomicBoolean sNativeLoopRunning = new AtomicBoolean(false);

    /** SMB session this activity opened; only this instance may release it. */
    private SmbStreamingSession mOwnedSmbSession;

    /** Headset media volume; the HUD slider drives this instead of an in-app gain. */
    private AudioManager mAudioManager;

    /** Serializes short-clip metadata writes (UID hashing may touch SMB). */
    private final ExecutorService mShortIo = Executors.newSingleThreadExecutor();

    private final Object stabGate = new Object();
    private OsvStabIo stabIo;
    private boolean stabClosed;

    public static boolean isNativeLoopRunning() {
        return sNativeLoopRunning.get();
    }

    /** Called from native android_main. */
    public static void setNativeLoopRunning(boolean running) {
        sNativeLoopRunning.set(running);
        Log.i(TAG, "nativeLoopRunning=" + running);
    }

    /** Wait until previous native VR loop exits (or timeout). */
    public static boolean awaitNativeLoopIdle(long timeoutMs) {
        long deadline = System.currentTimeMillis() + Math.max(0, timeoutMs);
        while (sNativeLoopRunning.get()) {
            if (System.currentTimeMillis() >= deadline) {
                Log.w(TAG, "awaitNativeLoopIdle timeout");
                return false;
            }
            try {
                Thread.sleep(40);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        Intent intent = getIntent();
        if (intent != null) {
            String extra = intent.getStringExtra(EXTRA_VIDEO_PATH);
            if (extra != null && !extra.isEmpty()) {
                videoPath = extra;
            }
            ParcelFileDescriptor pfd = intent.getParcelableExtra(EXTRA_VIDEO_FD);
            if (pfd != null) {
                videoFd = pfd.detachFd();
            }
        }
        // Capture the session Launcher just started — do not release via delayed onStop.
        mOwnedSmbSession = SmbStreamingSession.peekCurrent();
        super.onCreate(savedInstanceState);
        // Hardware volume keys should move the same media stream the HUD controls.
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
    }

    @Override
    public void onBackPressed() {
        exitToLauncher();
    }

    public void exitToLauncher() {
        runOnUiThread(() -> {
            // Signal the launcher to restore its 2D window (hidden on OS 6 when VR began).
            returnedFromVr.set(true);
            // Never finishAndRemoveTask(): it leaves Quest shell with a zombie process
            // that cannot relaunch until force-stop.
            Intent intent = new Intent(this, LauncherActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP
                    | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            startActivity(intent);
            finish();
        });
    }

    @Override
    protected void onStop() {
        videoFd = -1;
        // Do NOT release SMB here — races with the next video's SmbStreamingSession.start().
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        videoFd = -1;
        final SmbStreamingSession owned = mOwnedSmbSession;
        mOwnedSmbSession = null;
        if (owned != null) {
            new Thread(() -> {
                try {
                    SmbStreamingSession.releaseOwned(owned);
                } catch (Exception ignored) {
                }
            }, "osv-smb-rel").start();
        }
        // Let queued clip saves finish; they hold no Activity references.
        mShortIo.shutdown();
        super.onDestroy();
    }

    /**
     * Called from the native render thread before it joins the decoder worker.
     * Releasing the SMB proxy/source off-thread unblocks a read that is stuck in
     * download, so player stop cannot freeze the VR frame loop.
     */
    public void releaseSmbForExit() {
        final SmbStreamingSession owned = mOwnedSmbSession;
        mOwnedSmbSession = null;
        if (owned == null) return;
        new Thread(() -> {
            try {
                SmbStreamingSession.releaseOwned(owned);
            } catch (Exception e) {
                Log.w(TAG, "release on exit: " + e.getMessage());
            }
        }, "osv-smb-exit").start();
    }

    public String getVideoPath() {
        return videoPath != null ? videoPath : "";
    }

    public int getVideoFd() {
        return videoFd;
    }

    public String getVideoKey() {
        return videoKey != null ? videoKey : "";
    }

    public String getVideoMode() {
        return videoMode != null && !videoMode.isEmpty() ? videoMode : "190-FISHEYE";
    }

    public boolean isPhotoMode() {
        return photoMode;
    }

    /** Native stabilizer is about to open a side reader. */
    public void stabPrepare() {
        OsvStabIo old;
        synchronized (stabGate) {
            stabClosed = false;
            old = stabIo;
            stabIo = null;
        }
        if (old != null) old.close();
    }

    /** Close the side reader. Unblocks a read stuck on SMB. */
    public void stabClose() {
        OsvStabIo old;
        synchronized (stabGate) {
            stabClosed = true;
            old = stabIo;
            stabIo = null;
        }
        if (old != null) old.close();
    }

    /** 0 = read freely, 1 = slow, 2 = pause. See {@link SmbStreamingSession#sideIoPace}. */
    public int stabIoPace() {
        return SmbStreamingSession.sideIoPace();
    }

    public long stabFileLength() {
        synchronized (stabGate) {
            if (stabClosed) return -1;
            if (stabIo == null) {
                try {
                    stabIo = OsvStabIo.openForCurrentPlayback(this);
                } catch (Exception e) {
                    Log.w(TAG, "stab open failed: " + e.getMessage());
                    stabClosed = true;
                    return -1;
                }
            }
            return stabIo.length();
        }
    }

    public int stabRead(long offset, byte[] dst, int len) {
        OsvStabIo io;
        synchronized (stabGate) {
            if (stabClosed || stabIo == null) return -1;
            io = stabIo;
        }
        try {
            return io.read(offset, dst, len);
        } catch (Exception e) {
            Log.w(TAG, "stab read failed: " + e.getMessage());
            return -1;
        }
    }

    /** Video prefetch cache. -1 when this range is not on disk yet. */
    public int stabReadCached(long offset, byte[] dst, int len) {
        String key = videoKey != null ? videoKey : "";
        if (!key.startsWith("smb:")) return -1;
        return SmbStreamingSession.copyIfCached(offset, dst, len);
    }

    /** Parsed quats from a previous open of this same path+size. Null if none. */
    public byte[] stabPoseLoad() {
        File f = stabPoseFile();
        if (f == null || !f.isFile()) return null;
        long n = f.length();
        if (n < 52 || n > 16L * 1024 * 1024) return null;
        byte[] b = new byte[(int) n];
        try (FileInputStream in = new FileInputStream(f)) {
            int got = 0;
            while (got < b.length) {
                int r = in.read(b, got, b.length - got);
                if (r < 0) return null;
                got += r;
            }
            return b;
        } catch (Exception e) {
            Log.w(TAG, "stab pose load: " + e.getMessage());
            return null;
        }
    }

    public void stabPoseSave(byte[] data) {
        if (data == null || data.length < 52 || data.length > 16 * 1024 * 1024) return;
        File f = stabPoseFile();
        if (f == null) return;
        File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(data);
            out.getFD().sync();
        } catch (Exception e) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            Log.w(TAG, "stab pose save: " + e.getMessage());
            return;
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
        if (!tmp.renameTo(f)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    private File stabPoseFile() {
        String key = videoKey != null && !videoKey.isEmpty() ? videoKey : videoPath;
        if (key == null || key.isEmpty()) return null;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] dig = md.digest(key.getBytes(StandardCharsets.UTF_8));
            char[] hex = new char[32];
            final char[] digits = "0123456789abcdef".toCharArray();
            for (int i = 0; i < 16; i++) {
                int v = dig[i] & 0xff;
                hex[i * 2] = digits[v >>> 4];
                hex[i * 2 + 1] = digits[v & 0xf];
            }
            File dir = new File(getCacheDir(), "osv_stab");
            if (!dir.isDirectory() && !dir.mkdirs()) return null;
            return new File(dir, new String(hex) + ".osvstab");
        } catch (Exception e) {
            return null;
        }
    }

    /** Called from native once the photo VR session is up. */
    public void beginPhotoBrowse() {
        PhotoSession.openCurrent(this);
    }

    /** Joystick left/right while viewing photos. Returns this file's saved eye swap. */
    public boolean shiftPhoto(int delta) {
        PhotoSession.shift(this, delta);
        return VideoPrefs.isSwapEyes(this, videoKey);
    }

    public boolean isSwapEyes() {
        return VideoPrefs.isSwapEyes(this, videoKey);
    }

    /** Native: 0=off, 1=crossfade. App-wide setting. */
    public int getSlowMoFiAlgorithm() {
        return VideoPrefs.slowMoFiCode(this);
    }

    public void setSwapEyes(boolean swap) {
        VideoPrefs.setSwapEyes(this, videoKey, swap);
    }

    public static native void nativeSubmitStillImage(int w, int h, ByteBuffer rgba);

    /**
     * Resume position in microseconds. -1 = start from beginning (no saved mid-point).
     * Near end of file returns 0 so the next open restarts.
     */
    public long getResumePositionUs() {
        // Shorts page: start exactly at the clip's opening frame (consume once).
        long forced = pendingStartPositionUs;
        if (forced >= 0L) {
            pendingStartPositionUs = -1L;
            Log.i(TAG, "start at clip " + forced + "us key=" + videoKey);
            return forced;
        }
        VideoPrefs.State s = VideoPrefs.load(this, videoKey);
        if (s == null || s.positionUs <= 0) return -1L;
        if (s.durationUs > 0) {
            if (s.positionUs >= s.durationUs * 95L / 100L) return 0L;
            if (s.durationUs - s.positionUs < 5_000_000L) return 0L;
        }
        return s.positionUs;
    }

    private AudioManager audioManager() {
        if (mAudioManager == null) {
            mAudioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        }
        return mAudioManager;
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    /** True when the HUD volume can drive the headset's own media volume. */
    public boolean isPlaybackVolumeSystem() {
        AudioManager am = audioManager();
        if (am == null) return false;
        try {
            return am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) > 0;
        } catch (Exception e) {
            Log.w(TAG, "probe media volume: " + e.getMessage());
            return false;
        }
    }

    /**
     * The headset's media volume (the level its volume keys show), 0..1.
     * Falls back to the legacy in-app gain only where the system refuses control.
     */
    public float getPlaybackVolume() {
        AudioManager am = audioManager();
        if (am != null) {
            try {
                final int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                if (max > 0) {
                    return clamp01(am.getStreamVolume(AudioManager.STREAM_MUSIC) / (float) max);
                }
            } catch (Exception e) {
                Log.w(TAG, "read media volume: " + e.getMessage());
            }
        }
        return VideoPrefs.loadVolume(this);
    }

    /**
     * Sets the headset's media volume. Returns the applied 0..1 level quantized to the
     * headset's volume steps, or -1 when the system refused and native should fall back
     * to the in-app gain.
     */
    public float setPlaybackVolume(float volume) {
        volume = clamp01(volume);
        AudioManager am = audioManager();
        if (am != null) {
            try {
                final int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                if (max > 0) {
                    int index = Math.round(volume * max);
                    if (index < 0) index = 0;
                    if (index > max) index = max;
                    if (am.getStreamVolume(AudioManager.STREAM_MUSIC) != index) {
                        // Flags 0: change the level without the system volume panel, which
                        // would otherwise cover the HUD while dragging. Hardware keys still
                        // show the panel, and the HUD polls the same stream.
                        am.setStreamVolume(AudioManager.STREAM_MUSIC, index, 0);
                    }
                    return index / (float) max;
                }
            } catch (Exception e) {
                Log.w(TAG, "set media volume: " + e.getMessage());
            }
        }
        VideoPrefs.saveVolume(this, volume);
        return -1f;
    }

    /**
     * Color knobs: [mode, exposure, contrast, gamma, saturation, limited(0/1)].
     * null if this video has never saved color.
     */
    public float[] getColorPrefs() {
        VideoPrefs.State s = VideoPrefs.load(this, videoKey);
        if (s == null || !s.hasColor) return null;
        return new float[]{
                (float) s.colorMode,
                s.exposure,
                s.contrast,
                s.gamma,
                s.saturation,
                s.limitedExpand ? 1.f : 0.f
        };
    }

    /** Called from native before stopping the decoder. */
    public void savePlaybackState(long posUs, long durUs, long maxPosUs, int colorMode,
                                  float exposure, float contrast, float gamma,
                                  float saturation, boolean limited) {
        if (videoKey == null || videoKey.isEmpty()) return;
        VideoPrefs.State prev = VideoPrefs.load(this, videoKey);
        VideoPrefs.State s = new VideoPrefs.State();
        s.positionUs = Math.max(0L, posUs);
        s.maxPositionUs = Math.max(s.positionUs, Math.max(0L, maxPosUs));
        s.durationUs = Math.max(0L, durUs);
        s.played = true;
        s.favorite = prev != null && prev.favorite;
        s.swapEyes = prev != null && prev.swapEyes;
        s.hasColor = true;
        s.colorMode = colorMode;
        s.exposure = exposure;
        s.contrast = contrast;
        s.gamma = gamma;
        s.saturation = saturation;
        s.limitedExpand = limited;
        VideoPrefs.save(this, videoKey, s);
        Log.i(TAG, "saved prefs key=" + videoKey + " pos=" + posUs + " max=" + maxPosUs
                + " dur=" + durUs + " mode=" + colorMode);
    }

    /** Called from native on double-trigger during playback. Returns new favorite state. */
    public boolean toggleFavorite() {
        if (videoKey == null || videoKey.isEmpty()) return false;
        String host = null;
        if (videoKey.startsWith("smb:")) {
            host = SmbRepository.get().getHost();
        }
        boolean fav = VideoPrefs.toggleFavorite(this, videoKey, host);
        Log.i(TAG, "favorite=" + fav + " key=" + videoKey + " host=" + host);
        return fav;
    }

    public boolean isFavorite() {
        return VideoPrefs.isFavorite(this, videoKey);
    }

    /**
     * Native finished a "hold trigger to mark" gesture. Metadata (UID hashing, SMB read,
     * JSON) is written on a worker thread; the HUD picks the new clip up on its next poll.
     */
    public void addShort(long startUs, long endUs, long durUs) {
        final String key = videoKey;
        if (key == null || key.isEmpty()) return;
        final android.content.Context app = getApplicationContext();
        try {
            mShortIo.execute(() -> {
                try {
                    String uid = ShortsStore.uidForPrefsKey(app, key);
                    if (uid == null || uid.isEmpty()) {
                        Log.w(TAG, "short: no uid for " + key);
                        return;
                    }
                    boolean ok = ShortsStore.addShort(app, key, uid, startUs, endUs, durUs);
                    Log.i(TAG, "short " + (ok ? "saved" : "too short") + " [" + startUs + ","
                            + endUs + "] key=" + key + " uid=" + uid);
                } catch (Exception e) {
                    Log.w(TAG, "short save failed: " + e.getMessage());
                }
            });
        } catch (Exception e) {
            Log.w(TAG, "short executor: " + e.getMessage());
        }
    }

    /**
     * Clips shorter than this cannot be looped sanely (same value as native
     * {@code kShortLoopMinRangeUs}); they are skipped by the feed loop.
     */
    private static final long MIN_SHORT_LOOP_US = 300_000L;

    /** The Shorts clip being played, or null for normal (folder / external) playback. */
    private static ShortClip currentShortClip() {
        if (!isShortPlayback() || shortsQueueIndex < 0 || shortsQueueIndex >= shortsQueue.size()) {
            return null;
        }
        return shortsQueue.get(shortsQueueIndex);
    }

    /** Shorts page: media time where this clip playback should stop (-1 = no clip). */
    public long getPlaybackEndUs() {
        ShortClip c = currentShortClip();
        return c != null ? c.endUs : -1L;
    }

    /** Shorts page: media time where this clip starts (-1 = no clip / normal playback). */
    public long getPlaybackStartUs() {
        ShortClip c = currentShortClip();
        return c != null ? c.startUs : -1L;
    }

    /** HUD 循环 / 连播 toggle: true = auto-play the next item at the end. */
    public boolean getPlayAutoNext() {
        return VideoPrefs.loadPlayAutoNext(this);
    }

    /** Persist the HUD toggle state (native keeps its own copy for the next frames). */
    public void setPlayAutoNext(boolean autoNext) {
        VideoPrefs.savePlayAutoNext(this, autoNext);
        Log.i(TAG, "playAutoNext=" + autoNext);
    }

    /**
     * Feed loop: step to the next Shorts clip, wrapping after the last one.
     *
     * <p>Called from native when a clip reaches its end. Returns
     * {@code {startUs, endUs, sameSourceFile ? 1 : 0, index}}; null when no clip queue is
     * active or every remaining clip is too short to loop. The index is advanced here
     * (never before the caller can use it), and clips shorter than
     * {@link #MIN_SHORT_LOOP_US} are skipped so a stunted range can never leave the
     * HUD index pointing at a clip that is not playing.
     * <p>Same file → the caller seeks inside the running player (no VR restart).
     * Another file → {@link #pendingShortLoopNext} asks the launcher to open the index
     * this method already advanced to.
     */
    public long[] advanceShortClipForLoop() {
        if (!isShortPlayback() || shortsQueue.isEmpty()) return null;
        final ShortClip prev = currentShortClip();
        final int count = shortsQueue.size();
        for (int step = 1; step <= count; step++) {
            final int next = (shortsQueueIndex + step) % count;
            final ShortClip clip = shortsQueue.get(next);
            if (clip == null || clip.endUs - clip.startUs < MIN_SHORT_LOOP_US) continue;
            shortsQueueIndex = next;
            final boolean sameFile = prev != null && sameSourceFile(prev.entry, clip.entry);
            if (!sameFile) pendingShortLoopNext.set(true);
            Log.i(TAG, "short loop -> " + next + "/" + count
                    + (sameFile ? " sameFile" : " nextFile")
                    + " [" + clip.startUs + "," + clip.endUs + "] " + clip.entry.name);
            return new long[]{clip.startUs, clip.endUs, sameFile ? 1L : 0L, next};
        }
        return null;
    }

    private static boolean sameSourceFile(BrowserEntry a, BrowserEntry b) {
        if (a == null || b == null) return false;
        return a.smb == b.smb && a.size == b.size
                && a.path != null && a.path.equals(b.path);
    }

    /** Start/end pairs for the HUD progress bar (microseconds). Empty when none. */
    public long[] getShortsForHud() {
        return ShortsStore.shortsForPrefsKey(this, videoKey);
    }

    /** HUD long-press on a red range → confirm → delete that clip. */
    public boolean deleteShortAt(long startUs) {
        boolean ok = ShortsStore.deleteShort(this, videoKey, startUs);
        Log.i(TAG, "short delete " + (ok ? "ok" : "miss") + " start=" + startUs + " key=" + videoKey);
        return ok;
    }

    /** Localized title for the in-VR "delete short" prompt. */
    public String getHudShortDeleteTitle() {
        return AppLang.of(this).hudShortDeleteTitle();
    }

    /** Localized body for the in-VR "delete short" prompt. */
    public String getHudShortDeleteConfirmText() {
        return AppLang.of(this).hudShortDeleteConfirm();
    }

    /** True while the current playback is one clip from the Shorts page. */
    public static boolean isShortPlayback() {
        return shortsPlayback;
    }

    /**
     * Install (or clear, with {@code null} / an out-of-range index) the Shorts-page queue.
     * Callers may pass {@link #shortsQueue} itself (HUD prev/next does), so the list is
     * copied <b>before</b> the queue is cleared — clearing first would empty the source
     * list and silently drop the queue, sending the next HUD press back to the folder.
     */
    public static void setShortsQueue(List<ShortClip> clips, int index) {
        List<ShortClip> copy = (clips == null || clips.isEmpty())
                ? null : new ArrayList<>(clips);
        shortsQueue.clear();
        shortsQueueIndex = -1;
        shortsPlayback = copy != null;
        if (copy == null || index < 0 || index >= copy.size()) {
            Log.i(TAG, "shortsQueue cleared");
            return;
        }
        shortsQueue.addAll(copy);
        shortsQueueIndex = index;
        Log.i(TAG, "shortsQueue size=" + shortsQueue.size() + " index=" + index);
    }

    public boolean hasPrevVideo() {
        if (isShortPlayback()) return shortsQueueIndex > 0;
        return playQueueIndex > 0 && playQueueIndex < playQueue.size();
    }

    public boolean hasNextVideo() {
        if (isShortPlayback()) {
            return shortsQueueIndex >= 0 && shortsQueueIndex + 1 < shortsQueue.size();
        }
        return playQueueIndex >= 0 && playQueueIndex + 1 < playQueue.size();
    }

    /** 0-based index in {@link #playQueue}; -1 if unset. */
    public int getPlayQueueIndex() {
        return playQueueIndex;
    }

    public int getPlayQueueSize() {
        return playQueue.size();
    }

    /** Localized HUD overflow menu label (Delete / 删除). */
    public String getHudDeleteLabel() {
        return AppLang.of(this).delete();
    }

    /** Localized cancel label for the in-VR HUD delete prompt. */
    public String getHudCancelLabel() {
        return AppLang.of(this).cancel();
    }

    /**
     * Confirmation copy for the in-VR HUD delete prompt — the same wording the
     * browser's delete dialog uses. Empty when the current queue entry cannot be
     * deleted (no entry / folder), so native falls back to
     * {@link #deleteCurrentMedia()}'s own error toast.
     */
    public String getHudDeleteConfirmText() {
        final BrowserEntry entry = currentQueueEntry();
        if (entry == null || entry.path == null || entry.path.isEmpty() || entry.isDir()) return "";
        String name = entry.name;
        if (name == null || name.isEmpty()) {
            name = new File(entry.path).getName();
        }
        AppLang lang = AppLang.of(this);
        return (name == null || name.isEmpty())
                ? lang.confirmDeleteCurrent()
                : lang.confirmDeleteFile(name);
    }

    /**
     * File name of the media currently on screen, for the HUD title above the progress
     * bar. Prefers the playlist entry (its name is always the bare file name, also for
     * SMB and content URIs) and falls back to the basename of {@link #videoPath} when
     * playback was opened directly from a system file browser.
     */
    public String getHudMediaTitle() {
        final BrowserEntry entry = currentQueueEntry();
        String name = entry != null ? entry.name : null;
        if (name == null || name.isEmpty()) {
            final String path = videoPath != null ? videoPath : "";
            final int cut = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
            name = cut >= 0 ? path.substring(cut + 1) : path;
        }
        return name != null ? name : "";
    }

    /**
     * Rasterize white text for the VR HUD (e.g. Delete / 删除).
     * @param textPx approximate pixel height of the glyphs
     * @param whOut length-2; filled with width, height
     */
    public ByteBuffer makeHudLabelRgba(String text, int textPx, int[] whOut) {
        if (text == null || text.isEmpty() || whOut == null || whOut.length < 2) return null;
        int px = Math.max(24, Math.min(textPx, 128));
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(0xFFFFFFFF);
        paint.setTextSize(px);
        paint.setTypeface(Typeface.DEFAULT_BOLD);
        paint.setTextAlign(Paint.Align.LEFT);
        Paint.FontMetrics fm = paint.getFontMetrics();
        int padX = Math.max(4, px / 5);
        int padY = Math.max(4, px / 6);
        int tw = (int) Math.ceil(paint.measureText(text));
        int th = (int) Math.ceil(fm.descent - fm.ascent);
        int w = Math.max(1, tw + padX * 2);
        int h = Math.max(1, th + padY * 2);
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        try {
            Canvas canvas = new Canvas(bmp);
            canvas.drawText(text, padX, padY - fm.ascent, paint);
            ByteBuffer buf = ByteBuffer.allocateDirect(w * h * 4);
            bmp.copyPixelsToBuffer(buf);
            buf.rewind();
            whOut[0] = w;
            whOut[1] = h;
            return buf;
        } finally {
            bmp.recycle();
        }
    }

    /**
     * Rasterize a HUD string (time, buffer speed, "0.2x") with the system font.
     *
     * <p>The native HUD draws the returned bitmap as a texture at exactly the pixel
     * height it covers in the eye buffer, so the glyphs stay sharp when the swapchain
     * resolution changes instead of being a fixed pixel grid stretched to fit.
     *
     * @param textPx font size in pixels
     * @param whOut length-2; filled with width, height
     */
    public ByteBuffer makeHudTextRgba(String text, int textPx, int[] whOut) {
        if (text == null || text.isEmpty() || whOut == null || whOut.length < 2) return null;
        int px = Math.max(12, Math.min(textPx, 192));
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(0xFFFFFFFF);
        paint.setTextSize(px);
        paint.setTypeface(Typeface.DEFAULT_BOLD);
        paint.setTextAlign(Paint.Align.LEFT);
        // Tabular figures: the clock must not jitter when a digit changes.
        paint.setFontFeatureSettings("tnum");
        Paint.FontMetrics fm = paint.getFontMetrics();
        int pad = Math.max(1, px / 16);
        int w = Math.max(1, (int) Math.ceil(paint.measureText(text)) + pad * 2);
        int h = Math.max(1, (int) Math.ceil(fm.descent - fm.ascent) + pad * 2);
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        try {
            Canvas canvas = new Canvas(bmp);
            canvas.drawText(text, pad, pad - fm.ascent, paint);
            ByteBuffer buf = ByteBuffer.allocateDirect(w * h * 4);
            bmp.copyPixelsToBuffer(buf);
            buf.rewind();
            whOut[0] = w;
            whOut[1] = h;
            return buf;
        } finally {
            bmp.recycle();
        }
    }

    /**
     * Rasterize the one-line HUD title (current file name) for the transport strip.
     *
     * <p>Android's ellipsizer shortens the name to {@code maxWidthPx} (CJK and word
     * boundaries included), so a long camera / SMB name cannot run off the HUD plate.
     * The returned bitmap is tight around the glyphs, letting native center it. Regular
     * weight (not the bold used by the time codes) keeps the title from dominating the
     * transport strip.
     *
     * @param textPx font size in pixels
     * @param maxWidthPx widest allowed line box in pixels
     * @param whOut length-2; filled with width, height
     */
    public ByteBuffer makeHudTitleRgba(String text, int textPx, int maxWidthPx, int[] whOut) {
        if (text == null || text.isEmpty() || whOut == null || whOut.length < 2) return null;
        final int px = Math.max(12, Math.min(textPx, 192));
        final int maxW = Math.max(48, maxWidthPx);
        TextPaint paint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(0xFFFFFFFF);
        paint.setTextSize(px);
        // Regular weight: the title is secondary information above the transport strip.
        paint.setTypeface(Typeface.DEFAULT);
        paint.setTextAlign(Paint.Align.LEFT);
        Paint.FontMetrics fm = paint.getFontMetrics();
        int pad = Math.max(1, px / 16);
        CharSequence fitted = TextUtils.ellipsize(text, paint, Math.max(1, maxW - pad * 2),
                TextUtils.TruncateAt.END);
        int tw = (int) Math.ceil(paint.measureText(fitted, 0, fitted.length()));
        int w = Math.max(1, tw + pad * 2);
        int h = Math.max(1, (int) Math.ceil(fm.descent - fm.ascent) + pad * 2);
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        try {
            Canvas canvas = new Canvas(bmp);
            canvas.drawText(fitted, 0, fitted.length(), pad, pad - fm.ascent, paint);
            ByteBuffer buf = ByteBuffer.allocateDirect(w * h * 4);
            bmp.copyPixelsToBuffer(buf);
            buf.rewind();
            whOut[0] = w;
            whOut[1] = h;
            return buf;
        } finally {
            bmp.recycle();
        }
    }

    /**
     * Rasterize a wrapped, centered text block for the in-VR delete prompt.
     *
     * <p>Wrapping happens here (Android line breaking handles CJK and words)
     * because native only has a single-line label rasterizer; the returned
     * bitmap is exactly {@code maxWidthPx} wide, so native can map 1 texel to
     * 1 eye-buffer pixel like the other HUD font textures. Overlong file names
     * are ellipsized at {@code maxLines}.
     *
     * @param textPx font size in pixels
     * @param maxWidthPx line box width in pixels
     * @param maxLines hard line cap; the last line is ellipsized
     * @param whOut length-2; filled with width, height
     */
    public ByteBuffer makeHudDialogTextRgba(String text, int textPx, int maxWidthPx, int maxLines, int[] whOut) {
        if (text == null || text.isEmpty() || whOut == null || whOut.length < 2) return null;
        final int px = Math.max(12, Math.min(textPx, 192));
        final int maxW = Math.max(48, Math.min(maxWidthPx, 2048));
        final int lines = Math.max(1, Math.min(maxLines, 8));
        TextPaint paint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(0xFFFFFFFF);
        paint.setTextSize(px);
        paint.setTypeface(Typeface.DEFAULT_BOLD);
        StaticLayout layout = StaticLayout.Builder
                .obtain(text, 0, text.length(), paint, maxW)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setIncludePad(false)
                .setMaxLines(lines)
                .setEllipsize(TextUtils.TruncateAt.END)
                .build();
        int w = Math.max(1, maxW);
        int h = Math.max(1, layout.getHeight());
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        try {
            Canvas canvas = new Canvas(bmp);
            layout.draw(canvas);
            ByteBuffer buf = ByteBuffer.allocateDirect(w * h * 4);
            bmp.copyPixelsToBuffer(buf);
            buf.rewind();
            whOut[0] = w;
            whOut[1] = h;
            return buf;
        } finally {
            bmp.recycle();
        }
    }

    private void showHudToast(String msg) {
        if (msg == null || msg.isEmpty()) return;
        // Short feedback only. Long / important copy uses {@link #showHudNotice}.
        runOnUiThread(() -> Toast.makeText(this, msg, Toast.LENGTH_SHORT).show());
    }

    /**
     * Centered system dialog — readable on Quest (Toast sits low and truncates).
     * targetSdk 30+ also blocks custom Toast views / gravity.
     */
    private void showHudNotice(String title, String message) {
        if (message == null || message.isEmpty()) return;
        runOnUiThread(() -> {
            AppLang lang = AppLang.of(this);
            new AlertDialog.Builder(this)
                    .setTitle(title != null && !title.isEmpty() ? title : lang.smbNoWritePermissionTitle())
                    .setMessage(message)
                    .setPositiveButton(lang.ok(), null)
                    .setCancelable(true)
                    .show();
        });
    }

    private BrowserEntry currentQueueEntry() {
        if (playQueueIndex < 0 || playQueueIndex >= playQueue.size()) return null;
        return playQueue.get(playQueueIndex);
    }

    /**
     * HUD overflow → 删除. Stops SMB hold first when needed.
     * @return {@link #DELETE_OK_STAY}, {@link #DELETE_OK_EXIT}, {@link #DELETE_SMB_DENIED},
     *         {@link #DELETE_FAILED}, or {@link #DELETE_NONE}
     */
    public int deleteCurrentMedia() {
        final BrowserEntry entry = currentQueueEntry();
        if (entry == null || entry.path == null || entry.path.isEmpty()) {
            showHudToast("无法删除：没有可删除的文件");
            return DELETE_NONE;
        }
        if (entry.isDir()) {
            showHudToast("无法删除文件夹");
            return DELETE_NONE;
        }

        // Video: the decoder still owns an open fd (local) or SMB proxy. Unlinking
        // here runs on the GL thread and can block on that handle — sometimes for
        // so long that the native loop never exits and the next video cannot start.
        // Queue it for Launcher; it waits for this loop to stop, then deletes.
        if (!photoMode) {
            final int removedAt = playQueueIndex;
            BrowserEntry nextEntry = null;
            if (removedAt + 1 < playQueue.size()) {
                nextEntry = playQueue.get(removedAt + 1);
            } else if (removedAt > 0) {
                nextEntry = playQueue.get(removedAt - 1);
            }
            playQueue.remove(removedAt);
            pendingDeleteEntry = entry;
            pendingBrowseReload.set(true);
            if (nextEntry == null || playQueue.isEmpty()) {
                playQueueIndex = -1;
                pendingPlayCurrent.set(false);
            } else {
                int nextIdx = playQueue.indexOf(nextEntry);
                if (nextIdx < 0) nextIdx = Math.min(removedAt, playQueue.size() - 1);
                playQueueIndex = nextIdx;
                pendingPlayCurrent.set(true);
            }
            Log.i(TAG, "queued delete " + entry.name + " queue now " + playQueue.size()
                    + " next=" + (nextEntry != null ? nextEntry.name : "none"));
            showHudToast(AppLang.of(this).deleting());
            return DELETE_OK_EXIT;
        }

        // Release SMB play session before unlink (file may still be open for read).
        if (entry.smb) {
            final SmbStreamingSession owned = mOwnedSmbSession;
            mOwnedSmbSession = null;
            if (owned != null) {
                try {
                    SmbStreamingSession.releaseOwned(owned);
                } catch (Exception e) {
                    Log.w(TAG, "release before delete: " + e.getMessage());
                }
            }
        }

        try {
            if (entry.smb) {
                SmbRepository.get().delete(entry.path, false);
            } else {
                File f = new File(entry.path);
                if (f.exists() && !f.delete()) {
                    throw new IOException("无法删除 " + entry.name);
                }
            }
        } catch (Exception ex) {
            Log.w(TAG, "delete failed " + entry.path, ex);
            AppLang lang = AppLang.of(this);
            if (entry.smb && SmbRepository.isAccessDenied(ex)) {
                showHudNotice(lang.smbNoWritePermissionTitle(), lang.smbNoWritePermission());
                return DELETE_SMB_DENIED;
            }
            String detail = ex.getMessage();
            showHudToast(detail != null && !detail.isEmpty()
                    ? (lang.isZh() ? ("删除失败：" + detail) : ("Delete failed: " + detail))
                    : (lang.isZh() ? "删除失败" : "Delete failed"));
            return DELETE_FAILED;
        }

        final int removedAt = playQueueIndex;
        // Prefer the real next item (old index+1); only fall back to previous when deleting the last.
        BrowserEntry nextEntry = null;
        if (removedAt + 1 < playQueue.size()) {
            nextEntry = playQueue.get(removedAt + 1);
        } else if (removedAt > 0) {
            nextEntry = playQueue.get(removedAt - 1);
        }
        playQueue.remove(removedAt);
        pendingDeletedPath = entry.path;
        Log.i(TAG, "deleted " + entry.name + " queue now " + playQueue.size()
                + " next=" + (nextEntry != null ? nextEntry.name : "none"));

        pendingBrowseReload.set(true);

        if (photoMode) {
            if (nextEntry == null || playQueue.isEmpty()) {
                playQueueIndex = -1;
                videoKey = "";
                pendingPlayCurrent.set(false);
                showHudToast("已删除");
                return DELETE_OK_EXIT;
            }
            int nextIdx = playQueue.indexOf(nextEntry);
            if (nextIdx < 0) nextIdx = Math.min(removedAt, playQueue.size() - 1);
            playQueueIndex = nextIdx;
            videoKey = nextEntry.prefsKey();
            videoPath = nextEntry.name != null ? nextEntry.name : nextEntry.path;
            PhotoSession.openCurrent(this);
            showHudToast("已删除");
            return DELETE_OK_STAY;
        }
        return DELETE_NONE;
    }

    /**
     * HUD prev/next: queue adjacent play then exit VR so Launcher opens the next file.
     * From the Shorts page this walks the clip queue, not the source file's folder.
     * @param delta -1 previous, +1 next
     * @return false if no adjacent item
     */
    public boolean requestPlayAdjacent(int delta) {
        if (delta != -1 && delta != 1) return false;
        if (isShortPlayback()) {
            if (shortsQueueIndex < 0) return false;
            int target = shortsQueueIndex + delta;
            if (target < 0 || target >= shortsQueue.size()) return false;
            pendingPlayDelta.set(delta);
            Log.i(TAG, "requestPlayAdjacent delta=" + delta + " -> short " + target
                    + " / " + shortsQueue.size());
            return true;
        }
        int next = playQueueIndex + delta;
        if (next < 0 || next >= playQueue.size()) return false;
        pendingPlayDelta.set(delta);
        Log.i(TAG, "requestPlayAdjacent delta=" + delta + " -> index " + next
                + " / " + playQueue.size());
        return true;
    }

    public static void setPlayQueue(List<BrowserEntry> osvEntries, BrowserEntry current) {
        playQueue.clear();
        playQueueIndex = -1;
        if (osvEntries == null || osvEntries.isEmpty() || current == null) return;
        playQueue.addAll(osvEntries);
        playQueueIndex = indexInPlayQueue(current);
        Log.i(TAG, "playQueue size=" + playQueue.size() + " index=" + playQueueIndex);
    }

    /** Position of {@code entry} in {@link #playQueue}; -1 when absent. */
    private static int indexInPlayQueue(BrowserEntry entry) {
        if (entry == null) return -1;
        for (int i = 0; i < playQueue.size(); i++) {
            BrowserEntry e = playQueue.get(i);
            if (e == null || e.path == null || !e.path.equals(entry.path)
                    || e.size != entry.size || e.smb != entry.smb) {
                continue;
            }
            return i;
        }
        return -1;
    }

    /**
     * Continue the in-memory queue instead of rebuilding it from the browse list.
     *
     * <p>HUD prev/next, delete → autoplay and the Shorts feed hand off by closing VR and
     * letting Launcher open the adjacent file. On Quest (SDK 34) the browse activity was
     * finished when VR began, so Launcher comes back as a brand-new instance whose
     * async folder scan ({@code mLastOsvPlaylist}) is still empty when it consumes the
     * handoff. Rebuilding from that empty list used to clear {@link #playQueue} and leave
     * {@link #playQueueIndex} at -1 — the next video still played (it opens by path) but
     * the HUD prev/next buttons stayed disabled for the whole session. Keeping the queue
     * and only moving the marker keeps both buttons (and their neighbours) correct.
     *
     * @return false when the entry is not part of the current queue; the caller should
     *         rebuild it the normal way (no adjacent item exists, so buttons stay off)
     */
    public static boolean keepPlayQueueFor(BrowserEntry entry) {
        if (playQueue.isEmpty()) return false;
        final int idx = indexInPlayQueue(entry);
        if (idx < 0) return false;
        playQueueIndex = idx;
        Log.i(TAG, "playQueue kept size=" + playQueue.size() + " index=" + playQueueIndex);
        return true;
    }

    public static native void nativeSnapPlaybackClock();
    private native void nativeBindBufferClock();

    /** Average bitrate for the SMB time cushion. Safe to call with 0. */
    public void setMediaDurationUs(long us) {
        if (us > 0) SmbStreamingSession.setMediaDurationUs(us);
        nativeBindBufferClock();
    }

    /** Decoder thread: report media position and learn whether to freeze the picture. */
    public boolean pollBufferHold(long positionUs) {
        return SmbStreamingSession.pollPlayback(positionUs);
    }

    public boolean isBuffering() {
        return SmbStreamingSession.isBuffering();
    }

    public float getBufferSpeedMBps() {
        return SmbStreamingSession.getSpeedMBps();
    }
}
