package com.chaos.wea;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.PowerManager;

/** FeedMonitor's poll / WebSocket-watchdog alarm. Not exported: only our PendingIntent fires it. */
public class AlarmReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (!Prefs.isOwner(context)) return;
        PowerManager.WakeLock wl = context.getSystemService(PowerManager.class)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ChaOS:wea-alarm");
        wl.acquire(60_000);
        PendingResult pending = goAsync();
        FeedMonitor.get(context).onAlarm(() -> {
            if (wl.isHeld()) wl.release();
            pending.finish();
        });
    }
}
