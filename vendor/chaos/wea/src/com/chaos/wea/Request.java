package com.chaos.wea;

import java.util.Collections;
import java.util.List;

/** One test broadcast, shared by the UI and the adb trigger. */
final class Request {
    int messageId;
    String body = "";
    int geoScope = CbPdu.GS_CELL_IMMEDIATE;
    int messageCode = -1;          // -1: random, so CBS duplicate detection never eats it
    int updateNumber = 0;
    int slot = 0;
    boolean forceUcs2;
    boolean etwsPrimary;           // ETWS ids only: 6-byte primary notification, no text
    byte[] wac;                    // optional geofence (Warning Area Coordinates), UMTS only
    int lastSerial = -1;           // serial of the last pdus() call, to find it in CB history

    int serial() {
        int code = messageCode >= 0 ? messageCode : CbPdu.randomMessageCode();
        return CbPdu.serial(geoScope, code, updateNumber);
    }

    List<byte[]> pdus() {
        if (messageId < 0 || messageId > 0xffff) {
            throw new IllegalArgumentException("message id must be 0-65535");
        }
        int serial = serial();
        lastSerial = serial;
        if (etwsPrimary) {
            if (wac != null) throw new IllegalArgumentException("geofence needs a text alert, not ETWS primary");
            return Collections.singletonList(CbPdu.etwsPrimary(
                    messageId, serial, messageId - 4352, true, true));
        }
        return Collections.singletonList(CbPdu.umts(messageId, serial, body, forceUcs2, wac));
    }

    String describe() {
        return "id=" + messageId + " slot=" + slot + " gs=" + geoScope
                + (etwsPrimary ? " etws-primary" : " chars=" + body.length()
                + (forceUcs2 ? " ucs2" : "")) + (wac != null ? " geofenced" : "");
    }
}
