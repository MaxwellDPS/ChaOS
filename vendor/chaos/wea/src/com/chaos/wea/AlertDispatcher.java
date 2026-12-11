package com.chaos.wea;

import android.content.Context;
import android.content.SharedPreferences;
import android.telephony.TelephonyManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Collections;
import java.util.Iterator;

/**
 * Last gate before a feed alert reaches CellBroadcastService: de-duplication (id seen in
 * 24 h, so a polled feed fires each alert once), per-type feed switches (all default off), rate limit, slot range. Ids are recorded before sending so a crash
 * mid-send can't cause a repeat.
 */
final class AlertDispatcher {
    static final String TAG = CbsInjector.TAG;
    static final long SEEN_TTL_S = 24 * 3600;
    static final int RATE_MAX = 6;
    static final long RATE_WINDOW_MS = 10 * 60 * 1000;

    private AlertDispatcher() {}

    static synchronized void dispatch(Context ctx, Payload.Result result, String source) {
        AckReporter acks = AckReporter.get(ctx);
        for (String[] rj : result.rejections) {
            Log.w(TAG, source + " rejected: " + rj[1]);
            Prefs.status(ctx, "Rejected: " + rj[1]);
            acks.ack(rj[0], "rejected", rj[1]);
        }
        long now = System.currentTimeMillis();
        SharedPreferences sp = Prefs.get(ctx);
        JSONObject seen = load(sp.getString(Prefs.SEEN_IDS, "{}"));
        prune(seen, now / 1000);
        JSONArray recent = loadArray(sp.getString(Prefs.RECENT_SENDS, "[]"));
        JSONArray kept = new JSONArray();
        for (int i = 0; i < recent.length(); i++) {
            long t = recent.optLong(i);
            if (now - t < RATE_WINDOW_MS) kept.put(t);
        }
        recent = kept;

        int modems = Math.max(1, ctx.getSystemService(TelephonyManager.class).getActiveModemCount());
        for (Payload.Alert a : result.alerts) {
            if (seen.has(a.id)) {
                Log.i(TAG, source + " duplicate id " + a.id);
                acks.ack(a.id, "duplicate", null);
                continue;
            }
            acks.ack(a.id, "received", null);
            if (!Prefs.feedTypeEnabled(ctx, a.cls)) {
                Prefs.status(ctx, "Ignored " + a.id + ": feed alerts of type " + a.cls + " are off");
                markSeen(seen, a);
                acks.ack(a.id, "ignored", "type_off");
                continue;
            }
            if (a.slot < 0 || a.slot >= modems) {
                Prefs.status(ctx, "Rejected " + a.id + ": no SIM slot " + a.slot);
                markSeen(seen, a);
                acks.ack(a.id, "rejected", "no SIM slot " + a.slot);
                continue;
            }
            if (recent.length() >= RATE_MAX) {
                Prefs.status(ctx, "Rate limited: dropped " + a.id);
                Log.w(TAG, "rate limit: dropped " + a.id);
                acks.ack(a.id, "rate_limited", RATE_MAX + " per 10 min");
                continue;   // not marked seen: may be retried if still fresh
            }
            markSeen(seen, a);
            recent.put(now);
            sp.edit().putString(Prefs.SEEN_IDS, seen.toString())
                    .putString(Prefs.RECENT_SENDS, recent.toString()).commit();

            Request r = new Request();
            r.messageId = a.messageId;
            r.body = a.body;
            r.slot = a.slot;
            r.etwsPrimary = a.etwsPrimary;
            r.wac = a.wac;
            final boolean geofenced = a.wac != null;
            final int geoWaitS = a.geoWaitS;
            final String id = a.id;
            final String cls = a.cls;
            try {
                java.util.List<byte[]> pdus = r.pdus();
                final int serial = r.lastSerial;
                final int channel = r.messageId;
                final long sentAt = System.currentTimeMillis();
                CbsInjector.send(ctx, r.slot, pdus, (ok, msg) -> {
                    Log.i(TAG, source + " alert " + id + " (" + cls + "): " + msg);
                    Prefs.status(ctx, (ok ? "Alert " : "Alert FAILED ") + id + " (" + cls + ")"
                            + (ok ? "" : ": " + msg));
                    if (!ok) {
                        acks.ack(id, "failed", msg);
                        return;
                    }
                    acks.ack(id, "delivered", null);
                    DisplayWatcher.get(ctx).track(serial, channel, sentAt,
                            geofenced ? geoWaitS : -1, stage -> acks.ack(id, stage, null));
                });
            } catch (IllegalArgumentException e) {
                Prefs.status(ctx, "Rejected " + id + ": " + e.getMessage());
                acks.ack(id, "rejected", e.getMessage());
            }
        }
        sp.edit().putString(Prefs.SEEN_IDS, seen.toString())
                .putString(Prefs.RECENT_SENDS, recent.toString()).apply();
    }

    private static void markSeen(JSONObject seen, Payload.Alert a) {
        try {
            seen.put(a.id, a.issued);
        } catch (JSONException ignored) {
        }
    }

    private static void prune(JSONObject seen, long nowS) {
        for (Iterator<String> it = seen.keys(); it.hasNext(); ) {
            String k = it.next();
            if (nowS - seen.optLong(k) > SEEN_TTL_S) it.remove();
        }
    }

    private static JSONObject load(String s) {
        try {
            return new JSONObject(s);
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    private static JSONArray loadArray(String s) {
        try {
            return new JSONArray(s);
        } catch (JSONException e) {
            return new JSONArray(Collections.emptyList());
        }
    }
}
