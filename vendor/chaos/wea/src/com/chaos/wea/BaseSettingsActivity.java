package com.chaos.wea;

import android.app.Activity;
import android.app.Fragment;
import android.graphics.Insets;
import android.os.Bundle;
import android.view.MenuItem;
import android.view.View;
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
        // The top comes from where the action bar really ends: ?android:actionBarSize can be
        // larger than the bar (112dp vs 56dp on DeviceDefault.Settings), leaving a gap.
        final View content = findViewById(android.R.id.content);
        final View bar = actionBarContainer();
        content.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets b = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            int top = b.top;
            if (bar != null && bar.getVisibility() == View.VISIBLE && bar.getHeight() > 0) {
                top = Math.max(top, bar.getBottom());   // same parent, top 0: includes status bar
            }
            v.setPadding(b.left, top, b.right, b.bottom);
            return insets;
        });
        if (bar != null) {
            bar.addOnLayoutChangeListener((v, l, t, r, btm, ol, ot, or, ob) -> {
                if (btm != ob) content.requestApplyInsets();
            });
        }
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

    /** The decor's action bar container (status bar + bar), or null without an action bar. */
    private View actionBarContainer() {
        if (getActionBar() == null) return null;
        int id = getResources().getIdentifier("action_bar_container", "id", "android");
        return id == 0 ? null : getWindow().getDecorView().findViewById(id);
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
