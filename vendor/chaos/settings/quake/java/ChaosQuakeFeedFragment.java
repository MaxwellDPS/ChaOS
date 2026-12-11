/*
 * ChaOS: Earthquake Alerts > Alert feed. Remote-feed switch (default off), feed URL
 * (http(s):// = poll, ws(s):// = WebSocket), poll interval, minimum magnitude, shared secret.
 */
package com.android.settings.chaos;

import android.content.ContentResolver;
import android.content.Intent;
import android.database.ContentObserver;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.widget.Toast;

import androidx.preference.EditTextPreference;
import androidx.preference.ListPreference;
import androidx.preference.Preference;
import androidx.preference.TwoStatePreference;

import com.android.settings.R;
import com.android.settings.SettingsPreferenceFragment;

public class ChaosQuakeFeedFragment extends SettingsPreferenceFragment
        implements Preference.OnPreferenceChangeListener {
    private static final String PREF_ENABLED = "chaos_quake_enabled";
    private static final String PREF_URL = "chaos_quake_url";
    private static final String PREF_INTERVAL = "chaos_quake_poll_interval";
    private static final String PREF_MIN_MAG = "chaos_quake_min_magnitude";
    private static final String PREF_SECRET = "chaos_quake_secret";
    private static final String PREF_STATUS = "chaos_quake_status";

    private final ContentObserver mStatusObserver = new ContentObserver(new Handler(Looper.getMainLooper())) {
        @Override
        public void onChange(boolean selfChange) {
            updateStatus();
        }
    };

    @Override
    public int getMetricsCategory() {
        return 0; // SettingsEnums.PAGE_UNKNOWN
    }

    @Override
    protected int getPreferenceScreenResId() {
        return R.xml.chaos_quake_feed;
    }

    @Override
    public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
        super.onCreatePreferences(savedInstanceState, rootKey);
        ContentResolver cr = getContentResolver();

        TwoStatePreference enabled = findPreference(PREF_ENABLED);
        enabled.setChecked(ChaosQuake.getBool(cr, ChaosQuake.KEY_ENABLED));
        enabled.setOnPreferenceChangeListener(this);

        EditTextPreference url = findPreference(PREF_URL);
        url.setText(ChaosQuake.get(cr, ChaosQuake.KEY_URL, ""));
        url.setOnBindEditTextListener(e -> {
            e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
            e.setSingleLine(true);
        });
        url.setOnPreferenceChangeListener(this);

        ListPreference interval = findPreference(PREF_INTERVAL);
        interval.setValue(String.valueOf(Settings.Global.getInt(cr, ChaosQuake.KEY_POLL_INTERVAL, 30)));
        interval.setOnPreferenceChangeListener(this);

        ListPreference minMag = findPreference(PREF_MIN_MAG);
        minMag.setValue(ChaosQuake.get(cr, ChaosQuake.KEY_MIN_MAGNITUDE, "4.5"));
        minMag.setOnPreferenceChangeListener(this);

        EditTextPreference secret = findPreference(PREF_SECRET);
        secret.setText("");
        secret.setOnBindEditTextListener(e -> {
            e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            e.setSingleLine(true);
            e.setText("");
        });
        secret.setOnPreferenceChangeListener(this);

        updateSummaries();
    }

    @Override
    public void onResume() {
        super.onResume();
        getContentResolver().registerContentObserver(
                Settings.Global.getUriFor(ChaosQuake.KEY_STATUS), false, mStatusObserver);
        updateStatus();
    }

    @Override
    public void onPause() {
        getContentResolver().unregisterContentObserver(mStatusObserver);
        super.onPause();
    }

    @Override
    public boolean onPreferenceChange(Preference pref, Object value) {
        ContentResolver cr = getContentResolver();
        switch (pref.getKey()) {
            case PREF_ENABLED:
                ChaosQuake.putBool(cr, ChaosQuake.KEY_ENABLED, (Boolean) value);
                break;
            case PREF_URL: {
                String url = ((String) value).trim();
                if (!ChaosQuake.validUrl(url)) {
                    Toast.makeText(getContext(), R.string.chaos_quake_url_invalid, Toast.LENGTH_LONG).show();
                    return false;
                }
                Settings.Global.putString(cr, ChaosQuake.KEY_URL, url);
                break;
            }
            case PREF_INTERVAL:
                Settings.Global.putInt(cr, ChaosQuake.KEY_POLL_INTERVAL, Integer.parseInt((String) value));
                break;
            case PREF_MIN_MAG:
                Settings.Global.putString(cr, ChaosQuake.KEY_MIN_MAGNITUDE, (String) value);
                break;
            case PREF_SECRET:
                // Handed to the app directly; only "is set" goes into Settings.Global.
                ChaosQuake.send(getContext(), new Intent(ChaosQuake.ACTION_SET_SECRET)
                        .putExtra("secret", ((String) value).trim()));
                ChaosQuake.putBool(cr, ChaosQuake.KEY_SECRET_SET, !((String) value).trim().isEmpty());
                getView().post(this::updateSummaries);
                return false; // never keep the secret in Settings' own preferences
            default:
                return false;
        }
        getView().post(this::updateSummaries);
        return true;
    }

    private void updateSummaries() {
        ContentResolver cr = getContentResolver();
        String url = ChaosQuake.get(cr, ChaosQuake.KEY_URL, "");
        findPreference(PREF_URL).setSummary(url.isEmpty() ? getString(R.string.chaos_quake_url_unset) : url);
        boolean ws = url.toLowerCase(java.util.Locale.ROOT).startsWith("ws");
        Preference interval = findPreference(PREF_INTERVAL);
        interval.setEnabled(!ws);
        interval.setSummary(ws ? getString(R.string.chaos_quake_interval_ws)
                : getString(R.string.chaos_quake_interval_summary,
                        Settings.Global.getInt(cr, ChaosQuake.KEY_POLL_INTERVAL, 30)));
        findPreference(PREF_MIN_MAG).setSummary(getString(R.string.chaos_quake_min_mag_summary,
                ChaosQuake.get(cr, ChaosQuake.KEY_MIN_MAGNITUDE, "4.5")));
        findPreference(PREF_SECRET).setSummary(ChaosQuake.getBool(cr, ChaosQuake.KEY_SECRET_SET)
                ? R.string.chaos_quake_secret_set : R.string.chaos_quake_secret_unset);
    }

    private void updateStatus() {
        Preference p = findPreference(PREF_STATUS);
        if (p != null) {
            p.setSummary(ChaosQuake.get(getContentResolver(), ChaosQuake.KEY_STATUS,
                    getString(R.string.chaos_quake_status_unknown)));
        }
    }
}
