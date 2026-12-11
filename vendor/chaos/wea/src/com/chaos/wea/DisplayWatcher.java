package com.chaos.wea;

import android.content.Context;
import android.database.ContentObserver;
import android.database.Cursor;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Confirms what happened to an injected broadcast by watching CellBroadcastService's history
 * (content://cellbroadcasts/history, READ_CELL_BROADCASTS, pre-granted by default-permissions):
 * a row with our serial + channel means CBS accepted and dispatched it ("broadcast");
 * message_displayed=1 means the alert UI showed it ("displayed"). Display can be deferred
 * (e.g. during a call), so each send is watched for 30 minutes.
 * Geofenced alerts: CBS keeps them back unless its location fix is inside the area. If there's no
 * history row by max wait + 2 min, we report "outside_area" (or no fix ever came).
 */
final class DisplayWatcher {
    static final String TAG = CbsInjector.TAG;
    static final Uri CB_URI = Uri.parse("content://cellbroadcasts");
    static final Uri HISTORY_URI = Uri.parse("content://cellbroadcasts/history");
    static final long WATCH_MS = 30 * 60_000;
    private static final long[] RECHECK_MS = {1_500, 5_000, 15_000, 60_000, 5 * 60_000};

    interface Listener {
        /** "broadcast" then "displayed", or "outside_area"; called on the watcher thread. */
        void onStage(String stage);
    }

    private static final class Item {
        int serial, channel;
        long sentWallMs, deadline, geoDeadline;
        boolean broadcastSeen;
        Listener listener;
    }

    private static DisplayWatcher sInstance;

    private final Context ctx;
    private final Handler handler;
    private final List<Item> items = new ArrayList<>();
    private boolean observing, disabled;
    private final ContentObserver observer;

    static synchronized DisplayWatcher get(Context c) {
        if (sInstance == null) sInstance = new DisplayWatcher(c.getApplicationContext());
        return sInstance;
    }

    private DisplayWatcher(Context c) {
        ctx = c;
        HandlerThread t = new HandlerThread("wea-display");
        t.start();
        handler = new Handler(t.getLooper());
        observer = new ContentObserver(handler) {
            @Override
            public void onChange(boolean selfChange) {
                check();
            }
        };
    }

    /** Start watching a broadcast we just handed to CBS. */
    /** geoWaitS: CBS location wait for a geofenced alert (255 = device default), -1 if not geofenced. */
    void track(int serial, int channel, long sentWallMs, int geoWaitS, Listener l) {
        if (serial < 0) return;
        handler.post(() -> {
            if (disabled) return;
            Item it = new Item();
            it.serial = serial;
            it.channel = channel;
            it.sentWallMs = sentWallMs;
            it.deadline = SystemClock.elapsedRealtime() + WATCH_MS;
            it.listener = l;
            it.geoDeadline = geoWaitS < 0 ? Long.MAX_VALUE
                    : SystemClock.elapsedRealtime() + (geoWaitS + 120) * 1000L;
            items.add(it);
            if (geoWaitS >= 0) handler.postDelayed(this::check, (geoWaitS + 121) * 1000L);
            if (!observing) {
                try {
                    ctx.getContentResolver().registerContentObserver(CB_URI, true, observer);
                    observing = true;
                } catch (SecurityException e) {
                    Log.w(TAG, "can't observe cell broadcast history: " + e);
                }
            }
            for (long d : RECHECK_MS) handler.postDelayed(this::check, d);
            handler.postDelayed(this::check, WATCH_MS + 1_000);
        });
    }

    private void check() {
        long now = SystemClock.elapsedRealtime();
        for (Iterator<Item> i = items.iterator(); i.hasNext(); ) {
            Item it = i.next();
            int state = query(it);         // -1 error, 0 not there, 1 broadcast, 2 displayed
            if (state < 0) {
                items.clear();
                break;
            }
            if (state >= 1 && !it.broadcastSeen) {
                it.broadcastSeen = true;
                it.listener.onStage("broadcast");
            }
            if (state == 2) {
                it.listener.onStage("displayed");
                i.remove();
            } else if (!it.broadcastSeen && now > it.geoDeadline) {
                it.listener.onStage("outside_area");
                i.remove();
            } else if (now > it.deadline) {
                i.remove();
            }
        }
        if (items.isEmpty() && observing) {
            ctx.getContentResolver().unregisterContentObserver(observer);
            observing = false;
        }
    }

    private int query(Item it) {
        String[] cols = {"message_displayed"};
        String sel = "serial_number=? AND service_category=? AND received_time>=?";
        String[] args = {String.valueOf(it.serial), String.valueOf(it.channel),
                String.valueOf(it.sentWallMs - 10_000)};
        try (Cursor c = ctx.getContentResolver().query(HISTORY_URI, cols, sel, args,
                "received_time DESC")) {
            if (c == null || !c.moveToFirst()) return 0;
            return c.getInt(0) != 0 ? 2 : 1;
        } catch (SecurityException e) {
            Log.w(TAG, "no access to cell broadcast history; display confirmation off: " + e);
            disabled = true;
            return -1;
        } catch (RuntimeException e) {
            Log.w(TAG, "cell broadcast history query failed: " + e);
            return 0;
        }
    }
}
