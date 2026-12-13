package com.chaos.wea;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/**
 * Compatibility alias for WEA Alerts. The System > Developer options > ChaOS hub launches WeaSettingsActivity
 * directly; this only forwards there.
 */
public class ChaosSettingsActivity extends Activity {
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        startActivity(new Intent(this, WeaSettingsActivity.class));
        finish();
    }
}
