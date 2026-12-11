package com.chaos.wea;

import java.io.ByteArrayOutputStream;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;

/**
 * Builds 3GPP TS 23.041 cell broadcast PDUs in the shapes CellBroadcastService parses
 * (packages/modules/CellBroadcastService SmsCbHeader / GsmSmsCbMessage):
 *
 *  - UMTS format (9.4.2): one PDU carrying up to 15 pages of 82 octets, each followed by a
 *    length octet. Always > 88 bytes, which is how SmsCbHeader tells it from GSM format.
 *  - ETWS primary notification (9.4.1.3): 6-byte GSM-format PDU with no text; the receiver
 *    shows its own localized earthquake/tsunami string.
 */
final class CbPdu {
    private CbPdu() {}

    static final int PAGE_OCTETS = 82;
    static final int PAGE_SEPTETS = 93;        // 82 * 8 / 7
    static final int PAGE_UCS2_CHARS = 41;     // 82 / 2
    static final int MAX_PAGES = 15;

    /** DCS 0x01: GSM 7-bit default alphabet, language English (group 0000). */
    static final int DCS_GSM7_EN = 0x01;
    /** DCS 0x48: general data coding, uncompressed, UCS2, no message class. */
    static final int DCS_UCS2 = 0x48;

    static final int GS_CELL_IMMEDIATE = 0;
    static final int GS_PLMN = 1;
    static final int GS_LOCATION_AREA = 2;
    static final int GS_CELL = 3;

    private static final SecureRandom RNG = new SecureRandom();

    /**
     * Serial number (9.4.1.2.1): GS(2) | message code(10) | update number(4).
     * CellBroadcastService drops duplicates (same serial + message id + location + body within
     * its dup window), so a fresh random message code is used for each send unless pinned.
     */
    static int serial(int geoScope, int messageCode, int updateNumber) {
        return ((geoScope & 0x3) << 14) | ((messageCode & 0x3ff) << 4) | (updateNumber & 0xf);
    }

    static int randomMessageCode() {
        return RNG.nextInt(0x400);
    }

    /** UMTS-format PDU carrying {@code body}. 7-bit if every char fits the GSM alphabet, else UCS2. */
    static byte[] umts(int messageId, int serial, String body, boolean forceUcs2) {
        return umts(messageId, serial, body, forceUcs2, null);
    }

    /** wac: optional Warning Area Coordinates block ({@link Wac}) appended after the pages. */
    static byte[] umts(int messageId, int serial, String body, boolean forceUcs2, byte[] wac) {
        if (body == null) body = "";
        int[] septets = forceUcs2 ? null : Gsm7.encode(body);
        List<byte[]> pages = new ArrayList<>();
        List<Integer> lengths = new ArrayList<>();
        int dcs;
        if (septets != null) {
            dcs = DCS_GSM7_EN;
            int i = 0;
            do {
                int end = Math.min(i + PAGE_SEPTETS, septets.length);
                // Never split an escape sequence across pages.
                if (end < septets.length && end > i && septets[end - 1] == Gsm7.ESC) end--;
                int[] page = new int[PAGE_SEPTETS];
                java.util.Arrays.fill(page, Gsm7.CR);   // receiver strips trailing CRs
                System.arraycopy(septets, i, page, 0, end - i);
                pages.add(Gsm7.pack(page, PAGE_OCTETS));
                lengths.add(PAGE_OCTETS);
                i = end;
            } while (i < septets.length);
        } else {
            dcs = DCS_UCS2;
            int i = 0;
            do {
                int end = Math.min(i + PAGE_UCS2_CHARS, body.length());
                if (end < body.length() && end > i && Character.isHighSurrogate(body.charAt(end - 1))) end--;
                byte[] page = new byte[PAGE_OCTETS];
                int n = 0;
                for (int k = i; k < end; k++) {
                    char c = body.charAt(k);
                    page[n++] = (byte) (c >> 8);
                    page[n++] = (byte) c;
                }
                pages.add(page);
                lengths.add(n);
                i = end;
            } while (i < body.length());
        }
        if (pages.size() > MAX_PAGES) {
            throw new IllegalArgumentException("Body needs " + pages.size() + " pages; max "
                    + MAX_PAGES + " (" + (MAX_PAGES * PAGE_SEPTETS) + " GSM chars or "
                    + (MAX_PAGES * PAGE_UCS2_CHARS) + " UCS2 chars)");
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x01);                          // message type: CBS message
        out.write((messageId >> 8) & 0xff);
        out.write(messageId & 0xff);
        out.write((serial >> 8) & 0xff);
        out.write(serial & 0xff);
        out.write(dcs);
        out.write(pages.size());
        for (int p = 0; p < pages.size(); p++) {
            out.write(pages.get(p), 0, PAGE_OCTETS);
            out.write(lengths.get(p));
        }
        if (wac != null) out.write(wac, 0, wac.length);
        return out.toByteArray();
    }

    /**
     * ETWS primary notification. messageId must be in 0x1100-0x1107 (4352-4359).
     * warningType: 0 earthquake, 1 tsunami, 2 both, 3 test, 4 other.
     */
    static byte[] etwsPrimary(int messageId, int serial, int warningType,
            boolean emergencyUserAlert, boolean popup) {
        if ((messageId & 0xfff8) != 0x1100) {
            throw new IllegalArgumentException("ETWS primary needs message id 4352-4359");
        }
        return new byte[] {
                (byte) (serial >> 8), (byte) serial,
                (byte) (messageId >> 8), (byte) messageId,
                (byte) (((warningType & 0x7f) << 1) | (emergencyUserAlert ? 1 : 0)),
                (byte) (popup ? 0x80 : 0x00),
        };
    }

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format("%02x", x & 0xff));
        return sb.toString();
    }

    /** GSM 03.38 default alphabet + extension table, and septet packing. */
    static final class Gsm7 {
        static final int ESC = 0x1b;
        static final int CR = 0x0d;

        // 128 entries; index = septet value. 0x1b (ESC) is a placeholder never matched.
        private static final String BASIC =
                "@£$¥èéùìòÇ\nØø\rÅå"
              + "Δ_ΦΓΛΩΠΨΣΘΞ￿ÆæßÉ"
              + " !\"#¤%&'()*+,-./"
              + "0123456789:;<=>?"
              + "¡ABCDEFGHIJKLMNO"
              + "PQRSTUVWXYZÄÖÑÜ§"
              + "¿abcdefghijklmno"
              + "pqrstuvwxyzäöñüà";

        private static final String EXT_CHARS = "\f^{}\\[~]|€";
        private static final int[] EXT_CODES = {0x0a, 0x14, 0x28, 0x29, 0x2f, 0x3c, 0x3d, 0x3e, 0x40, 0x65};

        static {
            if (BASIC.length() != 128) throw new AssertionError("GSM table size " + BASIC.length());
        }

        /** Septets for s, or null if any char is outside the default alphabet + extension. */
        static int[] encode(String s) {
            int[] out = new int[s.length() * 2];
            int n = 0;
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                int idx = c == '￿' ? -1 : BASIC.indexOf(c);
                if (idx >= 0) {
                    out[n++] = idx;
                    continue;
                }
                int e = EXT_CHARS.indexOf(c);
                if (e < 0) return null;
                out[n++] = ESC;
                out[n++] = EXT_CODES[e];
            }
            return java.util.Arrays.copyOf(out, n);
        }

        /** Pack septets LSB-first into octets (TS 23.038 6.1.2.1.1). */
        static byte[] pack(int[] septets, int octets) {
            byte[] out = new byte[octets];
            for (int i = 0; i < septets.length; i++) {
                int bit = i * 7;
                int idx = bit >> 3;
                int shift = bit & 7;
                int v = septets[i] & 0x7f;
                if (idx < octets) out[idx] |= (byte) (v << shift);
                if (shift > 1 && idx + 1 < octets) out[idx + 1] |= (byte) (v >> (8 - shift));
            }
            return out;
        }
    }
}
