# ChaOS earthquake alert feed — payload v1

Settings > System > Developer options > ChaOS > Earthquake Alerts > **Alert feed URL**:

| URL scheme | Transport | Behaviour |
|---|---|---|
| `wss://` / `ws://` | WebSocket | Each **text frame** is a payload. Push, near-real-time, works in Doze (the app is on the power-save allowlist). **Recommended.** Client pings every 30 s; reconnects with 1–60 s backoff and on network change. |
| `https://` / `http://` | HTTP GET poll | Response body is a payload. Polled every *Poll interval* s with exact allow-while-idle alarms. In Doze Android throttles these (roughly one per 9 min), so polling is **not** real-time while the phone sleeps. `ETag` / `If-None-Match` honoured (304 = nothing new). |

Plain `http`/`ws` is allowed for LAN servers, but use TLS or set a shared secret (below): anyone who can
inject a payload can make every phone scream at max volume.

## Body

One alert object, a JSON array of alert objects, or `{"alerts": [ ... ]}`.
Objects whose `type` isn't `chaos.quake.alert` are ignored, so a feed can carry other messages.

```json
{
  "type": "chaos.quake.alert",
  "version": 1,
  "id": "us7000abcd",
  "issued": "2026-12-10T22:15:03Z",
  "expires": "2026-12-10T22:20:03Z",
  "magnitude": 6.1,
  "epicenter": { "lat": 37.7749, "lon": -122.4194 },
  "radius_km": 150,
  "source": "android",
  "test": false
}
```

| Field | Req | Meaning |
|---|---|---|
| `type` | yes | `"chaos.quake.alert"` |
| `version` | no | `1` (default 1; other versions ignored) |
| `id` | yes | Unique event id. Each id alerts **once** (remembered until it expires, at least 1 h), so a poll feed can keep returning the same alert. |
| `magnitude` | yes | Estimated magnitude, shown as "Estimated magnitude 6.1". |
| `issued` | no | ISO-8601 UTC. |
| `expires` | no | ISO-8601 UTC. Default `issued` + 5 min (or receipt + 5 min). Expired alerts are ignored. |
| `epicenter` | no | `{lat, lon}`. Distance is computed **on the phone** from its last known location; location never leaves the device. |
| `distance_km` | no | Server-computed distance; overrides `epicenter`. |
| `radius_km` | no | Only alert phones within this distance. If the distance is unknown (no location, no `distance_km`) the phone alerts anyway: fail-safe. |
| `source` | no | `"android"` (default) → footer "Android Earthquake Alerts System"; `"shakealert"` → "Google alert powered by ShakeAlert®". |
| `test` | no | `true` → title "Test Earthquake"; bypasses the minimum-magnitude setting. |
| `cancel` | no | `true` with an `id` closes that alert if it's on screen. `magnitude` not needed. |

Alerts below *Minimum magnitude* (Settings, default 4.5) are ignored unless `test` is true.
No distance → the distance line is hidden.

## Signed envelope (optional)

If a **shared secret** is set in Settings, unsigned payloads are dropped. Send:

```json
{ "payload": "<the alert JSON above, as a string>", "sig": "<hex HMAC-SHA256(secret, payload string)>" }
```

```sh
P='{"type":"chaos.quake.alert","id":"t1","magnitude":6.1,"test":true}'
SIG=$(printf %s "$P" | openssl dgst -sha256 -hmac "$SECRET" -hex | awk '{print $NF}')
jq -cn --arg p "$P" --arg s "$SIG" '{payload:$p,sig:$s}'
```

Without a secret, a signed envelope is also accepted (the signature isn't checked).

## Test server

`tools/feed-server.py` (stdlib only) serves both transports on one port:

    python3 tools/feed-server.py --port 8765 [--secret S]
    adb reverse tcp:8765 tcp:8765        # phone's localhost:8765 -> this computer
    # feed URL on the phone: ws://127.0.0.1:8765/ws   or   http://127.0.0.1:8765/alerts
    curl 'localhost:8765/send?mag=6.1&lat=37.77&lon=-122.42'   # push one alert
    curl 'localhost:8765/cancel?id=<id>'
