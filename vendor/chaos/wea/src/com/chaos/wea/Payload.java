package com.chaos.wea;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;

/**
 * Feed payload parsing. Format (also shown in Settings > Payload format):
 *
 * <pre>
 * feed  = item | {"alerts":[item, ...]}
 * item  = alert | envelope
 * alert = {"id":"...", "class":"extreme", "body":"...", "slot":0?, "etws_primary":false?,
 *          "issued":unixSeconds?, "expires":unixSeconds?}
 * envelope = {"v":1, "payload":"&lt;base64url alert JSON&gt;", "sig":"&lt;base64url DER ECDSA P-256/SHA-256&gt;"}
 * </pre>
 *
 * Signing is optional: with no key pinned in the build, plain alerts (and envelopes, unverified)
 * are accepted. With a key pinned (WEA_FEED_PUBKEY), only correctly signed envelopes are.
 * If issued/expires are present they're enforced; ids are de-duplicated by AlertDispatcher so a
 * polled feed fires each alert once.
 */
final class Payload {
    static final long MAX_AGE_S = 10 * 60;
    static final long MAX_SKEW_S = 5 * 60;
    static final int MAX_ENVELOPES = 20;
    static final int MAX_ID = 128;
    static final int MAX_BODY = CbPdu.MAX_PAGES * CbPdu.PAGE_SEPTETS;

    /** A verified, fresh alert. */
    static final class Alert {
        byte[] wac;            // geofence block, null = whole cell
        int geoWaitS = 255;
        String id;
        long issued;
        String cls;
        int messageId;
        String body;
        int slot;
        boolean etwsPrimary;

    }

    static final class Result {
        final List<Alert> alerts = new ArrayList<>();
        final List<String> rejected = new ArrayList<>();
        /** Same rejections as {id or null, reason}, for delivery acks. */
        final List<String[]> rejections = new ArrayList<>();

        void reject(String id, String reason) {
            rejected.add(reason);
            rejections.add(new String[] {id, reason});
        }
    }

    private Payload() {}

    /** Feed classes, in Settings order: {class, label, message id}. */
    static final String[][] CLASSES = {
            {"presidential", "Presidential", "4370"},
            {"extreme", "Extreme threat", "4371"},
            {"severe", "Severe threat", "4374"},
            {"amber", "AMBER", "4379"},
            {"public_safety", "Public safety", "4396"},
            {"rmt", "Required monthly test", "4380"},
            {"exercise", "Exercise", "4381"},
            {"state_local_test", "State/local test", "4398"},
            {"etws_earthquake", "ETWS earthquake", "4352"},
            {"etws_tsunami", "ETWS tsunami", "4353"},
            {"etws_earthquake_tsunami", "ETWS earthquake + tsunami", "4354"},
            {"etws_test", "ETWS test", "4355"},
            {"etws_other", "ETWS other emergency", "4356"},
    };

    /** Message id for a feed class name, or -1. */
    static int messageIdForClass(String cls) {
        for (String[] c : CLASSES) if (c[0].equals(cls)) return Integer.parseInt(c[2]);
        return -1;
    }

    static Result parse(String text, FeedKeys keys, long nowSeconds) {
        Result r = new Result();
        List<JSONObject> envelopes = new ArrayList<>();
        try {
            JSONObject root = new JSONObject(text);
            if (root.has("alerts")) {
                JSONArray a = root.getJSONArray("alerts");
                for (int i = 0; i < a.length() && i < MAX_ENVELOPES; i++) envelopes.add(a.getJSONObject(i));
                if (a.length() > MAX_ENVELOPES) r.reject(null, "feed: only first " + MAX_ENVELOPES + " envelopes read");
            } else {
                envelopes.add(root);
            }
        } catch (JSONException e) {
            r.reject(null, "feed: not JSON (" + e.getMessage() + ")");
            return r;
        }
        for (JSONObject env : envelopes) {
            String[] id = {null};
            try {
                r.alerts.add(verify(env, keys, nowSeconds, id));
            } catch (IllegalArgumentException | JSONException e) {
                r.reject(id[0], e.getMessage());
            }
        }
        return r;
    }

    /** idOut[0] is set as soon as the alert id is known, so rejections can be acked. */
    static Alert verify(JSONObject item, FeedKeys keys, long now, String[] idOut) throws JSONException {
        JSONObject p;
        if (item.has("payload")) {
            byte[] payload = b64(item.getString("payload"), "payload");
            if (!keys.isEmpty()) {
                if (!item.has("sig")) throw new IllegalArgumentException("envelope: no sig");
                byte[] sig = b64(item.getString("sig"), "sig");
                if (!keys.verify(payload, sig)) throw new IllegalArgumentException("envelope: bad signature");
            }
            p = new JSONObject(new String(payload, StandardCharsets.UTF_8));
        } else {
            if (!keys.isEmpty()) throw new IllegalArgumentException("unsigned alert (this build requires signatures)");
            p = item;
        }
        Alert a = new Alert();
        a.id = p.getString("id");
        if (a.id.length() <= MAX_ID) idOut[0] = a.id;
        if (a.id.isEmpty() || a.id.length() > MAX_ID) throw new IllegalArgumentException("alert: bad id");
        a.issued = p.optLong("issued", now);
        if (p.has("issued")) {
            if (a.issued > now + MAX_SKEW_S) throw new IllegalArgumentException(a.id + ": issued in the future");
            if (a.issued < now - MAX_AGE_S) throw new IllegalArgumentException(a.id + ": too old");
        }
        if (p.has("expires") && p.getLong("expires") <= now) {
            throw new IllegalArgumentException(a.id + ": expired");
        }
        a.cls = p.getString("class").toLowerCase(Locale.ROOT);
        a.messageId = messageIdForClass(a.cls);
        if (a.messageId < 0) throw new IllegalArgumentException(a.id + ": unknown class " + a.cls);
        a.etwsPrimary = p.optBoolean("etws_primary", false);
        if (a.etwsPrimary && (a.messageId & 0xfff8) != 0x1100) {
            throw new IllegalArgumentException(a.id + ": etws_primary needs an etws class");
        }
        a.body = p.optString("body", "");
        if (!a.etwsPrimary && a.body.trim().isEmpty()) throw new IllegalArgumentException(a.id + ": empty body");
        if (a.body.length() > MAX_BODY) throw new IllegalArgumentException(a.id + ": body too long");
        a.slot = p.optInt("slot", 0);
        JSONObject geo = p.optJSONObject("geo");
        if (geo != null) {
            if (a.etwsPrimary) throw new IllegalArgumentException(a.id + ": geo needs a text alert");
            try {
                a.wac = Wac.encode(geo);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(a.id + ": " + e.getMessage());
            }
            a.geoWaitS = Wac.maxWait(geo);
        }
        return a;
    }

    private static byte[] b64(String s, String what) {
        try {
            return Base64.getUrlDecoder().decode(s.replace('+', '-').replace('/', '_').replace("=", ""));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("envelope: " + what + " not base64url");
        }
    }
}
