# ChaOS WEA (`ChaOS_Wea`, `com.chaos.wea`)

**System → ChaOS → WEA Alerts.** Lets you raise wireless emergency alerts (WEA/CMAS/ETWS) through the phone's real cell broadcast stack, either from a test menu or from a remote HTTP(S)/WS(S) feed. There's no launcher icon. Built only with `WEA=1` (see `remote/wea.sh`). `WEA_FEED_URL` presets the feed URL (default: `wss://os.chaos.com.co/feeds/wea/ws`, the alert console on the ChaOS host); "Monitor feed" and the per-type switches default off, unless `WEA_FEED_ON=1` (dev builds) makes them all default on. A choice made in Settings always wins. It's a novelty/test feature, not a production alerting system.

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

## Geofencing

An alert can carry `"geo": {"circles":[{"lat","lon","radius_km"}], "polygons":[[[lat,lon],…]], "max_wait_s": 1-255}`. The app appends it to the PDU as Warning Area Coordinates (`Wac.java`, ATIS-0700041 / TS 23.041), so it's the phone's own CellBroadcastService that geofences, as with a real carrier alert: it gets a location fix and shows the alert only inside the area.

- Limits: 10 shapes, 3-100 polygon points, radius 0.1-16383 km (1/64 km steps), coordinates about 5 m precision. `max_wait_s` is how long CBS waits for a fix; omit it for the device default.
- CBS fails open: with no fix in time (or location off), the alert is shown anyway.
- Not for ETWS primary (6-byte PDU, no room for coordinates).
- Acks: an alert held back outside the area never reaches `broadcast`; after max wait + 2 min the phone acks `outside_area`.

## Delivery confirmation ("chaos.ack" v1)

Feed alerts are acknowledged per device, so the alert console can show which phone got and displayed what:

- Scope: acks go only to the configured feed's own origin (its socket, or the same host/port over http(s)) and only while Monitor feed is on. Each queued ack is bound to the feed URL it was made for. Turning the monitor off clears the queue, and changing the URL drops acks made for the old URL.
- Identity: a random per-install UUID (`device_id` in prefs; no hardware ids) plus the phone's Device name, model, app version and build.
- WS feeds: a `hello` text frame right after connect, then one `ack` frame per stage. HTTP polls send `X-Chaos-Device` / `X-Chaos-Device-Name` headers and POST `{"acks":[…]}` to the sibling `…/ack` URL (e.g. `http://h:8765/wea/ack`). Unsent acks (max 200) are kept and retried.
- Stages: `received → delivered` (handed to CellBroadcastService) `→ broadcast` (CBS stored and dispatched it) `→ displayed` (the alert UI showed it). Terminal stages: `duplicate`, `ignored` (type_off), `outside_area` (geofenced), `rejected` (reason), `failed`; `rate_limited` is retried.
- `broadcast`/`displayed` come from CBS's history (`content://cellbroadcasts/history`, matched on our random serial + channel; `message_displayed`). That needs `READ_CELL_BROADCASTS` (pre-granted via `etc/default-permissions-chaos-wea.xml`). Display can be deferred, e.g. during a call, so each send is watched for 30 min. Without the permission, acks stop at `delivered`.
- Test alerts aren't acked to the server, but the Test page shows "Confirmed: broadcast/displayed" the same way.

## Battery

- The process is persistent (`android:persistent`, system app). It starts after the owner unlocks and stays up, with no foreground notification.
- The app is on the Doze power-save allowlist (`/product/etc/sysconfig/chaos-wea.xml`), so the feed keeps network access in Doze.
- **HTTP(S)**: an inexact `setAndAllowWhileIdle` alarm at the chosen interval. Each poll holds a wakelock for ≤60 s and uses ETag/304. Doze may stretch the interval.
- **WS(S)**: one held socket and no wakelock while idle. Incoming frames wake the CPU, and each message is handled under a 30 s wakelock. A 10-min while-idle alarm sends a ping and reconnects if nothing has arrived for 21 min. Reconnects back off from 5 s to 5 min; a new default network retries immediately.
- With the monitor off, nothing is scheduled and no socket is open.

## Permissions / SELinux

- `BIND_CELL_BROADCAST_SERVICE`: a signature permission, granted because the APK is platform-signed and on /product. It is **not** granted to a sideloaded copy (Android denies signature permissions to non-system platform-signed apps).
- `INTERNET`, `ACCESS_NETWORK_STATE`, `WAKE_LOCK`: normal permissions.
- `ACCESS_LOCAL_NETWORK`: the app targets Android 17, which blocks connections to LAN hosts (e.g. a feed at 192.168.x.x) without it; sockets just time out. Pre-granted by the same default-permissions file.
- `READ_CELL_BROADCASTS`: dangerous and hard-restricted. It's pre-granted by `/product/etc/default-permissions/default-permissions-com.chaos.wea.xml`; system apps are exempt from the restriction. It's only used to read CBS history for display confirmation.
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
