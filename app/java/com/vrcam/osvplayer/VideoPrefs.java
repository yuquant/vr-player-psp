package com.vrcam.osvplayer;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Per-video playback resume + color knobs.
 * Key matches ThumbnailCache / SmbPlayCache: (smb|local):path|size
 */
public final class VideoPrefs {
    private static final String PREFS = "osv_video";

    public static final class State {
        public long positionUs;
        /**
         * Furthest position reached (or the duration once a full pass looped). The
         * browse grid draws this instead of {@link #positionUs} so a looping replay
         * resetting the playhead to 0 cannot make a watched video look unwatched.
         */
        public long maxPositionUs;
        public long durationUs;
        public boolean played;
        public boolean favorite;
        public boolean hasColor;
        public int colorMode;
        public float exposure = 1.f;
        public float contrast = 1.15f;
        public float gamma = 1.f;
        public float saturation = 1.08f;
        public boolean limitedExpand;
        /** Left/right eyes swapped for this file. */
        public boolean swapEyes;
        /**
         * SMB host used when this file was favorited / last played (IP or hostname).
         * Favorite keys only store {@code share/path}, so host must live here for reconnect.
         */
        public String smbHost;
    }

    /** Parsed favorite prefs key for the Favorites browser. */
    public static final class FavItem {
        public final boolean smb;
        public final String path;
        public final long size;
        public final String key;
        /** May be empty for older favorites; caller should fall back to last SMB host. */
        public final String smbHost;

        public FavItem(boolean smb, String path, long size, String key) {
            this(smb, path, size, key, "");
        }

        public FavItem(boolean smb, String path, long size, String key, String smbHost) {
            this.smb = smb;
            this.path = path;
            this.size = size;
            this.key = key;
            this.smbHost = smbHost != null ? smbHost : "";
        }

        public boolean isPhoto() {
            return BrowserEntry.isStillImageName(path);
        }

        public boolean isVideo() {
            String s = path == null ? "" : path.toLowerCase(Locale.US);
            return s.endsWith(".osv") || s.endsWith(".mp4");
        }
    }

    private VideoPrefs() {}

    public static String keyFor(BrowserEntry entry) {
        if (entry == null) return "";
        return (entry.smb ? "smb:" : "local:") + entry.path + "|" + entry.size;
    }

    public static String keyForPath(String path, long size, boolean smb) {
        if (path == null || path.isEmpty()) return "";
        return (smb ? "smb:" : "local:") + path + "|" + size;
    }

    private static SharedPreferences sp(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static State load(Context ctx, String key) {
        if (ctx == null || key == null || key.isEmpty()) return null;
        String raw = sp(ctx).getString(key, null);
        if (raw == null || raw.isEmpty()) return null;
        try {
            JSONObject o = new JSONObject(raw);
            State s = new State();
            s.positionUs = o.optLong("pos", 0);
            s.durationUs = o.optLong("dur", 0);
            if (o.has("maxpos")) {
                s.maxPositionUs = o.optLong("maxpos", s.positionUs);
            } else {
                s.maxPositionUs = s.positionUs;
                // Legacy entry: no high-water yet. Videos that stopped inside the
                // player's 2s "near end" loop window were watched to the end but
                // used to save ~duration (bar was hidden by the old <98% rule), so
                // treat them as fully watched instead of leaving a 99% bar.
                final long tail = 2_000_000L;
                if (s.positionUs > 0 && s.durationUs > 0
                        && s.durationUs - s.positionUs <= tail
                        && s.positionUs * 10L >= s.durationUs * 9L) {
                    s.maxPositionUs = s.durationUs;
                }
            }
            s.played = o.optBoolean("played", s.positionUs > 0);
            s.favorite = o.optBoolean("fav", false);
            s.swapEyes = o.optBoolean("swap", false);
            String host = o.optString("smbHost", "");
            s.smbHost = host != null && !host.isEmpty() ? host : null;
            s.hasColor = o.has("mode");
            if (s.hasColor) {
                s.colorMode = o.optInt("mode", 1);
                s.exposure = (float) o.optDouble("exp", 1.0);
                s.contrast = (float) o.optDouble("con", 1.15);
                s.gamma = (float) o.optDouble("gam", 1.0);
                s.saturation = (float) o.optDouble("sat", 1.08);
                s.limitedExpand = o.optBoolean("lim", false);
            }
            return s;
        } catch (Exception e) {
            return null;
        }
    }

    public static boolean isPlayed(Context ctx, String key) {
        State s = load(ctx, key);
        return s != null && s.played;
    }

    public static boolean isFavorite(Context ctx, String key) {
        State s = load(ctx, key);
        return s != null && s.favorite;
    }

    /** Toggle favorite; creates a prefs entry if needed. Returns new favorite state. */
    public static boolean toggleFavorite(Context ctx, String key) {
        return toggleFavorite(ctx, key, null);
    }

    /**
     * @param smbHost when becoming a favorite for an SMB file, pass the current host
     *                so Favorites can reconnect without visiting the SMB tab first.
     */
    public static boolean toggleFavorite(Context ctx, String key, String smbHost) {
        if (ctx == null || key == null || key.isEmpty()) return false;
        State s = load(ctx, key);
        if (s == null) s = new State();
        s.favorite = !s.favorite;
        if (s.favorite && smbHost != null && !smbHost.trim().isEmpty()) {
            s.smbHost = smbHost.trim();
        }
        save(ctx, key, s);
        return s.favorite;
    }

    /** Remember which SMB host owns this media key (favorites / reconnect). */
    public static void setSmbHost(Context ctx, String key, String smbHost) {
        if (ctx == null || key == null || key.isEmpty()) return;
        if (smbHost == null || smbHost.trim().isEmpty()) return;
        State s = load(ctx, key);
        if (s == null) s = new State();
        if (smbHost.trim().equals(s.smbHost)) return;
        s.smbHost = smbHost.trim();
        save(ctx, key, s);
    }

    public static boolean isSwapEyes(Context ctx, String key) {
        State s = load(ctx, key);
        return s != null && s.swapEyes;
    }

    /** Persist left/right eye swap for this file. Returns the stored state. */
    public static boolean setSwapEyes(Context ctx, String key, boolean swap) {
        if (ctx == null || key == null || key.isEmpty()) return false;
        State s = load(ctx, key);
        if (s == null) s = new State();
        s.swapEyes = swap;
        save(ctx, key, s);
        return s.swapEyes;
    }

    public static void setFavorite(Context ctx, String key, boolean favorite) {
        if (ctx == null || key == null || key.isEmpty()) return;
        State s = load(ctx, key);
        if (s == null) s = new State();
        if (s.favorite == favorite) return;
        s.favorite = favorite;
        save(ctx, key, s);
    }

    /** All entries currently marked favorite (videos + photos). */
    public static List<FavItem> listFavorites(Context ctx) {
        List<FavItem> out = new ArrayList<>();
        if (ctx == null) return out;
        Map<String, ?> all = sp(ctx).getAll();
        if (all == null || all.isEmpty()) return out;
        for (Map.Entry<String, ?> e : all.entrySet()) {
            String key = e.getKey();
            Object val = e.getValue();
            if (key == null || !(val instanceof String)) continue;
            if (!key.startsWith("local:") && !key.startsWith("smb:")) continue;
            try {
                JSONObject o = new JSONObject((String) val);
                if (!o.optBoolean("fav", false)) continue;
                FavItem base = parseFavKey(key);
                if (base == null) continue;
                String host = o.optString("smbHost", "");
                out.add(new FavItem(base.smb, base.path, base.size, base.key, host));
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    private static FavItem parseFavKey(String key) {
        if (key == null) return null;
        boolean smb;
        String rest;
        if (key.startsWith("smb:")) {
            smb = true;
            rest = key.substring(4);
        } else if (key.startsWith("local:")) {
            smb = false;
            rest = key.substring(6);
        } else {
            return null;
        }
        int pipe = rest.lastIndexOf('|');
        if (pipe <= 0 || pipe >= rest.length() - 1) return null;
        String path = rest.substring(0, pipe);
        if (path.isEmpty()) return null;
        long size;
        try {
            size = Long.parseLong(rest.substring(pipe + 1));
        } catch (NumberFormatException e) {
            return null;
        }
        return new FavItem(smb, path, size, key);
    }

    /** 0..1 progress fraction, or -1 if unknown. */
    public static float progressFraction(Context ctx, String key) {
        State s = load(ctx, key);
        if (s == null) return -1.f;
        long dur = s.durationUs;
        // Older entries can miss "dur"; the duration cache usually has it.
        if (dur <= 0L) dur = DurationCache.get(ctx, key);
        if (dur <= 0L) return -1.f;
        long shown = Math.max(s.positionUs, s.maxPositionUs);
        if (shown <= 0L) return 0.f;
        if (shown > dur) shown = dur;
        float t = (float) ((double) shown / (double) dur);
        if (t < 0.f) return 0.f;
        if (t > 1.f) return 1.f;
        return t;
    }

    /** App-wide playback volume, 0..1. Shared across videos. */
    public static float loadVolume(Context ctx) {
        if (ctx == null) return 1.f;
        return sp(ctx).getFloat("volume", 1.f);
    }

    public static void saveVolume(Context ctx, float volume) {
        if (ctx == null) return;
        if (volume < 0.f) volume = 0.f;
        if (volume > 1.f) volume = 1.f;
        sp(ctx).edit().putFloat("volume", volume).apply();
    }

    /** Slow-mo frame interpolation: off / crossfade (default). */
    public static final String FI_OFF = "off";
    public static final String FI_CROSSFADE = "crossfade";
    private static final String KEY_SLOW_MO_FI = "slow_mo_fi";

    public static String loadSlowMoFi(Context ctx) {
        if (ctx == null) return FI_CROSSFADE;
        String v = sp(ctx).getString(KEY_SLOW_MO_FI, FI_CROSSFADE);
        if (FI_OFF.equals(v)) return FI_OFF;
        return FI_CROSSFADE; // also remaps legacy "warp"
    }

    public static void saveSlowMoFi(Context ctx, String mode) {
        if (ctx == null) return;
        String v = FI_OFF.equals(mode) ? FI_OFF : FI_CROSSFADE;
        sp(ctx).edit().putString(KEY_SLOW_MO_FI, v).apply();
    }

    /** Native: 0=off, 1=crossfade. */
    public static int slowMoFiCode(Context ctx) {
        return FI_OFF.equals(loadSlowMoFi(ctx)) ? 0 : 1;
    }

    /**
     * Playback end behavior, toggled by the HUD (循环 / 连播):
     * false = loop the current video / Shorts clip, true = auto-play the next one.
     * Global (not per file), so the HUD button keeps its state across launches.
     */
    private static final String KEY_PLAY_AUTO_NEXT = "play_auto_next";

    public static boolean loadPlayAutoNext(Context ctx) {
        if (ctx == null) return false;
        return sp(ctx).getBoolean(KEY_PLAY_AUTO_NEXT, false);
    }

    public static void savePlayAutoNext(Context ctx, boolean autoNext) {
        if (ctx == null) return;
        sp(ctx).edit().putBoolean(KEY_PLAY_AUTO_NEXT, autoNext).apply();
    }

    public static void save(Context ctx, String key, State state) {
        if (ctx == null || key == null || key.isEmpty() || state == null) return;
        try {
            // Merge so callers can update one field without wiping others.
            State prev = load(ctx, key);
            JSONObject o = new JSONObject();
            o.put("pos", Math.max(0L, state.positionUs));
            // High-water mark never shrinks: after a full pass loops back to the
            // start, the grid still shows how far this video has been watched.
            long maxPos = Math.max(0L, Math.max(state.positionUs, state.maxPositionUs));
            if (prev != null) {
                maxPos = Math.max(maxPos, Math.max(prev.positionUs, prev.maxPositionUs));
            }
            o.put("maxpos", maxPos);
            o.put("dur", Math.max(0L, state.durationUs));
            o.put("played", state.played);
            o.put("fav", state.favorite);
            o.put("swap", state.swapEyes);
            String smbHost = state.smbHost;
            if ((smbHost == null || smbHost.isEmpty()) && prev != null) {
                smbHost = prev.smbHost;
            }
            if (smbHost != null && !smbHost.isEmpty()) {
                o.put("smbHost", smbHost);
            }
            if (state.hasColor) {
                o.put("mode", state.colorMode);
                o.put("exp", state.exposure);
                o.put("con", state.contrast);
                o.put("gam", state.gamma);
                o.put("sat", state.saturation);
                o.put("lim", state.limitedExpand);
            } else if (prev != null && prev.hasColor) {
                o.put("mode", prev.colorMode);
                o.put("exp", prev.exposure);
                o.put("con", prev.contrast);
                o.put("gam", prev.gamma);
                o.put("sat", prev.saturation);
                o.put("lim", prev.limitedExpand);
            }
            sp(ctx).edit().putString(key, o.toString()).apply();
            if (state.durationUs > 0L) {
                DurationCache.put(ctx, key, state.durationUs);
            }
        } catch (Exception ignored) {
        }
    }
}
