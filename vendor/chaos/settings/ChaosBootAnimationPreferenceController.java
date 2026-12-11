/*
 * ChaOS: Settings > Display > Boot animation. Installed by remote/bootanim_pick.sh.
 * Writes persist.chaos.bootanim; bootanimation plays /product/media/bootanimation-<value>.zip
 * on the next boot, or the default animation when that file does not exist.
 */
package com.android.settings.display;

import android.content.Context;
import android.os.SystemProperties;

import androidx.preference.ListPreference;
import androidx.preference.Preference;

import com.android.settings.core.BasePreferenceController;

public class ChaosBootAnimationPreferenceController extends BasePreferenceController
        implements Preference.OnPreferenceChangeListener {

    static final String PROPERTY = "persist.chaos.bootanim";
    static final String DEFAULT_VALUE = "decode";

    public ChaosBootAnimationPreferenceController(Context context, String preferenceKey) {
        super(context, preferenceKey);
    }

    @Override
    public int getAvailabilityStatus() {
        return AVAILABLE;
    }

    @Override
    public void updateState(Preference preference) {
        ListPreference list = (ListPreference) preference;
        String value = SystemProperties.get(PROPERTY, DEFAULT_VALUE);
        if (list.findIndexOfValue(value) < 0) {
            value = DEFAULT_VALUE;
        }
        list.setValue(value);
        list.setSummary(list.getEntry());
    }

    @Override
    public boolean onPreferenceChange(Preference preference, Object newValue) {
        ListPreference list = (ListPreference) preference;
        String value = (String) newValue;
        int index = list.findIndexOfValue(value);
        if (index < 0) {
            return false;
        }
        SystemProperties.set(PROPERTY, value);
        list.setSummary(list.getEntries()[index]);
        return true;
    }
}
