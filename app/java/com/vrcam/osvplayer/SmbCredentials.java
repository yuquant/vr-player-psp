package com.vrcam.osvplayer;

import android.content.SharedPreferences;

/** Per-host SMB credentials stored in SharedPreferences. */
public final class SmbCredentials {
    private SmbCredentials() {}

    private static String keyUser(String host) {
        return "smb_cred_" + sanitize(host) + "_user";
    }

    private static String keyPass(String host) {
        return "smb_cred_" + sanitize(host) + "_pass";
    }

    private static String sanitize(String host) {
        return host == null ? "" : host.replaceAll("[^a-zA-Z0-9._-]", "_");
    }

    /** True after this host has been saved at least once (empty guest user still counts). */
    public static boolean has(SharedPreferences sp, String host) {
        return sp != null && host != null && sp.contains(keyUser(host));
    }

    public static String user(SharedPreferences sp, String host) {
        if (sp.contains(keyUser(host))) {
            String u = sp.getString(keyUser(host), "");
            return u != null ? u : "";
        }
        String u = sp.getString("smb_user", "");
        return u != null ? u : "";
    }

    public static String pass(SharedPreferences sp, String host) {
        if (sp.contains(keyPass(host))) {
            String p = sp.getString(keyPass(host), "");
            return p != null ? p : "";
        }
        String p = sp.getString("smb_pass", "");
        return p != null ? p : "";
    }

    public static void save(SharedPreferences sp, String host, String user, String pass) {
        sp.edit()
                .putString(keyUser(host), user != null ? user : "")
                .putString(keyPass(host), pass != null ? pass : "")
                .putString("smb_user", user != null ? user : "")
                .putString("smb_pass", pass != null ? pass : "")
                .putString("smb_last_host", host != null ? host : "")
                .apply();
    }

    /** Keep credentials; only bump last-used host after a successful connect. */
    public static void markUsed(SharedPreferences sp, String host) {
        if (sp == null || host == null || host.isEmpty()) return;
        sp.edit().putString("smb_last_host", host).apply();
    }

    public static void clear(SharedPreferences sp, String host) {
        sp.edit().remove(keyUser(host)).remove(keyPass(host)).apply();
    }
}
