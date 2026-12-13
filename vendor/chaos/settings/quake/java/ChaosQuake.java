/*
 * ChaOS: shared constants/helpers for Settings > System > Developer options > ChaOS > Earthquake Alerts.
 * Copied into packages/apps/Settings/src/com/android/settings/chaos/ by remote/quake_settings.sh.
 *
 * Settings.Global keys are shared with the com.chaos.quakealert system app (Config.kt);
 * change both together.
 */
package com.android.settings.chaos;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.provider.Settings;

final class ChaosQuake {
    static final String PKG = "com.chaos.quakealert";

    static final String KEY_ENABLED = "chaos_quake_enabled";              // 0/1, default 0
    static final String KEY_URL = "chaos_quake_url";
    static final String KEY_POLL_INTERVAL = "chaos_quake_poll_interval";  // seconds
    static final String KEY_MIN_MAGNITUDE = "chaos_quake_min_magnitude";  // "4.5"
    static final String KEY_SECRET_SET = "chaos_quake_secret_set";        // 0/1 (secret itself never stored here)
    static final String KEY_STATUS = "chaos_quake_status";                // written by the app
    static final String KEY_FEED_TAKE_ACTION = "chaos_quake_feed_take_action"; // 0/1, default 0
    static final String KEY_FEED_BE_AWARE = "chaos_quake_feed_be_aware";       // 0/1, default 0

    static final String ACTION_TRIGGER = "com.chaos.quakealert.TRIGGER";
    static final String ACTION_SET_SECRET = "com.chaos.quakealert.SET_SECRET";

    private ChaosQuake() {}

    static boolean installed(Context c) {
        try {
            c.getPackageManager().getApplicationInfo(PKG, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    static boolean getBool(ContentResolver cr, String key) {
        return Settings.Global.getInt(cr, key, 0) == 1;
    }

    static void putBool(ContentResolver cr, String key, boolean on) {
        Settings.Global.putInt(cr, key, on ? 1 : 0);
    }

    static String get(ContentResolver cr, String key, String def) {
        String v = Settings.Global.getString(cr, key);
        return v == null ? def : v;
    }

    /** Explicit broadcast to the app; its receiver requires WRITE_SECURE_SETTINGS, which Settings holds. */
    static void send(Context c, Intent i) {
        c.sendBroadcast(i.setPackage(PKG));
    }

    static boolean validUrl(String url) {
        if (url == null) return false;
        String u = url.trim().toLowerCase(java.util.Locale.ROOT);
        return u.isEmpty() || u.startsWith("https://") || u.startsWith("http://")
                || u.startsWith("wss://") || u.startsWith("ws://");
    }
}
