package com.chaos.wea;

import android.app.Activity;
import android.app.Fragment;
import android.graphics.Insets;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.MenuItem;
import android.view.WindowInsets;
import android.widget.TextView;

/** Settings-styled host: up arrow, touches ignored while obscured, owner-only content. */
abstract class BaseSettingsActivity extends Activity {
    abstract Fragment createFragment();

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (getActionBar() != null) getActionBar().setDisplayHomeAsUpEnabled(true);
        getWindow().getDecorView().setFilterTouchesWhenObscured(true);
        // targetSdk 35+ is always edge-to-edge: content starts at the top of the screen, under
        // the status bar and the action bar. Pad it below both (and above the nav bar).
        final int actionBar = actionBarHeight();
        findViewById(android.R.id.content).setOnApplyWindowInsetsListener((v, insets) -> {
            Insets b = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(b.left, b.top + actionBar, b.right, b.bottom);
            return insets;
        });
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

    private int actionBarHeight() {
        if (getActionBar() == null || !getActionBar().isShowing()) return 0;
        TypedValue tv = new TypedValue();
        if (!getTheme().resolveAttribute(android.R.attr.actionBarSize, tv, true)) return 0;
        return TypedValue.complexToDimensionPixelSize(tv.data, getResources().getDisplayMetrics());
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
