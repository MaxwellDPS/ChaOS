package com.chaos.wea;

import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * Feed signing keys pinned into the APK at build time (res/values/feed_keys.xml, written by
 * remote/wea.sh from WEA_FEED_PUBKEY). Plain Java so it can be tested off-device.
 */
final class FeedKeys {
    private final List<PublicKey> keys = new ArrayList<>();
    private final List<String> fingerprints = new ArrayList<>();

    FeedKeys(String[] base64Spki) {
        for (String b64 : base64Spki) {
            if (b64 == null || b64.trim().isEmpty()) continue;
            try {
                byte[] spki = Base64.getMimeDecoder().decode(b64.trim());
                PublicKey k = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(spki));
                keys.add(k);
                fingerprints.add(fingerprint(spki));
            } catch (Exception e) {
                // A malformed pinned key is skipped; wea.sh validates them at build time.
            }
        }
    }

    boolean isEmpty() {
        return keys.isEmpty();
    }

    List<String> fingerprints() {
        return fingerprints;
    }

    /** True if any pinned key signed {@code data} (ECDSA P-256, SHA-256, DER signature). */
    boolean verify(byte[] data, byte[] derSig) {
        for (PublicKey k : keys) {
            try {
                Signature s = Signature.getInstance("SHA256withECDSA");
                s.initVerify(k);
                s.update(data);
                if (s.verify(derSig)) return true;
            } catch (Exception ignored) {
                // Malformed signature: try the next key, then fail.
            }
        }
        return false;
    }

    /** First 16 bytes of SHA-256(SPKI), hex, colon-separated pairs. */
    static String fingerprint(byte[] spki) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(spki);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 16; i++) {
            if (i > 0 && i % 2 == 0) sb.append(':');
            sb.append(String.format("%02x", d[i] & 0xff));
        }
        return sb.toString();
    }
}
