# ChaOS WEA (`ChaOS_Wea`, `com.chaos.wea`)

**System → ChaOS → WEA Alerts.** Lets you raise wireless emergency alerts (WEA/CMAS/ETWS) through the phone's real cell broadcast stack, either from a test menu or from a remote HTTP(S)/WS(S) feed. There's no launcher icon. Built only with `WEA=1` (see `remote/wea.sh`). `WEA_FEED_URL` presets the feed URL (dev builds: `ws://192.168.0.58:8765/wea/ws`, the alert-console server); "Monitor feed" still defaults off. It's a novelty/test feature, not a production alerting system.

## Settings

```
System
└── ChaOS                         (hub, remote/quake_settings.sh: com.android.settings.chaos.ChaosSettingsFragment)
    └── WEA Alerts                (explicit MAIN intent to com.chaos.wea/.WeaSettingsActivity)
        ├── Monitor feed          switch, default OFF
        ├── Feed URL              http(s)://… (polled JSON) or ws(s)://… (WebSocket); preset by WEA_FEED_URL
        ├── Poll interval         1/5/15/30 min (HTTP(S) only)
        ├── Alert types from feed submenu: one switch per type, all default OFF
        ├── Status / Signing keys / Payload format
        └── Test alerts           submenu: type, message, SIM slot, ETWS primary, UCS2, Send
```

- No Settings tile of its own: the ChaOS hub owns the single "ChaOS" entry. Its "WEA Alerts" row launches `com.chaos.wea/.WeaSettingsActivity` and is hidden when that doesn't resolve (WEA=0 images).
- **Test alerts** sends only when you tap Send and then confirm. The feed switches don't affect it.
- **Feed** alerts are raised only when "Monitor feed" is on *and* that alert type is switched on.
- Everything is limited to the owner user. Secondary users see "Only the device owner…".

## Path

```
Test tap / feed alert ─▶ CbsInjector ──bind (BIND_CELL_BROADCAST_SERVICE)──▶ CellBroadcastService (APEX)
                          raw binder txn: ICellBroadcastService.handleGsmCellBroadcastSms(slot, pdu)
                                                 ▼ parse, dedup, geofence
                          SMS_EMERGENCY_CB_RECEIVED ─▶ CellBroadcastReceiver ─▶ alert UI, tone, history
```

The PDU builder is `CbPdu`: UMTS format, GSM 7-bit or UCS2, up to 15 pages, or an ETWS primary notification. Each send uses a random serial message code, so CellBroadcastService's duplicate filter never swallows it.

## Feed payload

An `http(s)://` URL is polled and must return one alert or `{"alerts":[alert, …]}`. On `ws(s)://`, each text message is the same JSON.

No real certificate is needed: plain `http://`/`ws://` are allowed (`res/xml/network_security_config.xml`), and `https://`/`wss://` trust user-installed CAs too, so a self-signed server works once its CA is installed on the phone (Settings → Security → Encryption & credentials → Install a certificate → CA certificate). Hostnames are still verified for TLS.

```json
{"id":"2026-12-10-001", "class":"extreme", "body":"Text shown in the alert",
 "slot":0, "etws_primary":false, "issued":1765400000, "expires":1765403600}
```

- `class` is one of: `presidential extreme severe amber public_safety rmt exercise state_local_test etws_earthquake etws_tsunami etws_earthquake_tsunami etws_test etws_other`. Required.
- `id` is required. Each id fires once (remembered for 24 h), so a polled feed can keep listing an alert.
- Optional fields:
  - `issued`: rejected if more than 10 min old or more than 5 min in the future.
  - `expires`: rejected once it has passed.
  - `slot`
  - `etws_primary`: ETWS classes only; the phone shows its own wording.
- Rate limit: 6 alerts per 10 min.
- Optional signing: when the build sets `WEA_FEED_PUBKEY`, only `{"v":1,"payload":"<base64url alert JSON>","sig":"<base64url DER ECDSA P-256/SHA-256>"}` envelopes are accepted.

`tools/wea_feed.py alert --class extreme --body "Test"` prints an alert. `keygen` / `sign` handle signed builds.

## Battery

- The process is persistent (`android:persistent`, system app). It starts after the owner unlocks and stays up, with no foreground notification.
- The app is on the Doze power-save allowlist (`/product/etc/sysconfig/chaos-wea.xml`), so the feed keeps network access in Doze.
- **HTTP(S)**: an inexact `setAndAllowWhileIdle` alarm at the chosen interval. Each poll holds a wakelock for ≤60 s and uses ETag/304. Doze may stretch the interval.
- **WS(S)**: one held socket and no wakelock while idle. Incoming frames wake the CPU, and each message is handled under a 30 s wakelock. A 10-min while-idle alarm sends a ping and reconnects if nothing has arrived for 21 min. Reconnects back off from 5 s to 5 min; a new default network retries immediately.
- With the monitor off, nothing is scheduled and no socket is open.

## Permissions / SELinux

- `BIND_CELL_BROADCAST_SERVICE`: a signature permission, granted because the APK is platform-signed and on /product. It is **not** granted to a sideloaded copy (Android denies signature permissions to non-system platform-signed apps).
- `INTERNET`, `ACCESS_NETWORK_STATE`, `WAKE_LOCK`: normal permissions.
- Not privileged, so no privapp-permissions XML is needed.
- SELinux: none needed. The app runs as `platform_app`. Binder to `network_stack` is covered by `binder_call(appdomain, appdomain)`, and `platform_app` is in `net_domain`.

## Components

| component | exported | guard |
|---|---|---|
| WeaSettingsActivity | yes (the ChaOS hub launches it) | `WRITE_SECURE_SETTINGS` (Settings has it) |
| ChaosSettingsActivity | yes (alias) | `WRITE_SECURE_SETTINGS`; forwards to WEA Alerts, no UI |
| WeaTypes/WeaTestActivity | no | |
| AlarmReceiver | no | own PendingIntent only |
| ShellReceiver | yes | `android.permission.DUMP`, and disabled unless built with `WEA_SHELL=1` |

## adb trigger (`WEA_SHELL=1` images)

```sh
adb shell am broadcast -n com.chaos.wea/.ShellReceiver -a com.chaos.wea.SEND \
    --ei id 4371 --es body "Extreme alert test" [--ei slot 0] [--ez etws_primary true]
adb logcat -s ChaOSWea GsmCellBroadcastHandler CellBroadcastAlertService
```

## Notes

- Alerts land in the WEA history like real ones.
- Test/exercise channels (4380, 4381, 4398, ETWS test) display only with "Test alerts" enabled in the phone's Wireless emergency alerts settings. That option appears in testing mode (`*#*#2627#*#*` on userdebug builds).
- CDMA and geo-fencing trigger messages aren't built.
