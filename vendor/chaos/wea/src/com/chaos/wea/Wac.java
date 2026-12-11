package com.chaos.wea;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;

/**
 * Warning Area Coordinates (ATIS-0700041 / TS 23.041), appended after the pages of a UMTS CB PDU.
 * CellBroadcastService then geofences on the device: it gets a location fix and only shows the
 * alert inside the area (GsmSmsCbMessage.parseWarningAreaCoordinates).
 *
 * Layout: length (2 bytes, little-endian), then entries, each starting with a 16-bit header
 * type(4) | entry length in bytes incl. header(10) | 0(2), bits MSB-first:
 *   1 max wait time: 8 bits seconds (255 = device default; 0 would turn geofencing off)
 *   2 polygon: n x (lat 22 | lon 22), padded to a byte
 *   3 circle:  lat 22 | lon 22 | radius 20 (km x 64)
 * lat22 = floor((lat + 90) / 180 * 2^22), lon22 = floor((lon + 180) / 360 * 2^22).
 *
 * Feed JSON: "geo": {"circles":[{"lat","lon","radius_km"}], "polygons":[[[lat,lon],...]], "max_wait_s"}
 */
final class Wac {
    static final int MAX_SHAPES = 10;
    static final int MIN_VERTICES = 3, MAX_VERTICES = 100;
    static final double MIN_RADIUS_KM = 0.1, MAX_RADIUS_KM = ((1 << 20) - 1) / 64.0;

    private Wac() {}

    /** Encoded block, or null if geo has no shapes. */
    static byte[] encode(JSONObject geo) throws JSONException {
        if (geo == null) return null;
        JSONArray circles = geo.optJSONArray("circles");
        JSONArray polygons = geo.optJSONArray("polygons");
        int nc = circles == null ? 0 : circles.length(), np = polygons == null ? 0 : polygons.length();
        if (nc + np == 0) return null;
        if (nc + np > MAX_SHAPES) throw new IllegalArgumentException("geo: max " + MAX_SHAPES + " shapes");
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        if (geo.has("max_wait_s")) {
            int w = geo.getInt("max_wait_s");
            if (w < 1 || w > 255) throw new IllegalArgumentException("geo: max_wait_s must be 1-255");
            Bits b = new Bits();
            header(b, 1, 3);
            b.put(w, 8);
            body.write(b.bytes(), 0, 3);
        }
        for (int i = 0; i < nc; i++) {
            JSONObject c = circles.getJSONObject(i);
            double r = c.getDouble("radius_km");
            if (!(r >= MIN_RADIUS_KM && r <= MAX_RADIUS_KM)) {
                throw new IllegalArgumentException("geo: radius_km must be " + MIN_RADIUS_KM + "-" + (int) MAX_RADIUS_KM);
            }
            Bits b = new Bits();
            header(b, 3, 10);
            latLng(b, c.getDouble("lat"), c.getDouble("lon"));
            b.put((int) Math.round(r * 64), 20);
            byte[] e = b.bytes();
            body.write(e, 0, e.length);
        }
        for (int i = 0; i < np; i++) {
            JSONArray pts = polygons.getJSONArray(i);
            int n = pts.length();
            if (n < MIN_VERTICES || n > MAX_VERTICES) {
                throw new IllegalArgumentException("geo: polygon needs " + MIN_VERTICES + "-" + MAX_VERTICES + " points");
            }
            Bits b = new Bits();
            header(b, 2, 2 + (n * 44 + 7) / 8);
            for (int k = 0; k < n; k++) {
                JSONArray p = pts.getJSONArray(k);
                latLng(b, p.getDouble(0), p.getDouble(1));
            }
            byte[] e = b.bytes();
            body.write(e, 0, e.length);
        }
        byte[] data = body.toByteArray();
        byte[] out = new byte[2 + data.length];
        out[0] = (byte) data.length;
        out[1] = (byte) (data.length >> 8);
        System.arraycopy(data, 0, out, 2, data.length);
        return out;
    }

    /** Seconds CBS may wait for a location fix (for the "outside area" timeout); 255 = default. */
    static int maxWait(JSONObject geo) {
        return geo == null ? 255 : geo.optInt("max_wait_s", 255);
    }

    private static void header(Bits b, int type, int len) {
        b.put(type, 4);
        b.put(len, 10);
        b.put(0, 2);
    }

    private static void latLng(Bits b, double lat, double lon) {
        if (!(lat >= -90 && lat <= 90 && lon >= -180 && lon <= 180)) {
            throw new IllegalArgumentException("geo: bad coordinate " + lat + "," + lon);
        }
        b.put(q((lat + 90) / 180), 22);
        b.put(q((lon + 180) / 360), 22);
    }

    private static int q(double frac) {
        return (int) Math.min((1 << 22) - 1, Math.floor(frac * (1 << 22)));
    }

    /** MSB-first bit writer, padded with zeros to a whole byte. */
    private static final class Bits {
        private final ByteArrayOutputStream o = new ByteArrayOutputStream();
        private int cur, n;

        void put(int v, int bits) {
            for (int i = bits - 1; i >= 0; i--) {
                cur = (cur << 1) | ((v >>> i) & 1);
                if (++n == 8) {
                    o.write(cur);
                    cur = 0;
                    n = 0;
                }
            }
        }

        byte[] bytes() {
            if (n > 0) put(0, 8 - n);
            return o.toByteArray();
        }
    }
}
