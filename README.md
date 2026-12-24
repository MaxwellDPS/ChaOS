# ChaOS

A GrapheneOS fork for the **Pixel 9 Pro (`caiman`)** and **Pixel 8 (`shiba`)**, built on a
temporary DigitalOcean droplet that is deleted when the build finishes.

Release 1 changes from stock GrapheneOS:
- "GrapheneOS" renamed to "ChaOS" in user-visible strings (Settings, SystemUI, setup, Updater…)
- Custom boot animation (`vendor/chaos/media/bootanimation.zip`)
- Updater points at `UPDATE_URL`, not GrapheneOS's server
- Signed with your own keys

## Quick start

```sh
./chaos init                 # config.env, installs + auths doctl, makes boot animation
$EDITOR config.env           # set UPDATE_URL, DO_SELF_DESTRUCT_TOKEN, size/region
./chaos sizes                # compare droplet prices
./chaos build                # create → build → sign → download → delete
```

Output goes to `releases/<BUILD_NUMBER>/release-<device>-<BUILD_NUMBER>/` (factory images + full OTA).

## Customize

Each change takes effect on the next `./chaos build` or `./chaos resume`. `./chaos show` lists the current settings.

```sh
./chaos name "ChaOS"                         # OS name; also regenerates the text boot animation
./chaos bootanim                             # generated animation of the OS name
./chaos bootanim --video intro.mp4           # your clip (first --intro seconds play once, rest loops)
./chaos bootanim --zip bootanimation.zip     # ready-made zip (must be stored/uncompressed)
./chaos wallpaper my.png                     # default wallpaper (>= 2856 px long edge); --reset for stock
python3 branding/make_wallpaper.py out.png   # generate a ChaOS-style wallpaper
python3 branding/make_wallpaper_instruments.py orbit out.png  # ChaOS originals: orbit|eye|constellation,
                                             # plus make_wallpaper_waterfall.py and make_wallpaper_attractor.py
python3 branding/make_wallpaper_fields.py hookecho out.png  # hookecho|entropy|tremor|divergence|curve
./chaos wallpapers ~/Downloads/chaos-bgs     # wallpaper collection (categories in branding/wallpapers.tsv)

./chaos app add MyApp.apk                    # privileged + platform-signed (full system permissions)
./chaos app add MyApp.apk --cert presigned   # privileged, keeps dev signature (store updates still work)
./chaos app add MyApp.apk --no-privileged    # plain preinstalled app
./chaos app add MyApp.apk --grant-runtime    # also pre-grant camera/location/BT/... runtime perms
./chaos app add MyApp.apk --power-save-allowlist  # exempt from Doze (always-on scanners)
./chaos app list
./chaos app rm MyApp
```

The wallpaper collection is `vendor/chaos/wallpapers/` (module `ChaOSWallpapers`), a partner
customization package. The wallpaper picker shows each category in `branding/wallpapers.tsv` as a
collection of built-in wallpapers. Photos are resized to 1440 px wide with their EXIF data removed.
Edit the map and rerun `./chaos wallpapers <dir>` to add, move or drop photos. The first category, ChaOS, holds
the originals in `branding/wallpapers-chaos/` (made by the `make_wallpaper_*.py` generators); Hook Echo is the default wallpaper.

Builds also leave out GrapheneOS's Auditor and Info apps (`remote/brand.sh`), and turn auto-rotate
off by default on a new install (`vendor/chaos/rro/ChaOSSettingsProviderOverlay`).

OEM apps go to `/product/priv-app` (or `/product/app`). Every permission the APK requests is
allowlisted in `privapp-permissions-<pkg>.xml`, so a missing allowlist entry can't cause a boot loop.
`vendor/chaos/apps/Android.bp` and `apps.mk` are regenerated from each app's `app.json`, so don't edit them.
Debuggable APKs are refused unless you pass `--allow-debuggable`: a debuggable app holding platform
permissions lets anyone with adb run code with those permissions. Use release builds for real releases.
APKs are gitignored (they're too large for GitHub) and `app.json` is tracked.

### App updates without an OS build

```sh
./chaos app push FlockYou --apk FlockYou-oem.apk                              # one phone, over USB
./chaos app publish FlockYou --devices "komodo shiba" --apk FlockYou-oem.apk  # over the air
```

`app publish` signs the APK with each device's platform key, uploads it to the bucket's public
`apps/` prefix and points `https://$HOST_DOMAIN/apps/<package>/<device>.json` at it. The app must
have a self-updater that reads that file (Flock-You 0.1.58 and later, Settings > App updates), so a phone
with an older version needs one `app push` or OS update first. The OS image must also allow it: GrapheneOS
blocks system-app updates from anything but its own store and adb, so `remote/app_self_update.sh` adds an
exception for Flock-You updating itself. On images built before that, use `app push` or the USB page. It refuses a debuggable APK, a version
older than the live one, and new permissions: a new *privileged* permission needs the allowlist in the
OS image, so that still takes an OS build. New Flock-You releases are published by a GitHub workflow
(docs/auto-release.md, "App updates"). `--dry-run` signs and prints the update files only.

`https://$HOST_DOMAIN/update.html` installs the published version over USB from Chrome or Edge (WebUSB
ADB), so a phone needs no command line for that first update. Nothing is wiped.

### Shannon modem diagnostics (`SHANNON_DIAG=1`)

For signals-analysis apps like Flock-You that read the Samsung Shannon modem's diagnostic stream
(`/dev/umts_dm0`, Pixel 6 and later). Off by default. With it on, `remote/shannon.sh`:

- gives only `/dev/umts_dm0` its own SELinux type, `chaos_shannon_diag_device`. Stock policy shares
  `radio_device` with the modem's control nodes, and AOSP forbids system apps from opening that.
- re-grants the new type to every vendor modem service that had access through `radio_device`,
  generated from the device's own policy so the modem keeps working
- lets platform-signed apps (`platform_app`, `platform_app_36`) open, read and write it (no ioctl).
  Write is needed: the modem only streams after the client writes an SDM start command and its
  item selection.
- changes the node's mode from 0660 to 0666 so the app isn't stopped by Unix permissions (apps run
  under their own uids); SELinux still limits it to the vendor modem services and platform apps

This weakens a deliberate AOSP boundary: any compromised platform-signed app could read raw modem
diagnostics and send commands to the modem's diagnostic interface (start/stop logging, select
items), which can also disturb another diagnostic client such as the vendor `dmd`. `SHANNON_DIAG=0` reverts every change on the next build.

## Iterating

```sh
./chaos build --keep                          # keep the droplet after success
./chaos resume                                # rebuild after a change; skips sync/vendor steps already done
DEVICES=caiman INCREMENTAL=1 ./chaos resume   # one device, recompile only what changed
./chaos teardown                              # stop billing
```

## Faster builds

| Setting | Effect |
|---|---|
| `PARALLEL=1` (default) | With several `DEVICES`, `./chaos build` starts one droplet per device at once (logs in `logs/run-<device>-*.log`), each fetches and deletes itself, then one `./chaos host sync` publishes them all. About 3–4 h for all four instead of 6–7 h. `PARALLEL=0`: one droplet, devices in turn. |
| `DO_SIZES="c-48 c2-48vcpu-96gb c-32"` | Sizes tried in order when DigitalOcean has no capacity for the first. 48 vCPU compiles about a third faster than 32. |
| `CACHE_DEVICES=komodo`, `CACHE_GB=600` | That device gets a volume `chaos-cache-<device>` (~$0.10/GB-month, kept between builds) holding the tree and `out/`. Its next build syncs only what changed and recompiles only what changed. `./chaos cache` lists volumes; `./chaos cache rm <device>` deletes one (the next build is then a full one). |
| `DIRECT_UPLOAD=1` (with `WASABI_BUCKET`) | The droplet uploads factory zips to `factory/` and OTA zips (full and incremental) to `ota/` itself, through one-off presigned URLs made here (it never gets the Wasabi keys). Only metadata and each factory zip's summary (`<zip>.json`, for the flasher) download here. Phones download OTAs straight from the bucket: the host answers `/<device>-ota_update-<build>.zip` with a 302 to `ota/`, so no zip is stored on or sent from a droplet. The bucket policy must allow public `s3:GetObject` on `factory/*` and `ota/*`. |

## How it works

| Where | What |
|---|---|
| `chaos` (local) | Creates an ephemeral ssh key and a droplet tagged `chaos-build`, uploads `remote/` + `vendor/` + config, starts the build in tmux, polls every minute, downloads results, deletes everything |
| `remote/setup-host.sh` | Ubuntu 24.04 packages, Node 24 + corepack (adevtool), `repo` |
| `remote/build.sh` | Picks the latest stable tag for each device, does a shallow `repo sync`, verifies the signed tag, applies branding, runs `adevtool generate-all`, `lunch <dev>-cur-user`, `m target-files-package otatools-package`, `finalize.sh`, `generate-release.sh` |
| `remote/brand.sh` | Renames GrapheneOS to ChaOS in the text of `res/values*/*.xml` only (package names and URLs stay), and sets the Updater URL |
| `vendor/chaos/chaos.mk` | Product overlay appended to each device's `PRODUCT_MAKEFILE`: boot animation + `ro.chaos.*` props |
| `branding/make_bootanimation.py` | Generates the animation, or converts your clip: `./chaos bootanim --video clip.mp4` |

The build fails on purpose, before signing, if the built image doesn't contain the ChaOS boot animation.

## Cost

Default `c-32` (32 vCPU, 64 GiB, 400 GB SSD). Expect about 5–7 h for both devices: sync about 1 h,
vendor extraction about 30 min, then about 1.5–2 h build + sign per device. Run `./chaos sizes` for
live prices. Per-second billing ends once the droplet is **deleted**. A powered-off droplet still
costs money.

Guards:
1. **Attached mode** (default): the droplet is deleted when `./chaos build` exits for any reason:
   success, failure, Ctrl-C, or hitting `MAX_HOURS`. The one exception: if the download fails,
   the droplet is kept so you don't lose your keys.
2. **Deadman switch**: set `DO_SELF_DESTRUCT_TOKEN` to a DO token with custom scopes **droplet:read +
   droplet:delete only**. The droplet then deletes itself after `MAX_HOURS`, even if your laptop
   sleeps. This token is copied to the droplet. Never use a full-access token here.
3. `./chaos status` shows uptime and cost so far. `./chaos nuke` deletes every `chaos-build` droplet
   and key.
4. Nothing persists between builds except the build cache volumes of `CACHE_DEVICES` (see Faster
   builds), which cost ~$0.10/GB-month while they exist. `./chaos status` lists them.

New DO accounts often have a droplet limit too low for 32 vCPU sizes. Ask support to raise it first.

## Signing keys — read this

The first build generates keys on the droplet. They are downloaded encrypted to
`secrets/keys.tar.gz.enc` with your passphrase. Later builds upload them again. **Back up this file
and its passphrase.** Without them, every ChaOS phone needs a bootloader unlock and a wipe before it
can take another update. Set `CHAOS_KEYS_PASSPHRASE` in the environment to skip the prompt.

## Flashing

From the release dir, unzip `<device>-factory-<BUILD>.zip` and follow GrapheneOS's CLI install
flow: unlock the bootloader, run `./flash-all.sh` (it flashes your `avb_custom_key`), then
`fastboot flashing lock`. On boot, the yellow "different OS" screen shows your key fingerprint,
which is expected.

## OTA server

Host these on `UPDATE_URL` (any static server): `<dev>-ota_update-<BUILD>.zip`,
`<dev>-factory-<BUILD>.zip(.sig)` and the `<dev>-stable/beta/testing` metadata files from the
release dir.

## Alert console on the host

`./chaos host alerts` deploys `../android-research/alert-console` (or `ALERTD_SRC`) to the host
droplet as the `chaos-alertd` service on 127.0.0.1:8765, behind nginx and the Cloudflare tunnel:

| Path | What | Cloudflare Access |
|---|---|---|
| `https://os.chaos.com.co/alerts/` | console + admin API | protect |
| `https://os.chaos.com.co/feeds/` | phone feeds only: `{wea,quake}/{ws,alerts,ack}` | bypass |

Phone defaults: `wss://os.chaos.com.co/feeds/wea/ws` (`WEA_FEED_URL`) and
`wss://os.chaos.com.co/feeds/quake/ws` (baked into `QuakeAlert.apk`:
`./gradlew assembleGmsRelease -PquakeDefaultUrl=… -PquakeDefaultOn=true`).

## Wi-Fi monitor mode (WIFI_MONITOR=1, Pixel 9 family)

`vendor/chaos/wifimon` adds `chaos_wifimon`, a small root daemon (NET_ADMIN/NET_RAW only, own
SELinux domain) that puts the bcmdhd4390 chip into monitor mode for platform-signed apps
(Flock-You) over `/dev/socket/chaos_wifi_monitor`: `HELLO 1`, `START channels=... dwell_ms=...
snaplen=...`, then a radiotap pcap stream; `HOP`/`LOCK`/`STOP` while streaming. It also sends
single public action frames on request (`ACTION freq= dst= body=`, ACK reported back), which the
app keeps behind its authorization gate.

`ACTION` rules (enforced by the daemon): body is a public action frame (first byte 0x04, at most
1024 bytes) to a unicast address; one frame per second; only when no capture runs and Wi-Fi is
on; never retried. The frame's source address is the Wi-Fi station interface's current address,
the same randomized address Android uses on that interface (per network when connected). The
daemon refuses (`ERR unavailable station address is not randomized`) rather than send the
factory address. The daemon cannot set a fresh random address per frame without taking Wi-Fi
down. No transmission on the DFS channels 5260-5720 MHz or on 2467-2484 MHz (`ERR badarg`),
whether or not an access point has been heard there. `OK acked=1` means the target ACKed the
frame; `acked=0` means it did not, or the firmware did not send it.

While a capture runs the phone has no Wi-Fi connection. The daemon saves the Wi-Fi state in
`persist.chaos.wifimon.restore` first and puts it back when the client stops, disconnects or
dies, when the daemon restarts, or on the next boot. Data frames are cut to the 802.11 header.
Pixel 8 is left out: its stock firmware has no monitor mode.

The capture covers every BSS on the channel (probe requests included), on stock firmware: the
daemon lifts bcmdhd's ART-BSSID filter through the runtime DHD `op_mode` flag. How that was found,
what did not work, and the firmware/driver notes and tools: [docs/wifi-monitor-mode.md](docs/wifi-monitor-mode.md).

Test from a computer (test images built with `WIFI_MONITOR_SHELL=1` only): `adb exec-out chaos_wifimon_test -t 30 "START channels=2412,2437,2462
dwell_ms=500" > cap.pcap`, then open cap.pcap in Wireshark. Daemon log: `adb logcat -s chaos_wifimon`.

Did a capture run? The daemon keeps a record that outlives logcat, readable on any image:
`adb shell getprop persist.chaos.wifimon.last` gives the last finished session (`start=` and
`end=` in Unix seconds, `frames=`, `dropped=`, `badfcs=`; `ended=crash` if the daemon died
mid-capture) and `persist.chaos.wifimon.active` the session in progress, refreshed 10 seconds in
and then every 30 seconds. Counts and times only. Do not judge a capture by `/proc/net/dev`: bcmdhd
keeps no counters for `wondertap0`, so it reads 0 while frames arrive. A client can ask for the same with `STATS` before `START`.

## WEA alerts (WEA=1)

`vendor/chaos/wea` adds **System → ChaOS → WEA Alerts** (`ChaOS_Wea`, `com.chaos.wea`, no launcher
icon). A **Test alerts** submenu raises WEA/CMAS/ETWS alerts through the phone's real cell broadcast
stack, and an optional **feed monitor** polls an `http(s)://` JSON URL or holds a `ws(s)://` socket and
raises alerts from it. The monitor is off by default, and so is every per-type feed switch.
Novelty/test feature. Platform-signed system app: a sideloaded copy can't get
`BIND_CELL_BROADCAST_SERVICE`, so it only works when built in.

- `WEA=1` builds it in. `WEA_SHELL=1` also enables the adb trigger (test images).
- `WEA_FEED_PUBKEY` (optional): pin feed signing keys (`vendor/chaos/wea/tools/wea_feed.py keygen`);
  the feed then accepts only signed alerts.

Payload format, battery behaviour, permissions: `vendor/chaos/wea/README.md`.

## Known limits (release 1)

- Prebuilt apps (Vanadium, etc.) and the build fingerprint still say GrapheneOS.
- Prebuilt GrapheneOS kernels are used. To build your own, see grapheneos.org/build (`kernel_pixel_6.1`).
- Commands in `remote/build.sh` follow grapheneos.org/build as of Dec 2026. If GrapheneOS
  renames a script, the build fails and the log is saved to `logs/`.
