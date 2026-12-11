package com.chaos.wea;

import android.app.Application;

/**
 * Persistent (android:persistent, system app): the platform starts this process after the
 * owner unlocks and restarts it if it dies. The feed monitor only runs for the owner and stays
 * idle until switched on in Settings.
 */
public class WeaApp extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        if (Prefs.isOwner(this)) FeedMonitor.get(this).start();
    }
}
