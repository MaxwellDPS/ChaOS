package com.chaos.wea;

import android.app.Fragment;
import android.os.Bundle;
import android.preference.Preference;
import android.preference.PreferenceScreen;
import android.preference.PreferenceFragment;
import android.preference.SwitchPreference;

/** System > Developer options > ChaOS > WEA Alerts > Alert types from feed: one switch per type, all default off. */
public class WeaTypesActivity extends BaseSettingsActivity {
    @Override
    Fragment createFragment() {
        return new Page();
    }

    public static class Page extends PreferenceFragment {
        @Override
        public void onCreate(Bundle state) {
            super.onCreate(state);
            PreferenceScreen screen = getPreferenceManager().createPreferenceScreen(getActivity());
            Preference header = new Preference(getActivity());
            header.setSummary(R.string.feed_types_header);
            header.setSelectable(false);
            screen.addPreference(header);
            for (String[] t : Payload.CLASSES) {
                SwitchPreference sw = new SwitchPreference(getActivity());
                sw.setKey(Prefs.FEED_TYPE_PREFIX + t[0]);
                sw.setTitle(t[1]);
                sw.setSummary(getString("presidential".equals(t[0])
                        ? R.string.feed_type_presidential_summary : R.string.feed_type_summary, t[2]));
                // Must match Prefs.feedTypeEnabled: opening this screen persists the default.
                sw.setDefaultValue(getResources().getBoolean(R.bool.default_types_enabled));
                screen.addPreference(sw);
            }
            setPreferenceScreen(screen);
        }
    }
}
