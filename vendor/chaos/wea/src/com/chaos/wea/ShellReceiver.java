package com.chaos.wea;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * adb trigger. The component is disabled unless the image was built with WEA_SHELL=1:
 *
 *   adb shell am broadcast -a com.chaos.wea.SEND -n com.chaos.wea/.ShellReceiver \
 *       --ei id 4370 --es body "Presidential alert test" [--ei slot 0] [--ei gs 0] \
 *       [--ei code 123] [--ei update 0] [--ez ucs2 true] [--ez etws_primary true]
 *
 * Result is the broadcast result code/data (printed by `am broadcast`) and logcat tag
 * ChaOSWea.
 */
public class ShellReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        Request r = new Request();
        r.messageId = intent.getIntExtra("id", -1);
        r.body = intent.getStringExtra("body");
        if (r.body == null) r.body = "Cell broadcast TEST from ChaOS.";
        r.slot = intent.getIntExtra("slot", 0);
        r.geoScope = intent.getIntExtra("gs", CbPdu.GS_CELL_IMMEDIATE) & 0x3;
        r.messageCode = intent.getIntExtra("code", -1);
        r.updateNumber = intent.getIntExtra("update", 0) & 0xf;
        r.forceUcs2 = intent.getBooleanExtra("ucs2", false);
        r.etwsPrimary = intent.getBooleanExtra("etws_primary", false);

        final java.util.List<byte[]> pdus;
        try {
            pdus = r.pdus();
        } catch (IllegalArgumentException e) {
            setResultCode(2);
            setResultData("bad request: " + e.getMessage());
            return;
        }
        Log.i(CbsInjector.TAG, "adb send " + r.describe());
        final PendingResult pending = goAsync();
        CbsInjector.send(context, r.slot, pdus, (ok, msg) -> {
            Log.i(CbsInjector.TAG, (ok ? "OK: " : "FAIL: ") + msg);
            pending.setResultCode(ok ? 0 : 3);
            pending.setResultData(msg);
            pending.finish();
        });
    }
}
