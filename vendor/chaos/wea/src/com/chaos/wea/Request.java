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

    int serial() {
        int code = messageCode >= 0 ? messageCode : CbPdu.randomMessageCode();
        return CbPdu.serial(geoScope, code, updateNumber);
    }

    List<byte[]> pdus() {
        if (messageId < 0 || messageId > 0xffff) {
            throw new IllegalArgumentException("message id must be 0-65535");
        }
        int serial = serial();
        if (etwsPrimary) {
            return Collections.singletonList(CbPdu.etwsPrimary(
                    messageId, serial, messageId - 4352, true, true));
        }
        return Collections.singletonList(CbPdu.umts(messageId, serial, body, forceUcs2));
    }

    String describe() {
        return "id=" + messageId + " slot=" + slot + " gs=" + geoScope
                + (etwsPrimary ? " etws-primary" : " chars=" + body.length()
                + (forceUcs2 ? " ucs2" : ""));
    }
}
