/*
 * ChaOS: Settings > System > Developer options > ChaOS. Single hub for ChaOS features: Earthquake Alerts (this
 * patch) and WEA Alerts (com.chaos.wea, linked by explicit intent; WEA=1 images only).
 */
package com.android.settings.chaos;

import android.content.Intent;
import android.content.pm.ResolveInfo;

import androidx.preference.Preference;

import com.android.settings.R;
import com.android.settings.SettingsPreferenceFragment;

public class ChaosSettingsFragment extends SettingsPreferenceFragment {
    private static final String KEY_QUAKE = "chaos_earthquake_alerts";
    private static final String KEY_WEA = "chaos_wea_alerts";

    @Override
    public int getMetricsCategory() {
        return 0; // SettingsEnums.PAGE_UNKNOWN
    }

    @Override
    protected int getPreferenceScreenResId() {
        return R.xml.chaos_settings;
    }

    @Override
    public void onResume() {
        super.onResume();
        // WEA app (com.chaos.wea) exists only in WEA=1 images: show its row only if the
        // explicit intent from chaos_settings.xml resolves to an exported activity.
        Preference wea = findPreference(KEY_WEA);
        if (wea != null) {
            Intent i = wea.getIntent();
            ResolveInfo ri = i == null ? null : getContext().getPackageManager().resolveActivity(i, 0);
            wea.setVisible(ri != null && ri.activityInfo != null && ri.activityInfo.exported);
        }
        Preference quake = findPreference(KEY_QUAKE);
        if (quake == null) return;
        boolean installed = ChaosQuake.installed(getContext());
        quake.setEnabled(installed);
        quake.setSummary(installed
                ? (ChaosQuake.getBool(getContentResolver(), ChaosQuake.KEY_ENABLED)
                        ? ChaosQuake.get(getContentResolver(), ChaosQuake.KEY_STATUS,
                                getString(R.string.chaos_quake_summary_on))
                        : getString(R.string.chaos_quake_summary_off))
                : getString(R.string.chaos_quake_not_installed));
    }
}
