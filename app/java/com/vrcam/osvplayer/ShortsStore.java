package com.vrcam.osvplayer;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Curated video clips ("shorts").
 *
 * <p>Each clip only stores the source video's start/end time. The video is identified
 * by a content UID: the MD5 of the first 128 KiB of the file. That keeps clips valid
 * when a file is moved or renamed; the path stored alongside is only a cache of where
 * the UID was last seen. {@code Settings → Rebuild index} re-hashes videos found in the
 * logged-in SMB shares and repairs those paths.
 *
 * <p>Data layout (SharedPreferences {@code osv_shorts}):
 * <ul>
 *   <li>{@code g:<uid>} → one JSON group: name/path/smb/size/host/updatedAt + shorts[]</li>
 *   <li>{@code p:<prefsKey>} → uid, so the playback HUD does not hash 128 KiB per frame</li>
 * </ul>
 */
public final class ShortsStore {
    private static final String TAG = "OsvShorts";
    private static final String PREFS = "osv_shorts";
    private static final String GROUP_PREFIX = "g:";
    private static final String PATH_PREFIX = "p:";

    /** Video UID = MD5 of this many leading bytes (or the whole file when shorter). */
    public static final int UID_BYTES = 128 * 1024;
    /** Shorter presses are HUD taps, not clips. */
    public static final long MIN_SHORT_US = 600_000L;
    /** Overlapping / almost-adjacent clips are merged into one red block. */
    private static final long MERGE_GAP_US = 200_000L;

    private static final Object LOCK = new Object();

    private ShortsStore() {}

    public static final class Short {
        public final long startUs;
        public final long endUs;

        public Short(long startUs, long endUs) {
            this.startUs = startUs;
            this.endUs = endUs;
        }

        public long durationUs() {
            return Math.max(0L, endUs - startUs);
        }
    }

    /** All clips of one source video (identified by {@link #uid}). */
    public static final class Group {
        public final String uid;
        public String name = "";
        public String path = "";
        public boolean smb;
        public long size;
        public String host = "";
        /** Last time a clip was added; browse sorts newest group first. */
        public long updatedAt;
        public final List<Short> shorts = new ArrayList<>();

        Group(String uid) {
            this.uid = uid;
        }
    }

    private static SharedPreferences sp(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // ---------------------------------------------------------------- uid

    /** Parse {@code (smb|local):path|size}. */
    private static final class KeyParts {
        final boolean smb;
        final String path;
        final long size;

        KeyParts(boolean smb, String path, long size) {
            this.smb = smb;
            this.path = path;
            this.size = size;
        }
    }

    private static KeyParts parseKey(String key) {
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
        if (pipe <= 0) return null;
        String path = rest.substring(0, pipe);
        if (path.isEmpty() || path.startsWith("uri:")) return null;
        long size = 0L;
        try {
            size = Long.parseLong(rest.substring(pipe + 1));
        } catch (NumberFormatException ignored) {
        }
        return new KeyParts(smb, path, size);
    }

    public static String prefsKey(boolean smb, String path, long size) {
        return (smb ? "smb:" : "local:") + path + "|" + size;
    }

    /** Marks a path key as "already checked, no clip group" to keep HUD polling cheap. */
    private static final String NO_UID = "none";

    /** UID cached for a playback prefs key, or null (does not hash / touch the network). */
    public static String cachedUid(Context ctx, String prefsKey) {
        if (ctx == null || prefsKey == null || prefsKey.isEmpty()) return null;
        String uid = sp(ctx).getString(PATH_PREFIX + prefsKey, null);
        if (uid == null || uid.isEmpty() || NO_UID.equals(uid)) return null;
        return uid;
    }

    /**
     * UID for a video prefs key. Reads the first 128 KiB once and caches path→uid.
     * Returns null when the file cannot be read (missing / SMB not connected).
     */
    public static String uidForPrefsKey(Context ctx, String prefsKey) {
        if (ctx == null || prefsKey == null || prefsKey.isEmpty()) return null;
        String cached = cachedUid(ctx, prefsKey);
        if (cached != null) return cached;
        KeyParts p = parseKey(prefsKey);
        if (p == null) return null;
        byte[] head = readHead(p);
        if (head == null || head.length == 0) return null;
        String uid = md5(head);
        sp(ctx).edit().putString(PATH_PREFIX + prefsKey, uid).apply();
        return uid;
    }

    /** UID for an SMB file while scanning (cached by {@code smb:path|size}). */
    public static String uidForSmbPath(Context ctx, String path, long size) {
        return uidForPrefsKey(ctx, prefsKey(true, path, size));
    }

    /** UID for a local file. */
    public static String uidForLocalPath(Context ctx, String path, long size) {
        return uidForPrefsKey(ctx, prefsKey(false, path, size));
    }

    private static byte[] readHead(KeyParts p) {
        if (p.smb) {
            if (!SmbRepository.get().isConnected()) return null;
            LocalRangeProxy.ContentSource src = null;
            try {
                src = SmbRepository.get().openContentSource(p.path);
                long len = src.length();
                long size = len > 0 ? len : (p.size > 0 ? p.size : UID_BYTES);
                int want = (int) Math.min((long) UID_BYTES, size);
                if (want <= 0) want = UID_BYTES;
                byte[] buf = new byte[want];
                int got = 0;
                while (got < want) {
                    int n = src.readAt(got, buf, got, want - got);
                    if (n <= 0) break;
                    got += n;
                }
                if (got <= 0) return null;
                if (got == want) return buf;
                byte[] out = new byte[got];
                System.arraycopy(buf, 0, out, 0, got);
                return out;
            } catch (Exception e) {
                Log.w(TAG, "uid smb read failed " + p.path + ": " + e.getMessage());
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
        File f = new File(p.path);
        if (!f.isFile()) return null;
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[(int) Math.min((long) UID_BYTES, Math.max(1L, f.length()))];
            int got = 0;
            while (got < buf.length) {
                int n = in.read(buf, got, buf.length - got);
                if (n < 0) break;
                got += n;
            }
            if (got <= 0) return null;
            if (got == buf.length) return buf;
            byte[] out = new byte[got];
            System.arraycopy(buf, 0, out, 0, got);
            return out;
        } catch (Exception e) {
            Log.w(TAG, "uid local read failed " + p.path + ": " + e.getMessage());
            return null;
        }
    }

    // -------------------------------------------------------------- groups

    /**
     * Store a new clip for {@code prefsKey}. Overlapping / near-adjacent ranges are
     * merged so the HUD red bar and the Shorts page do not show duplicates.
     *
     * @return true when the clip was long enough and got saved
     */
    public static boolean addShort(Context ctx, String prefsKey, String uid,
                                   long startUs, long endUs, long durUs) {
        if (ctx == null || uid == null || uid.isEmpty()) return false;
        long start = Math.max(0L, Math.min(startUs, endUs));
        long end = Math.max(startUs, endUs);
        if (durUs > 0L && end > durUs) end = durUs;
        if (start > end) {
            long t = start;
            start = end;
            end = t;
        }
        if (end - start < MIN_SHORT_US) return false;

        synchronized (LOCK) {
            Group g = loadGroup(ctx, uid);
            if (g == null) g = new Group(uid);
            KeyParts p = parseKey(prefsKey);
            if (p != null) {
                g.path = p.path;
                g.smb = p.smb;
                g.size = p.size;
                g.name = nameOf(p.path);
                if (p.smb) {
                    String host = SmbRepository.get().getHost();
                    if (host != null && !host.isEmpty()) g.host = host;
                }
            }
            long ns = start;
            long ne = end;
            List<Short> kept = new ArrayList<>();
            for (Short s : g.shorts) {
                if (s.endUs < ns - MERGE_GAP_US || s.startUs > ne + MERGE_GAP_US) {
                    kept.add(s);
                } else {
                    ns = Math.min(ns, s.startUs);
                    ne = Math.max(ne, s.endUs);
                }
            }
            kept.add(new Short(ns, ne));
            Collections.sort(kept, Comparator.comparingLong(s -> s.startUs));
            g.shorts.clear();
            g.shorts.addAll(kept);
            g.updatedAt = System.currentTimeMillis();
            saveGroup(ctx, g);
            if (prefsKey != null && !prefsKey.isEmpty()) {
                sp(ctx).edit().putString(PATH_PREFIX + prefsKey, uid).apply();
            }
            Log.i(TAG, "add uid=" + uid + " [" + ns + "," + ne + "] n=" + g.shorts.size());
            return true;
        }
    }

    /** Start/end pairs (microseconds) for the playback HUD. Empty when unknown. */
    public static long[] shortsForPrefsKey(Context ctx, String prefsKey) {
        if (ctx == null || prefsKey == null || prefsKey.isEmpty()) return new long[0];
        final SharedPreferences prefs = sp(ctx);
        final String pathRaw = prefs.getString(PATH_PREFIX + prefsKey, null);
        if (NO_UID.equals(pathRaw)) return new long[0];
        String uid = cachedUid(ctx, prefsKey);
        Group g = uid != null ? loadGroup(ctx, uid) : null;
        if (g == null) {
            // Cache missing (older install / index rebuilt elsewhere): match by location.
            KeyParts p = parseKey(prefsKey);
            if (p == null) return new long[0];
            for (Group candidate : listAll(ctx)) {
                if (candidate.smb == p.smb && candidate.size == p.size
                        && p.path.equals(candidate.path) && !candidate.shorts.isEmpty()) {
                    g = candidate;
                    prefs.edit().putString(PATH_PREFIX + prefsKey, candidate.uid).apply();
                    break;
                }
            }
            if (g == null) {
                // Remember the miss so the HUD's 400 ms poll does not rescan every group.
                prefs.edit().putString(PATH_PREFIX + prefsKey, NO_UID).apply();
                return new long[0];
            }
        }
        if (g.shorts.isEmpty()) return new long[0];
        long[] out = new long[g.shorts.size() * 2];
        for (int i = 0; i < g.shorts.size(); i++) {
            out[i * 2] = g.shorts.get(i).startUs;
            out[i * 2 + 1] = g.shorts.get(i).endUs;
        }
        return out;
    }

    /** Remove the clip that starts at {@code startUs}. Returns true if one was removed. */
    public static boolean deleteShort(Context ctx, String prefsKey, long startUs) {
        if (ctx == null || prefsKey == null || prefsKey.isEmpty()) return false;
        String uid = cachedUid(ctx, prefsKey);
        if (uid == null) {
            KeyParts p = parseKey(prefsKey);
            if (p != null) {
                for (Group candidate : listAll(ctx)) {
                    if (candidate.smb == p.smb && candidate.size == p.size
                            && p.path.equals(candidate.path)) {
                        uid = candidate.uid;
                        break;
                    }
                }
            }
        }
        return uid != null && deleteShortFromGroup(ctx, uid, startUs);
    }

    /** Remove the clip that starts at {@code startUs} from a specific group (browser page). */
    public static boolean deleteShortFromGroup(Context ctx, String uid, long startUs) {
        if (ctx == null || uid == null || uid.isEmpty()) return false;
        synchronized (LOCK) {
            Group g = loadGroup(ctx, uid);
            if (g == null) return false;
            int best = -1;
            long bestDelta = Long.MAX_VALUE;
            for (int i = 0; i < g.shorts.size(); i++) {
                long d = Math.abs(g.shorts.get(i).startUs - startUs);
                if (d < bestDelta) {
                    bestDelta = d;
                    best = i;
                }
            }
            if (best < 0 || bestDelta > 1_000_000L) return false;
            Short removed = g.shorts.remove(best);
            if (g.shorts.isEmpty()) {
                sp(ctx).edit().remove(GROUP_PREFIX + uid).apply();
            } else {
                g.updatedAt = System.currentTimeMillis();
                saveGroup(ctx, g);
            }
            Log.i(TAG, "delete uid=" + uid + " [" + removed.startUs + "," + removed.endUs + "]");
            return true;
        }
    }

    /** Every group that still has clips, newest first. */
    public static List<Group> listAll(Context ctx) {
        List<Group> out = new ArrayList<>();
        if (ctx == null) return out;
        Map<String, ?> all;
        try {
            all = sp(ctx).getAll();
        } catch (Exception e) {
            return out;
        }
        if (all == null || all.isEmpty()) return out;
        for (Map.Entry<String, ?> e : all.entrySet()) {
            String key = e.getKey();
            Object val = e.getValue();
            if (key == null || !key.startsWith(GROUP_PREFIX) || !(val instanceof String)) continue;
            try {
                Group g = parseGroup(key.substring(GROUP_PREFIX.length()), (String) val);
                if (g != null && !g.shorts.isEmpty()) out.add(g);
            } catch (Exception ignored) {
            }
        }
        Collections.sort(out, (a, b) -> Long.compare(b.updatedAt, a.updatedAt));
        return out;
    }

    /** Repair a group's cached location after an index rebuild. */
    public static void updateLocation(Context ctx, String uid, String path, boolean smb,
                                      long size, String name, String host) {
        if (ctx == null || uid == null || uid.isEmpty() || path == null || path.isEmpty()) return;
        synchronized (LOCK) {
            Group g = loadGroup(ctx, uid);
            if (g == null) return;
            boolean changed = !path.equals(g.path) || g.smb != smb || g.size != size
                    || (host != null && !host.isEmpty() && !host.equals(g.host));
            if (!changed) {
                // Still make the path cache usable for the HUD.
                sp(ctx).edit().putString(PATH_PREFIX + prefsKey(smb, path, size), uid).apply();
                return;
            }
            g.path = path;
            g.smb = smb;
            g.size = size;
            if (name != null && !name.isEmpty()) g.name = name;
            if (host != null && !host.isEmpty()) g.host = host;
            saveGroup(ctx, g);
            sp(ctx).edit().putString(PATH_PREFIX + prefsKey(smb, path, size), uid).apply();
            Log.i(TAG, "relocate uid=" + uid + " -> " + (smb ? "smb:" : "local:") + path);
        }
    }

    /** True when the group's last known local path still exists. */
    public static boolean localFileExists(Group g) {
        return g == null || g.smb || (g.path != null && new File(g.path).isFile());
    }

    // ------------------------------------------------------------ internals

    private static Group loadGroup(Context ctx, String uid) {
        if (uid == null || uid.isEmpty()) return null;
        String raw = sp(ctx).getString(GROUP_PREFIX + uid, null);
        if (raw == null || raw.isEmpty()) return null;
        try {
            return parseGroup(uid, raw);
        } catch (Exception e) {
            return null;
        }
    }

    private static Group parseGroup(String uid, String raw) throws Exception {
        JSONObject o = new JSONObject(raw);
        Group g = new Group(uid);
        g.name = o.optString("name", "");
        g.path = o.optString("path", "");
        g.smb = o.optBoolean("smb", false);
        g.size = o.optLong("size", 0L);
        g.host = o.optString("host", "");
        g.updatedAt = o.optLong("upd", 0L);
        JSONArray arr = o.optJSONArray("shorts");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject s = arr.optJSONObject(i);
                if (s == null) continue;
                long start = s.optLong("s", -1L);
                long end = s.optLong("e", -1L);
                if (start < 0L || end <= start) continue;
                g.shorts.add(new Short(start, end));
            }
        }
        Collections.sort(g.shorts, Comparator.comparingLong(s -> s.startUs));
        if (g.name.isEmpty()) g.name = nameOf(g.path);
        return g;
    }

    private static void saveGroup(Context ctx, Group g) {
        try {
            JSONObject o = new JSONObject();
            o.put("name", g.name != null ? g.name : "");
            o.put("path", g.path != null ? g.path : "");
            o.put("smb", g.smb);
            o.put("size", g.size);
            if (g.host != null && !g.host.isEmpty()) o.put("host", g.host);
            o.put("upd", g.updatedAt);
            JSONArray arr = new JSONArray();
            for (Short s : g.shorts) {
                JSONObject j = new JSONObject();
                j.put("s", s.startUs);
                j.put("e", s.endUs);
                arr.put(j);
            }
            o.put("shorts", arr);
            sp(ctx).edit().putString(GROUP_PREFIX + g.uid, o.toString()).apply();
        } catch (Exception e) {
            Log.w(TAG, "save group failed: " + e.getMessage());
        }
    }

    private static String nameOf(String path) {
        if (path == null) return "";
        String p = path;
        int slash = Math.max(p.lastIndexOf('/'), p.lastIndexOf('\\'));
        if (slash >= 0 && slash < p.length() - 1) p = p.substring(slash + 1);
        return p;
    }

    public static String formatRange(long startUs, long endUs) {
        String a = DurationCache.formatUs(Math.max(0L, startUs));
        String b = DurationCache.formatUs(Math.max(0L, endUs));
        if (a.isEmpty()) a = "0:00";
        if (b.isEmpty()) b = "0:00";
        return a + "–" + b;
    }

    private static String md5(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] d = md.digest(data);
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) sb.append(String.format(Locale.US, "%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }
}
