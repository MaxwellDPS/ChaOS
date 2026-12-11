package com.chaos.wea;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;


/**
 * Watches the configured feed. Lives in the app's persistent process (owner user only).
 *
 * <ul>
 * <li>http(s):// : polled on an inexact while-idle alarm (Settings interval; in Doze the
 *     platform stretches it). Each poll holds a short wakelock. ETag/304 aware.</li>
 * <li>ws(s):// : one held socket on a worker thread, no wakelock while idle. Incoming
 *     frames wake the CPU; each message is handled under a short wakelock. A 10-minute
 *     while-idle alarm sends a ping and reconnects if nothing was received for two
 *     intervals. Reconnects back off from 5 s to 5 min; a new default network retries now.</li>
 * </ul>
 *
 * The app is in the Doze power-save allowlist (sysconfig) so its network access and alarms
 * keep working in Doze. Off unless the owner enables it in Settings.
 */
final class FeedMonitor implements SharedPreferences.OnSharedPreferenceChangeListener {
    static final String TAG = CbsInjector.TAG;
    static final long WS_PING_MS = 10 * 60 * 1000;
    static final int CONNECT_TIMEOUT_MS = 20_000;
    static final int MAX_FEED_BYTES = 256 * 1024;

    private enum Mode { OFF, POLL, WS }

    private static FeedMonitor sInstance;

    private final Context ctx;
    private final Handler worker;
    private final FeedKeys keys;
    private volatile Mode mode = Mode.OFF;
    private volatile String url = "";
    private volatile int generation;
    private volatile Thread wsThread;
    private volatile WsClient ws;

    static synchronized FeedMonitor get(Context c) {
        if (sInstance == null) sInstance = new FeedMonitor(c.getApplicationContext());
        return sInstance;
    }

    private FeedMonitor(Context c) {
        ctx = c;
        HandlerThread t = new HandlerThread("wea-feed");
        t.start();
        worker = new Handler(t.getLooper());
        keys = new FeedKeys(c.getResources().getStringArray(R.array.feed_public_keys));
    }

    FeedKeys keys() {
        return keys;
    }

    void start() {
        Prefs.get(ctx).registerOnSharedPreferenceChangeListener(this);
        ctx.getSystemService(ConnectivityManager.class).registerDefaultNetworkCallback(
                new ConnectivityManager.NetworkCallback() {
                    @Override
                    public void onAvailable(Network network) {
                        Thread t = wsThread;
                        if (mode == Mode.WS && ws == null && t != null) t.interrupt();  // skip backoff
                    }
                }, worker);
        worker.post(this::reconfigure);
    }

    @Override
    public void onSharedPreferenceChanged(SharedPreferences sp, String key) {
        if (Prefs.FEED_ENABLED.equals(key) || Prefs.FEED_URL.equals(key)
                || Prefs.POLL_MINUTES.equals(key)) {
            worker.post(this::reconfigure);
        }
    }

    /** From AlarmReceiver; the caller holds a wakelock until {@code done} runs. */
    void onAlarm(Runnable done) {
        worker.post(() -> {
            try {
                if (mode == Mode.POLL) {
                    poll();
                    schedule(Prefs.pollMinutes(ctx) * 60_000L);
                } else if (mode == Mode.WS) {
                    watchdog();
                    schedule(WS_PING_MS);
                }
            } finally {
                done.run();
            }
        });
    }

    private void reconfigure() {
        cancelAlarm();
        stopWs();
        mode = Mode.OFF;
        AckReporter acks = AckReporter.get(ctx);
        if (!Prefs.isOwner(ctx)) {
            acks.setFeedUrl("");
            return;
        }
        if (!Prefs.feedEnabled(ctx)) {
            acks.setFeedUrl("");          // monitor off: drop unsent acks, send nothing
            Prefs.status(ctx, "Off");
            return;
        }
        url = Prefs.feedUrl(ctx);
        String scheme;
        try {
            URI u = new URI(url);
            scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase();
            if (u.getHost() == null) throw new IllegalArgumentException();
        } catch (Exception e) {
            acks.setFeedUrl("");
            Prefs.status(ctx, url.isEmpty() ? "No feed URL set" : "Invalid feed URL");
            return;
        }
        acks.setFeedUrl(url);             // acks queued for another URL are dropped
        if (scheme.equals("https") || scheme.equals("http")) {
            mode = Mode.POLL;
            Prefs.status(ctx, "Polling every " + Prefs.pollMinutes(ctx) + " min");
            withWakelock(60_000, this::poll);
            schedule(Prefs.pollMinutes(ctx) * 60_000L);
        } else if (scheme.equals("wss") || scheme.equals("ws")) {
            mode = Mode.WS;
            startWs();
            schedule(WS_PING_MS);
        } else {
            Prefs.status(ctx, "URL must start with http(s):// or ws(s)://");
        }
    }

    // ---- HTTPS polling ----

    private void poll() {
        String u = url;
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(u).openConnection();
            c.setConnectTimeout(CONNECT_TIMEOUT_MS);
            c.setReadTimeout(CONNECT_TIMEOUT_MS);
            c.setUseCaches(false);
            c.setRequestProperty("Accept", "application/json");
            c.setRequestProperty("User-Agent", "ChaOS-WEA/1");
            c.setRequestProperty("X-Chaos-Device", Prefs.deviceId(ctx));
            c.setRequestProperty("X-Chaos-Device-Name", ascii(Prefs.deviceName(ctx)));
            SharedPreferences sp = Prefs.get(ctx);
            String etag = u.equals(sp.getString(Prefs.ETAG_URL, null)) ? sp.getString(Prefs.ETAG, null) : null;
            if (etag != null) c.setRequestProperty("If-None-Match", etag);
            int code = c.getResponseCode();
            if (code == HttpURLConnection.HTTP_NOT_MODIFIED) {
                Prefs.status(ctx, "Polled: no change");
                return;
            }
            if (code != HttpURLConnection.HTTP_OK) throw new IOException("HTTP " + code);
            String body = read(c.getInputStream());
            String newTag = c.getHeaderField("ETag");
            sp.edit().putString(Prefs.ETAG_URL, u).putString(Prefs.ETAG, newTag).apply();
            Payload.Result r = Payload.parse(body, keys, System.currentTimeMillis() / 1000);
            if (r.alerts.isEmpty() && r.rejected.isEmpty()) Prefs.status(ctx, "Polled: no alerts");
            else if (r.rejected.isEmpty()) Prefs.status(ctx, "Polled: " + r.alerts.size() + " alert(s)");
            AlertDispatcher.dispatch(ctx, r, "poll");
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "poll failed", e);
            Prefs.status(ctx, "Poll failed: " + e.getMessage());
        } finally {
            if (c != null) c.disconnect();
            AckReporter.get(ctx).flush();
        }
    }

    /** HTTP header values must be ASCII; keep the name readable. */
    private static String ascii(String s) {
        StringBuilder b = new StringBuilder();
        for (char ch : s.toCharArray()) b.append(ch >= 0x20 && ch < 0x7f ? ch : '?');
        return b.toString();
    }

    private static String read(InputStream in) throws IOException {
        try (InputStream is = in) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = is.read(buf)) != -1; ) {
                b.write(buf, 0, n);
                if (b.size() > MAX_FEED_BYTES) throw new IOException("feed larger than 256 KiB");
            }
            return b.toString(StandardCharsets.UTF_8.name());
        }
    }

    // ---- WebSocket ----

    private void startWs() {
        final int gen = ++generation;
        final String u = url;
        Thread t = new Thread(() -> wsLoop(gen, u), "wea-ws");
        wsThread = t;
        t.start();
    }

    private void wsLoop(int gen, String u) {
        long backoff = 5_000;
        while (gen == generation) {
            WsClient c = null;
            try {
                Prefs.status(ctx, "Connecting");
                c = WsClient.connect(new URI(u), CONNECT_TIMEOUT_MS);
                if (gen != generation) {
                    c.close();
                    return;
                }
                ws = c;
                backoff = 5_000;
                AckReporter.get(ctx).attach(c, u);
                Prefs.status(ctx, "Connected");
                Log.i(TAG, "ws connected");
                c.readLoop(this::onWsMessage);
            } catch (Exception e) {
                if (gen != generation) return;
                Log.w(TAG, "ws: " + e);
                Prefs.status(ctx, "Disconnected: " + e.getMessage() + "; retrying in "
                        + (backoff / 1000) + " s");
            } finally {
                if (c != null) {
                    AckReporter.get(ctx).detach(c);
                    c.close();
                }
                if (ws == c) ws = null;
            }
            if (gen != generation) return;
            try {
                Thread.sleep(backoff);
            } catch (InterruptedException e) {
                // network change or watchdog: retry now
            }
            backoff = Math.min(backoff * 2, 5 * 60_000);
        }
    }

    private void onWsMessage(String text) {
        withWakelock(30_000, () -> AlertDispatcher.dispatch(ctx,
                Payload.parse(text, keys, System.currentTimeMillis() / 1000), "ws"));
    }

    private void watchdog() {
        WsClient c = ws;
        Thread t = wsThread;
        if (c == null) {
            if (t != null) t.interrupt();   // cut the backoff short
            return;
        }
        if (System.currentTimeMillis() - c.lastRxMillis() > 2 * WS_PING_MS + 60_000) {
            Log.w(TAG, "ws stale; reconnecting");
            c.close();   // readLoop throws; wsLoop reconnects
            return;
        }
        try {
            c.ping();
        } catch (IOException e) {
            c.close();
        }
    }

    private void stopWs() {
        generation++;
        WsClient c = ws;
        ws = null;
        if (c != null) c.close();
        Thread t = wsThread;
        wsThread = null;
        if (t != null) t.interrupt();
    }

    // ---- alarms / wakelocks ----

    private PendingIntent alarmIntent() {
        return PendingIntent.getBroadcast(ctx, 0, new Intent(ctx, AlarmReceiver.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private void schedule(long delayMs) {
        ctx.getSystemService(AlarmManager.class).setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + delayMs,
                alarmIntent());
    }

    private void cancelAlarm() {
        ctx.getSystemService(AlarmManager.class).cancel(alarmIntent());
    }

    private void withWakelock(long timeoutMs, Runnable r) {
        PowerManager.WakeLock wl = ctx.getSystemService(PowerManager.class)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ChaOS:wea");
        wl.acquire(timeoutMs);
        try {
            r.run();
        } finally {
            if (wl.isHeld()) wl.release();
        }
    }
}
