package com.chaos.wea;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.UserManager;

import java.text.DateFormat;
import java.util.Date;

/** Setting keys and the status line shown in Settings. */
final class Prefs {
    private Prefs() {}

    static final String FEED_ENABLED = "feed_enabled";
    static final String FEED_URL = "feed_url";
    static final String POLL_MINUTES = "poll_minutes";
    /** Per-class feed switch: FEED_TYPE_PREFIX + class. All default off. */
    static final String FEED_TYPE_PREFIX = "feed_type_";

    // Internal state, not shown as preferences.
    static final String STATUS = "status";
    static final String SEEN_IDS = "seen_ids";           // JSON {id: issuedSeconds}
    static final String RECENT_SENDS = "recent_sends";   // JSON [epochMillis, ...]
    static final String ETAG = "etag";
    static final String ETAG_URL = "etag_url";

    static SharedPreferences get(Context c) {
        return c.getSharedPreferences(c.getPackageName() + "_preferences", Context.MODE_PRIVATE);
    }

    static boolean feedEnabled(Context c) {
        return get(c).getBoolean(FEED_ENABLED, false);
    }

    static String feedUrl(Context c) {
        // Build-time default (WEA_FEED_URL via remote/wea.sh) until the user sets one.
        String u = get(c).getString(FEED_URL, c.getString(R.string.default_feed_url));
        return u == null ? "" : u.trim();
    }

    static int pollMinutes(Context c) {
        try {
            return Math.max(1, Integer.parseInt(get(c).getString(POLL_MINUTES, "5")));
        } catch (NumberFormatException e) {
            return 5;
        }
    }

    static boolean feedTypeEnabled(Context c, String cls) {
        return get(c).getBoolean(FEED_TYPE_PREFIX + cls, false);
    }

    static int feedTypesEnabled(Context c) {
        int n = 0;
        for (String[] t : Payload.CLASSES) if (feedTypeEnabled(c, t[0])) n++;
        return n;
    }

    static void status(Context c, String msg) {
        String ts = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                .format(new Date());
        get(c).edit().putString(STATUS, ts + ": " + msg).apply();
    }

    static String status(Context c) {
        return get(c).getString(STATUS, "Idle");
    }

    /** Settings and the monitor are for the device owner only. */
    static boolean isOwner(Context c) {
        return c.getSystemService(UserManager.class).isSystemUser();
    }
}
