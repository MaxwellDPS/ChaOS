package com.chaos.wea;

import android.app.Activity;
import android.app.Fragment;
import android.os.Bundle;
import android.view.MenuItem;
import android.widget.TextView;

/** Settings-styled host: up arrow, touches ignored while obscured, owner-only content. */
abstract class BaseSettingsActivity extends Activity {
    abstract Fragment createFragment();

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (getActionBar() != null) getActionBar().setDisplayHomeAsUpEnabled(true);
        getWindow().getDecorView().setFilterTouchesWhenObscured(true);
        if (!Prefs.isOwner(this)) {
            TextView t = new TextView(this);
            t.setText(R.string.owner_only);
            int pad = Math.round(24 * getResources().getDisplayMetrics().density);
            t.setPadding(pad, pad, pad, pad);
            setContentView(t);
            return;
        }
        if (state == null) {
            getFragmentManager().beginTransaction()
                    .replace(android.R.id.content, createFragment()).commit();
        }
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        if (item.getItemId() == android.R.id.home) {
            finish();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }
}
