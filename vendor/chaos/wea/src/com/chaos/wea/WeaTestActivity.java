package com.chaos.wea;

import android.app.AlertDialog;
import android.app.Fragment;
import android.os.Bundle;
import android.preference.CheckBoxPreference;
import android.preference.EditTextPreference;
import android.preference.ListPreference;
import android.preference.Preference;
import android.preference.PreferenceFragment;
import android.telephony.TelephonyManager;

import java.text.DateFormat;
import java.util.Date;

/**
 * System > Developer options > ChaOS > WEA Alerts > Test alerts. Sends only on a user tap plus a confirmation
 * dialog; not affected by the feed switches.
 */
public class WeaTestActivity extends BaseSettingsActivity {
    @Override
    Fragment createFragment() {
        return new Page();
    }

    public static class Page extends PreferenceFragment {
        private ListPreference preset, slot;
        private EditTextPreference body;
        private CheckBoxPreference etwsPrimary, ucs2;
        private Preference send, result;

        @Override
        public void onCreate(Bundle state) {
            super.onCreate(state);
            addPreferencesFromResource(R.xml.wea_test);
            preset = (ListPreference) findPreference("test_preset");
            body = (EditTextPreference) findPreference("test_body");
            slot = (ListPreference) findPreference("test_slot");
            etwsPrimary = (CheckBoxPreference) findPreference("test_etws_primary");
            ucs2 = (CheckBoxPreference) findPreference("test_ucs2");
            send = findPreference("test_send");
            result = findPreference("test_result");

            Preset[] all = Preset.values();
            CharSequence[] names = new CharSequence[all.length - 1];
            CharSequence[] values = new CharSequence[all.length - 1];
            int n = 0;
            for (Preset p : all) {
                if (p == Preset.CUSTOM) continue;
                names[n] = p.toString();
                values[n++] = p.name();
            }
            preset.setEntries(names);
            preset.setEntryValues(values);

            int modems = Math.max(1, getActivity().getSystemService(TelephonyManager.class)
                    .getActiveModemCount());
            CharSequence[] slotNames = new CharSequence[modems];
            CharSequence[] slotValues = new CharSequence[modems];
            for (int i = 0; i < modems; i++) {
                slotNames[i] = "SIM " + (i + 1) + " (slot " + i + ")";
                slotValues[i] = String.valueOf(i);
            }
            slot.setEntries(slotNames);
            slot.setEntryValues(slotValues);
            slot.setValueIndex(0);
            slot.setEnabled(modems > 1);

            preset.setOnPreferenceChangeListener((p, v) -> {
                selectPreset(Preset.valueOf((String) v));
                return true;
            });
            body.setOnPreferenceChangeListener((p, v) -> {
                body.setSummary((String) v);
                return true;
            });
            slot.setOnPreferenceChangeListener((p, v) -> {
                slot.setSummary(slotNames[Integer.parseInt((String) v)]);
                return true;
            });
            send.setOnPreferenceClickListener(p -> {
                confirm();
                return true;
            });

            preset.setValue(Preset.EXTREME.name());
            selectPreset(Preset.EXTREME);
            slot.setSummary(slotNames[0]);
            result.setSummary("-");
        }

        private void selectPreset(Preset p) {
            preset.setSummary(p.toString());
            body.setText(p.defaultBody);
            body.setSummary(p.defaultBody);
            etwsPrimary.setEnabled(p.isEtws());
            if (!p.isEtws()) etwsPrimary.setChecked(false);
        }

        private Request build() {
            Preset p = Preset.valueOf(preset.getValue());
            Request r = new Request();
            r.messageId = p.messageId;
            r.body = body.getText() == null ? "" : body.getText();
            r.slot = Integer.parseInt(slot.getValue());
            r.etwsPrimary = etwsPrimary.isEnabled() && etwsPrimary.isChecked();
            r.forceUcs2 = ucs2.isChecked();
            return r;
        }

        private void confirm() {
            final Request r;
            try {
                r = build();
                r.pdus();   // validate length before asking
            } catch (IllegalArgumentException e) {
                show("Not sent: " + e.getMessage());
                return;
            }
            new AlertDialog.Builder(getActivity())
                    .setTitle(R.string.test_confirm_title)
                    .setMessage(getString(R.string.test_confirm, preset.getSummary(), r.slot))
                    .setPositiveButton(R.string.send, (d, w) -> doSend(r))
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
        }

        private void doSend(Request r) {
            send.setEnabled(false);
            show("Sending…");
            java.util.List<byte[]> pdus = r.pdus();
            final int serial = r.lastSerial;
            final long sentAt = System.currentTimeMillis();
            final android.content.Context app = getActivity().getApplicationContext();
            CbsInjector.send(app, r.slot, pdus, (ok, msg) -> {
                if (ok) {
                    // Confirm via CB history: accepted by CBS, then shown by the alert UI.
                    DisplayWatcher.get(app).track(serial, r.messageId, sentAt, -1, stage ->
                            new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                                if (getActivity() != null) show("Confirmed: " + stage);
                            }));
                }
                if (getActivity() == null) return;
                send.setEnabled(true);
                show((ok ? "Delivered to cell broadcast service. " : "Failed: ") + msg);
            });
        }

        private void show(String s) {
            String ts = DateFormat.getTimeInstance(DateFormat.SHORT).format(new Date());
            result.setSummary(ts + "  " + s);
        }
    }
}
