# Earthquake Alerts (ChaOS)

System app `com.chaos.quakealert` (`vendor/chaos/apps/QuakeAlert`, source in
`~/source/android-research/quake-alert`) + Settings pages patched in by `remote/quake_settings.sh`.

Settings > System > Developer options > **ChaOS** > **Earthquake Alerts**
- **Alert feed**: *Use remote alert feed* (off by default), URL (`wss://`/`ws://` push or `https://`/`http://` poll),
  poll interval, minimum magnitude, shared secret (HMAC-SHA256), status
- **Take Action alerts**: *Alerts from remote feed* (off by default), Test alert (full-screen, loud)
- **Be Aware alerts**: *Alerts from remote feed* (off by default), Test alert (notification)

Feed messages: see `PAYLOAD.md` (type `chaos.quake.alert`, v1).

## Settings.Global keys (no sysprops, no SELinux)
| key | written by | meaning |
|---|---|---|
| `chaos_quake_enabled` | Settings | 0/1 connect to the feed (default 0) |
| `chaos_quake_url` | Settings | feed URL |
| `chaos_quake_poll_interval` | Settings | seconds (HTTP only) |
| `chaos_quake_min_magnitude` | Settings | e.g. `4.5` |
| `chaos_quake_feed_take_action` | Settings | 0/1 feed may raise full-screen alerts (default 0) |
| `chaos_quake_feed_be_aware` | Settings | 0/1 feed may post Be Aware notifications (default 0) |
| `chaos_quake_secret_set` | Settings/app | 0/1. The secret itself goes to the app by a broadcast and is stored in its private storage |
| `chaos_quake_status` | app | shown as Status |

## Files
- `java/*.java` -> `packages/apps/Settings/src/com/android/settings/chaos/`
- `res/{xml,values,drawable}/*` -> `packages/apps/Settings/res/...`
- `development_settings.xml` gets a "ChaOS" category at the bottom of Developer options (`android:order=100000`); the System entry older builds added is removed

## Rebuilding the app
    cd ~/source/android-research/quake-alert
    tools/import-gms-assets.sh <gms.apk>        # optional: Google's chime/illustrations (see note)
    ./gradlew assembleRelease
    cd ~/source/ChaOS && ./chaos app add .../app-release.apk --name QuakeAlert --grant-runtime --power-save-allowlist

Note: with the import step, the APK (and so the OS image) contains Google's alert sounds and
illustrations. Without it, the app uses a synthesized WEA tone and simple vector icons.
