/*
 * ChaOS: Earthquake Alerts > Take Action alerts / Be Aware alerts.
 * Each has its own remote-feed switch (default off) and a local test button.
 */
package com.android.settings.chaos;

import android.content.Intent;
import android.os.Bundle;

import androidx.preference.Preference;
import androidx.preference.TwoStatePreference;

import com.android.settings.R;
import com.android.settings.SettingsPreferenceFragment;

public abstract class ChaosQuakeLevelFragment extends SettingsPreferenceFragment {
    private static final String PREF_REMOTE = "chaos_quake_level_remote";
    private static final String PREF_ABOUT = "chaos_quake_level_about";
    private static final String PREF_TEST = "chaos_quake_level_test";

    /** Settings.Global key of this level's remote-feed switch. */
    abstract String remoteKey();
    abstract int aboutRes();
    abstract int testSummaryRes();
    /** Extras for the app's TRIGGER broadcast. */
    abstract void fillTest(Intent i);

    @Override
    public int getMetricsCategory() {
        return 0; // SettingsEnums.PAGE_UNKNOWN
    }

    @Override
    protected int getPreferenceScreenResId() {
        return R.xml.chaos_quake_level;
    }

    @Override
    public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
        super.onCreatePreferences(savedInstanceState, rootKey);
        TwoStatePreference remote = findPreference(PREF_REMOTE);
        remote.setChecked(ChaosQuake.getBool(getContentResolver(), remoteKey()));
        remote.setOnPreferenceChangeListener((p, v) -> {
            ChaosQuake.putBool(getContentResolver(), remoteKey(), (Boolean) v);
            return true;
        });

        findPreference(PREF_ABOUT).setSummary(aboutRes());

        Preference test = findPreference(PREF_TEST);
        test.setSummary(testSummaryRes());
        test.setOnPreferenceClickListener(p -> {
            Intent i = new Intent(ChaosQuake.ACTION_TRIGGER);
            fillTest(i);
            ChaosQuake.send(getContext(), i);
            return true;
        });
    }

    /** Full-screen Drop / Cover / Hold with the loud chime. */
    public static class TakeAction extends ChaosQuakeLevelFragment {
        @Override String remoteKey() { return ChaosQuake.KEY_FEED_TAKE_ACTION; }
        @Override int aboutRes() { return R.string.chaos_quake_take_action_about; }
        @Override int testSummaryRes() { return R.string.chaos_quake_take_action_test_summary; }
        @Override void fillTest(Intent i) { i.putExtra("demo", true); }
    }

    /** "Earthquake nearby" notification for light shaking. */
    public static class BeAware extends ChaosQuakeLevelFragment {
        @Override String remoteKey() { return ChaosQuake.KEY_FEED_BE_AWARE; }
        @Override int aboutRes() { return R.string.chaos_quake_be_aware_about; }
        @Override int testSummaryRes() { return R.string.chaos_quake_be_aware_test_summary; }
        @Override void fillTest(Intent i) {
            i.putExtra("level", "be_aware").putExtra("test", true)
                    .putExtra("mag", 5.1f).putExtra("dist_km", 42f);
        }
    }
}
