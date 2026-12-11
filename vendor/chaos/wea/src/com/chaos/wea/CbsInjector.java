package com.chaos.wea;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Handler;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Looper;
import android.os.RemoteException;
import android.util.Log;

import java.util.List;

/**
 * Hands raw PDUs to the CellBroadcastService module through the same binder interface the
 * telephony stack (GsmInboundSmsHandler -> CellBroadcastServiceManager) uses when the modem
 * reports an incoming CB. Everything downstream is the real pipeline: header parsing,
 * duplicate detection, geofencing, ordered broadcast to the CellBroadcastReceiver and to
 * any other registered receivers, and the cellbroadcasts provider.
 */
final class CbsInjector {
    static final String TAG = "ChaOSWea";
    static final String CBS_ACTION = "android.telephony.CellBroadcastService";
    /** android.telephony.ICellBroadcastService (hidden framework AIDL). */
    static final String DESCRIPTOR = "android.telephony.ICellBroadcastService";
    /** First method in the AIDL: oneway handleGsmCellBroadcastSms(int slotId, in byte[] message). */
    static final int TX_HANDLE_GSM = IBinder.FIRST_CALL_TRANSACTION;

    /** Hand-rolled AIDL proxy call, so no hidden API is needed at build or run time. */
    static void handleGsmCellBroadcastSms(IBinder binder, int slot, byte[] pdu)
            throws RemoteException {
        Parcel data = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            data.writeInt(slot);
            data.writeByteArray(pdu);
            binder.transact(TX_HANDLE_GSM, data, null, IBinder.FLAG_ONEWAY);
        } finally {
            data.recycle();
        }
    }

    interface Callback {
        void onResult(boolean ok, String message);
    }

    private CbsInjector() {}

    /** The CellBroadcastService component, preferring the one shipped in the APEX. */
    static ComponentName findService(Context ctx) {
        List<ResolveInfo> list = ctx.getPackageManager().queryIntentServices(
                new Intent(CBS_ACTION), PackageManager.MATCH_SYSTEM_ONLY);
        ComponentName fallback = null;
        for (ResolveInfo ri : list) {
            if (ri.serviceInfo == null) continue;
            ComponentName cn = new ComponentName(ri.serviceInfo.packageName, ri.serviceInfo.name);
            String src = ri.serviceInfo.applicationInfo.sourceDir;
            if (src != null && src.startsWith("/apex/")) return cn;
            if (fallback == null) fallback = cn;
        }
        return fallback;
    }

    /** Bind, deliver every PDU to {@code slot}, unbind. Callback runs on the main thread. */
    static void send(Context ctx, int slot, List<byte[]> pdus, Callback cb) {
        final Context app = ctx.getApplicationContext();
        final Handler main = new Handler(Looper.getMainLooper());
        ComponentName cn = findService(app);
        if (cn == null) {
            main.post(() -> cb.onResult(false, "No CellBroadcastService found"));
            return;
        }
        final boolean[] done = {false};
        ServiceConnection conn = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder binder) {
                String result;
                boolean ok;
                try {
                    for (byte[] pdu : pdus) {
                        Log.i(TAG, "inject slot=" + slot + " pdu=" + CbPdu.hex(pdu));
                        handleGsmCellBroadcastSms(binder, slot, pdu);
                    }
                    ok = true;
                    result = "Delivered " + pdus.size() + " PDU(s) to " + name.flattenToShortString()
                            + " slot " + slot;
                } catch (RemoteException | RuntimeException e) {
                    ok = false;
                    result = "Inject failed: " + e;
                    Log.e(TAG, result, e);
                }
                finish(ok, result);
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {}

            @Override
            public void onBindingDied(ComponentName name) {
                finish(false, "Binding died: " + name.flattenToShortString());
            }

            @Override
            public void onNullBinding(ComponentName name) {
                finish(false, "Null binding from " + name.flattenToShortString());
            }

            private void finish(boolean ok, String msg) {
                main.post(() -> {
                    if (done[0]) return;
                    done[0] = true;
                    // handleGsmCellBroadcastSms is oneway; give the transaction time to land
                    // before dropping our binding (CBS stays up via telephony's own binding).
                    main.postDelayed(() -> {
                        try { app.unbindService(this); } catch (IllegalArgumentException ignored) {}
                    }, 2000);
                    cb.onResult(ok, msg);
                });
            }
        };

        Intent intent = new Intent(CBS_ACTION).setComponent(cn);
        boolean bound;
        try {
            bound = app.bindService(intent, conn, Context.BIND_AUTO_CREATE);
        } catch (SecurityException e) {
            main.post(() -> cb.onResult(false, "Bind refused (is the APK platform-signed?): " + e));
            return;
        }
        if (!bound) {
            main.post(() -> cb.onResult(false, "bindService returned false for " + cn.flattenToShortString()));
            return;
        }
        main.postDelayed(() -> {
            if (done[0]) return;
            done[0] = true;
            try { app.unbindService(conn); } catch (IllegalArgumentException ignored) {}
            cb.onResult(false, "Timed out binding " + cn.flattenToShortString());
        }, 10_000);
    }
}
