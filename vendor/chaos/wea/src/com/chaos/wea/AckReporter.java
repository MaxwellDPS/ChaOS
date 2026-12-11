package com.chaos.wea;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;

/**
 * Per-device delivery confirmation ("chaos.ack" v1) for feed alerts.
 *
 * Over a feed WebSocket: a hello right after connect, then one ack text frame per stage.
 * Otherwise (polling, or socket down): POST {"acks":[...]} to the feed's sibling "ack" URL,
 * e.g. ws://h:8765/wea/ws or http://h:8765/wea/alerts -> http://h:8765/wea/ack.
 * Unsent acks are kept (max 200, persisted) and retried on the next connect / poll / ack.
 *
 * Stages: rate_limited, received, delivered, broadcast, displayed (progress, in pipeline
 * order); duplicate, ignored, rejected, failed (terminal). Local test sends are not acked.
 */
final class AckReporter {
    static final String TAG = CbsInjector.TAG;
    static final int MAX_PENDING = 200;

    private static AckReporter sInstance;

    private final Context ctx;
    private final Handler handler;
    private final ArrayDeque<JSONObject> pending = new ArrayDeque<>();
    private volatile WsClient ws;
    private volatile String feedUrl = "";

    static synchronized AckReporter get(Context c) {
        if (sInstance == null) sInstance = new AckReporter(c.getApplicationContext());
        return sInstance;
    }

    private AckReporter(Context c) {
        ctx = c;
        HandlerThread t = new HandlerThread("wea-ack");
        t.start();
        handler = new Handler(t.getLooper());
        try {
            JSONArray saved = new JSONArray(Prefs.get(c).getString(Prefs.ACK_PENDING, "[]"));
            for (int i = 0; i < saved.length(); i++) pending.add(saved.getJSONObject(i));
        } catch (JSONException ignored) {
        }
    }

    /** Feed URL in use ("" when the monitor is off: acks are then dropped). */
    void setFeedUrl(String url) {
        feedUrl = url == null ? "" : url;
        if (feedUrl.isEmpty()) {
            handler.post(() -> {
                pending.clear();
                save();
            });
        }
    }

    void ack(String alertId, String stage, String reason) {
        if (feedUrl.isEmpty() || alertId == null) return;
        JSONObject a = new JSONObject();
        try {
            a.put("type", "ack").put("v", 1).put("app", "wea").put("device", Prefs.deviceId(ctx))
                    .put("id", alertId).put("stage", stage).put("at", System.currentTimeMillis());
            if (reason != null && !reason.isEmpty()) a.put("reason", reason);
        } catch (JSONException e) {
            return;
        }
        Log.i(TAG, "ack " + alertId + " " + stage + (reason == null ? "" : " (" + reason + ")"));
        handler.post(() -> {
            pending.add(a);
            while (pending.size() > MAX_PENDING) pending.removeFirst();
            save();
            flushNow();
        });
    }

    /** Called by FeedMonitor right after a feed socket connects. */
    void attach(WsClient c) {
        ws = c;
        handler.post(() -> {
            try {
                c.sendText(identity("hello").toString());
            } catch (IOException | JSONException e) {
                Log.w(TAG, "hello failed: " + e);
            }
            flushNow();
        });
    }

    void detach(WsClient c) {
        if (ws == c) ws = null;
    }

    /** Retry unsent acks (after a poll). */
    void flush() {
        handler.post(this::flushNow);
    }

    private JSONObject identity(String type) throws JSONException {
        JSONObject o = new JSONObject();
        if (type != null) o.put("type", type);
        o.put("v", 1).put("app", "wea").put("device", Prefs.deviceId(ctx))
                .put("name", Prefs.deviceName(ctx)).put("model", Build.MODEL)
                .put("app_version", appVersion()).put("build", Build.DISPLAY);
        return o;
    }

    private String appVersion() {
        try {
            return ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    private void flushNow() {
        if (pending.isEmpty() || feedUrl.isEmpty()) return;
        WsClient c = ws;
        if (c != null) {
            try {
                while (!pending.isEmpty()) {
                    c.sendText(pending.peekFirst().toString());
                    pending.removeFirst();
                }
            } catch (IOException e) {
                Log.w(TAG, "ack over socket failed: " + e);
            }
            save();
            if (pending.isEmpty()) return;
        }
        postAcks();
    }

    private void postAcks() {
        String url = ackUrl(feedUrl);
        if (url == null) return;
        HttpURLConnection h = null;
        try {
            JSONObject body = identity(null);
            JSONArray acks = new JSONArray();
            for (JSONObject a : pending) acks.put(a);
            body.put("acks", acks);
            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
            h = (HttpURLConnection) new URL(url).openConnection();
            h.setConnectTimeout(15_000);
            h.setReadTimeout(15_000);
            h.setRequestMethod("POST");
            h.setDoOutput(true);
            h.setFixedLengthStreamingMode(bytes.length);
            h.setRequestProperty("Content-Type", "application/json");
            h.setRequestProperty("User-Agent", "ChaOS-WEA/1");
            try (OutputStream o = h.getOutputStream()) {
                o.write(bytes);
            }
            int code = h.getResponseCode();
            if (code / 100 == 2) {
                for (int i = 0; i < acks.length(); i++) pending.pollFirst();
                save();
            } else {
                Log.w(TAG, "ack POST " + url + ": HTTP " + code);
            }
        } catch (IOException | JSONException | RuntimeException e) {
            Log.w(TAG, "ack POST " + url + " failed: " + e);
        } finally {
            if (h != null) h.disconnect();
        }
    }

    private void save() {
        JSONArray a = new JSONArray();
        for (JSONObject o : pending) a.put(o);
        Prefs.get(ctx).edit().putString(Prefs.ACK_PENDING, a.toString()).apply();
    }

    /** Sibling "ack" endpoint of a feed URL, over http(s). */
    static String ackUrl(String feed) {
        try {
            URI u = new URI(feed);
            String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase();
            String http = scheme.equals("wss") || scheme.equals("https") ? "https"
                    : scheme.equals("ws") || scheme.equals("http") ? "http" : null;
            if (http == null || u.getHost() == null) return null;
            String path = u.getRawPath() == null ? "" : u.getRawPath();
            int slash = path.lastIndexOf('/');
            path = (slash >= 0 ? path.substring(0, slash) : "") + "/ack";
            return new URI(http, null, u.getHost(), u.getPort(), null, null, null).toString() + path;
        } catch (Exception e) {
            return null;
        }
    }
}
