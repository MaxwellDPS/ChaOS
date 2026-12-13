/*
 * ChaOS: Settings > System > Developer options > ChaOS > Earthquake Alerts.
 * Three submenus, each with its own remote-feed switch (all default off):
 *   Alert feed          chaos_quake_enabled          (connect to the feed at all)
 *   Take Action alerts  chaos_quake_feed_take_action (feed may raise the full-screen alert)
 *   Be Aware alerts     chaos_quake_feed_be_aware    (feed may post the Be Aware notification)
 */
package com.android.settings.chaos;

import android.content.ContentResolver;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;

import androidx.preference.Preference;

import com.android.settings.R;
import com.android.settings.SettingsPreferenceFragment;

public class ChaosQuakeSettingsFragment extends SettingsPreferenceFragment {
    private static final String PREF_FEED = "chaos_quake_feed";
    private static final String PREF_TAKE_ACTION = "chaos_quake_take_action";
    private static final String PREF_BE_AWARE = "chaos_quake_be_aware";
    private static final String PREF_STATUS = "chaos_quake_status";

    private final ContentObserver mObserver = new ContentObserver(new Handler(Looper.getMainLooper())) {
        @Override
        public void onChange(boolean selfChange) {
            update();
        }
    };

    @Override
    public int getMetricsCategory() {
        return 0; // SettingsEnums.PAGE_UNKNOWN
    }

    @Override
    protected int getPreferenceScreenResId() {
        return R.xml.chaos_quake_settings;
    }

    @Override
    public void onResume() {
        super.onResume();
        ContentResolver cr = getContentResolver();
        for (String k : new String[] {ChaosQuake.KEY_STATUS, ChaosQuake.KEY_ENABLED,
                ChaosQuake.KEY_FEED_TAKE_ACTION, ChaosQuake.KEY_FEED_BE_AWARE}) {
            cr.registerContentObserver(Settings.Global.getUriFor(k), false, mObserver);
        }
        update();
    }

    @Override
    public void onPause() {
        getContentResolver().unregisterContentObserver(mObserver);
        super.onPause();
    }

    private void update() {
        ContentResolver cr = getContentResolver();
        setSummary(PREF_FEED, ChaosQuake.getBool(cr, ChaosQuake.KEY_ENABLED)
                ? feedSummary(ChaosQuake.get(cr, ChaosQuake.KEY_URL, ""))
                : getString(R.string.chaos_quake_remote_off));
        setSummary(PREF_TAKE_ACTION, getString(ChaosQuake.getBool(cr, ChaosQuake.KEY_FEED_TAKE_ACTION)
                ? R.string.chaos_quake_remote_on : R.string.chaos_quake_remote_off));
        setSummary(PREF_BE_AWARE, getString(ChaosQuake.getBool(cr, ChaosQuake.KEY_FEED_BE_AWARE)
                ? R.string.chaos_quake_remote_on : R.string.chaos_quake_remote_off));
        setSummary(PREF_STATUS, ChaosQuake.get(cr, ChaosQuake.KEY_STATUS,
                getString(R.string.chaos_quake_status_unknown)));
    }

    private String feedSummary(String url) {
        if (url.isEmpty()) return getString(R.string.chaos_quake_url_unset);
        Uri u = Uri.parse(url);
        String host = u.getHost() == null ? url : u.getHost();
        String scheme = u.getScheme() == null ? "" : u.getScheme();
        return getString(scheme.startsWith("ws")
                ? R.string.chaos_quake_feed_summary_ws : R.string.chaos_quake_feed_summary_http, host);
    }

    private void setSummary(String key, CharSequence s) {
        Preference p = findPreference(key);
        if (p != null) p.setSummary(s);
    }
}
