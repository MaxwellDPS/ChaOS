package com.chaos.wea;

import android.app.AlertDialog;
import android.app.Fragment;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.preference.EditTextPreference;
import android.preference.ListPreference;
import android.preference.Preference;
import android.preference.PreferenceFragment;

/** System > Developer options > ChaOS > WEA Alerts. */
public class WeaSettingsActivity extends BaseSettingsActivity {
    @Override
    Fragment createFragment() {
        return new Page();
    }

    public static class Page extends PreferenceFragment
            implements SharedPreferences.OnSharedPreferenceChangeListener {
        @Override
        public void onCreate(Bundle state) {
            super.onCreate(state);
            addPreferencesFromResource(R.xml.wea_settings);
            findPreference("payload_format").setOnPreferenceClickListener(p -> {
                new AlertDialog.Builder(getActivity())
                        .setTitle(R.string.payload_format)
                        .setMessage(R.string.payload_format_text)
                        .setPositiveButton(android.R.string.ok, null)
                        .show();
                return true;
            });
            FeedKeys keys = FeedMonitor.get(getActivity()).keys();
            findPreference(Prefs.FEED_ENABLED).setSummary(keys.isEmpty()
                    ? R.string.feed_enabled_summary : R.string.feed_enabled_summary_signed);
            findPreference("feed_key").setSummary(keys.isEmpty()
                    ? getString(R.string.feed_key_none)
                    : String.join("\n", keys.fingerprints()));
        }

        @Override
        public void onResume() {
            super.onResume();
            Prefs.get(getActivity()).registerOnSharedPreferenceChangeListener(this);
            refresh();
        }

        @Override
        public void onPause() {
            Prefs.get(getActivity()).unregisterOnSharedPreferenceChangeListener(this);
            super.onPause();
        }

        @Override
        public void onSharedPreferenceChanged(SharedPreferences sp, String key) {
            if (getActivity() != null) getActivity().runOnUiThread(this::refresh);
        }

        private void refresh() {
            if (getActivity() == null) return;
            String url = Prefs.feedUrl(getActivity());
            ((EditTextPreference) findPreference(Prefs.FEED_URL)).setSummary(
                    url.isEmpty() ? getString(R.string.feed_url_unset) : url);
            ListPreference poll = (ListPreference) findPreference(Prefs.POLL_MINUTES);
            poll.setSummary(poll.getEntry() + ". " + getString(R.string.poll_interval_summary));
            poll.setEnabled(url.toLowerCase().startsWith("http"));
            int n = Prefs.feedTypesEnabled(getActivity());
            Preference types = findPreference("feed_types");
            types.setSummary(n == 0 ? getString(R.string.feed_types_none)
                    : getString(R.string.feed_types_some, n, Payload.CLASSES.length));
            findPreference("feed_status").setSummary(Prefs.status(getActivity()));
        }
    }
}
