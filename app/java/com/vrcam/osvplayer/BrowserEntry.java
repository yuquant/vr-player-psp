package com.vrcam.osvplayer;

import java.util.Locale;

/** Folder / host / share / video item in local / SMB browser. */
public final class BrowserEntry {
    /** Still photos (JPEG/PNG) share Kind.JPG — same browse / VR display path. */
    public enum Kind { HOST, SHARE, DIR, OSV, MP4, JPG }

    public final Kind kind;
    public final String name;
    public final String path;
    public final long size;
    /** Last write / modification time, epoch millis. */
    public final long mtime;
    /** Creation (birth) time, epoch millis. Falls back to {@link #mtime} when unknown. */
    public final long ctime;
    /** Last access time, epoch millis. Falls back to {@link #mtime} when unknown. */
    public final long atime;
    public final boolean smb;

    public BrowserEntry(Kind kind, String name, String path, long size, long mtime, boolean smb) {
        this(kind, name, path, size, mtime, mtime, mtime, smb);
    }

    public BrowserEntry(Kind kind, String name, String path, long size,
                        long mtime, long ctime, long atime, boolean smb) {
        this.kind = kind;
        this.name = name;
        this.path = path;
        this.size = size;
        this.mtime = mtime;
        this.ctime = ctime > 0 ? ctime : mtime;
        this.atime = atime > 0 ? atime : mtime;
        this.smb = smb;
    }

    /** JPEG / PNG still images (same photo browse + display path). */
    public static boolean isStillImageName(String name) {
        String s = name == null ? "" : name.toLowerCase(Locale.US);
        return s.endsWith(".jpg") || s.endsWith(".jpeg") || s.endsWith(".png");
    }

    public boolean isDir() {
        return kind == Kind.DIR || kind == Kind.HOST || kind == Kind.SHARE;
    }

    public boolean isVideo() {
        return kind == Kind.OSV || kind == Kind.MP4;
    }

    public boolean isPhoto() {
        return kind == Kind.JPG;
    }

    /**
     * Default play mode by kind. MP4/JPG are overridden at open by {@link Mp4Probe}
     * (≈2:1 → SBS ERP VR180, else flat 2D).
     */
    public String videoMode() {
        if (kind == Kind.JPG) return Mp4Probe.MODE_2D;
        if (kind == Kind.MP4) return Mp4Probe.MODE_2D;
        return "190-FISHEYE";
    }

    public String thumbKey() {
        return (smb ? "smb:" : "local:") + path + "|" + size + "|" + mtime;
    }

    /** Stable id for resume prefs (path+size; mtime omitted — SMB mtime jitters). */
    public String prefsKey() {
        return VideoPrefs.keyFor(this);
    }
}
