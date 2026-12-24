#!/usr/bin/env bash
# Runs on the droplet (as root, inside tmux). Syncs GrapheneOS, applies ChaOS
# branding, builds and signs a release for each device in $DEVICES.
#
# Layout:
#   /build/chaos     scaffold uploaded from your machine (remote/, vendor/, config.env)
#   /build/keys      signing keys, one dir per device (uploaded, or generated here)
#   /build/src       GrapheneOS tree (on the device's cache volume when CACHE_VOLUME is set:
#                    tree + out/ survive the droplet, so the next build is incremental)
#   /build/releases  finished releases, pulled back by ./chaos
#   /build/STATUS    current phase; /build/DONE or /build/FAILED at the end
set -euo pipefail

B=/build
SCAFFOLD=$B/chaos
SRC=$B/src
KEYS=$B/keys
OUT_REL=$B/releases
# shellcheck disable=SC1091
source "$SCAFFOLD/config.env"

rm -f $B/DONE $B/FAILED
mkdir -p "$SRC" "$KEYS" "$OUT_REL"

phase() { echo "$*" > $B/STATUS; echo; echo "===== [$(date -u +%FT%TZ)] $* ====="; }
on_exit() {
  local rc=$?
  if [[ $rc -ne 0 ]]; then
    echo "FAILED (exit $rc) during: $(cat $B/STATUS 2>/dev/null)" | tee $B/FAILED
  fi
}
trap on_exit EXIT

mount_cache_volume() {
  local vol=$CACHE_VOLUME disk i m
  disk=/dev/disk/by-id/scsi-0DO_Volume_$vol
  for i in $(seq 60); do [[ -e $disk ]] && break; sleep 2; done
  [[ -e $disk ]] || { echo "cache volume $vol is not attached ($disk missing)" >&2; exit 1; }
  if mountpoint -q "$SRC"; then echo "cache volume already mounted on $SRC"; return; fi
  # DigitalOcean auto-mounts formatted volumes under /mnt; move it to $SRC.
  for m in $(findmnt -rn -S "$(readlink -f "$disk")" -o TARGET); do umount "$m"; done
  if [[ -d $SRC && -n $(ls -A "$SRC" 2>/dev/null) ]]; then mv "$SRC" "$SRC.image"; fi
  mkdir -p "$SRC"
  mount -o noatime,discard "$disk" "$SRC"
  if [[ ! -d $SRC/.repo && -d $SRC.image/.repo ]]; then
    echo "first use of cache volume $vol: copying the snapshot's source objects onto it"
    cp -a "$SRC.image/." "$SRC/"
  fi
  rm -rf "$SRC.image"
  echo "cache volume $vol on $SRC: $(df -h --output=size,used,avail "$SRC" | tail -1)"
  [[ -f $SRC/out/.chaos_dev ]] && echo "cached build output for: $(cat "$SRC/out/.chaos_dev")"
  return 0
}

if [[ $EUID -eq 0 ]]; then
  phase "host setup"
  [[ -n ${CACHE_VOLUME:-} ]] && mount_cache_volume
  bash "$SCAFFOLD/remote/setup-host.sh"
  # adevtool refuses to run as root, and AOSP builds shouldn't anyway.
  id builder >/dev/null 2>&1 || useradd -m -s /bin/bash builder
  if [[ -n ${CACHE_VOLUME:-} && $(stat -c %U "$SRC") == builder ]]; then
    # A cached tree is already the builder's: skip the slow walk over millions of files.
    chown builder:builder $B; for d in $B/*; do [[ $d == "$SRC" ]] || chown -R builder:builder "$d"; done
    chown -R builder:builder "$SRC/out/.chaos_dev" 2>/dev/null || true
  else
    echo "chown /build to builder (can take a few minutes on a synced tree)"
    chown -R builder:builder $B
  fi
  exec runuser -u builder -- bash "$0" "$@"
fi
# --- from here on: unprivileged builder user ---
git config --global user.name "ChaOS Builder"
git config --global user.email "builder@chaos.invalid"
git config --global color.ui false

disk_gb=$(df -BG --output=size "$SRC" | tail -1 | tr -dc 0-9)
echo "disk for $SRC: ${disk_gb} GiB total, $(df -BG --output=avail "$SRC" | tail -1 | tr -dc 0-9) GiB free"
if (( disk_gb < MIN_DISK_GB )); then
  echo "need a ${MIN_DISK_GB} GiB disk (source ~160 + build output), have ${disk_gb}. Pick a bigger DO_SIZE." >&2
  exit 1
fi

# ---- resolve tags: group devices that share a tag so the tree syncs once per tag ----
declare -A TAG_DEVICES=()
for dev in $DEVICES; do
  if [[ $GOS_TAG == auto ]]; then
    tag=$(curl -fsS "https://releases.grapheneos.org/${dev}-stable" | awk '{print $1}')
  else
    tag=$GOS_TAG
  fi
  [[ $tag =~ ^[0-9]{10}$ ]] || { echo "bad tag '$tag' for $dev" >&2; exit 1; }
  TAG_DEVICES[$tag]+="$dev "
  echo "$dev -> GrapheneOS $tag"
done

# One build number for the whole run so all devices share a release id.
export BUILD_DATETIME=$(date +%s)
export BUILD_NUMBER=$(date -u -d "@$BUILD_DATETIME" +%Y%m%d%H)
export OFFICIAL_BUILD=true
echo "ChaOS build number: $BUILD_NUMBER"

make_keys() {
  local dev=$1 d=$KEYS/$1
  if [[ -f $d/releasekey.pk8 && -f $d/avb.pem ]]; then
    echo "keys: using existing keys for $dev"; return
  fi
  echo "keys: generating NEW keys for $dev (devices flashed with these need them for every future update)"
  mkdir -p "$d"
  (
    cd "$d"
    for k in releasekey platform shared media networkstack bluetooth sdk_sandbox gmscompat_lib nfc; do
      # Empty passphrase: keys are encrypted on your machine instead (see ./chaos).
      printf '\n' | "$SRC/development/tools/make_key" "$k" "/CN=${OS_NAME}/" >/dev/null 2>&1 || true
      [[ -f $k.pk8 && -f $k.x509.pem ]] || { echo "make_key failed for $k" >&2; exit 1; }
    done
    openssl genrsa 4096 2>/dev/null | openssl pkcs8 -topk8 -nocrypt -out avb.pem
    "$SRC/external/avb/avbtool.py" extract_public_key --key avb.pem --output avb_pkmd.bin
    ssh-keygen -q -t ecdsa -b 521 -N '' -f id_ecdsa
  )
  touch "$KEYS/.new"
}

for tag in "${!TAG_DEVICES[@]}"; do
  devs=${TAG_DEVICES[$tag]}

  phase "sync $tag"
  if [[ $(cat "$SRC/.chaos_synced_tag" 2>/dev/null) == "$tag" && ${FORCE_SYNC:-0} != 1 ]]; then
    echo "tree already at $tag; skipping sync (FORCE_SYNC=1 to override)"
  else
    rm -f "$SRC/.chaos_synced_tag" "$SRC"/.chaos_adevtool_*
    bash "$SCAFFOLD/remote/sync.sh" "$SRC" "$tag"
    echo "$tag" > "$SRC/.chaos_synced_tag"
  fi
  cd "$SRC"

  phase "branding $tag"
  rm -rf "$SRC/vendor/chaos"
  cp -a "$SCAFFOLD/vendor/chaos" "$SRC/vendor/chaos"
  # Spaces would split PRODUCT_PRODUCT_PROPERTIES, so the property value uses underscores.
  printf 'CHAOS_OS_NAME := %s\n' "${OS_NAME// /_}" > "$SRC/vendor/chaos/vars.mk"
  echo "OEM apps: $(ls "$SRC/vendor/chaos/apps" 2>/dev/null | grep -vE '\.(bp|mk)$' | tr '\n' ' ')"
  [[ -d $SRC/vendor/chaos/rro ]] && echo "resource overlays: $(cd "$SRC/vendor/chaos/rro" && find . -type f | tr '\n' ' ')"
  bash "$SCAFFOLD/remote/brand.sh" "$SRC" "$OS_NAME" "$UPDATE_URL"
  bash "$SCAFFOLD/remote/ble_screenoff.sh" "$SRC"
  bash "$SCAFFOLD/remote/radio_screenoff.sh" "$SRC"
  bash "$SCAFFOLD/remote/wifi_idle.sh" "$SRC"
  bash "$SCAFFOLD/remote/app_self_update.sh" "$SRC"
  bash "$SCAFFOLD/remote/bootanim_pick.sh" "$SRC"
  bash "$SCAFFOLD/remote/quake_settings.sh" "$SRC"
  bash "$SCAFFOLD/remote/wifimon.sh" "$SRC" "${WIFI_MONITOR:-0}" "${WIFI_MONITOR_SHELL:-0}"
  bash "$SCAFFOLD/remote/wea.sh" "$SRC" "${WEA:-0}" "${WEA_SHELL:-0}" "${WEA_FEED_PUBKEY:-}" "${WEA_FEED_URL:-}" "${WEA_FEED_ON:-0}"

  rm -rf "$SRC/keys"; ln -s "$KEYS" "$SRC/keys"

  phase "adevtool deps $tag"
  export COREPACK_ENABLE_DOWNLOAD_PROMPT=0
  yarn --cwd vendor/adevtool/ install

  for dev in $devs; do
    set +u   # envsetup/lunch are not nounset-clean
    # shellcheck disable=SC1091
    source build/envsetup.sh >/dev/null

    phase "$dev: vendor files"
    if [[ -f .chaos_adevtool_${dev}_$tag ]]; then
      echo "vendor files for $dev @ $tag already generated; skipping"
    else
      if type adevtool >/dev/null 2>&1; then adevtool generate-all -d "$dev"
      else vendor/adevtool/bin/run generate-all -d "$dev"; fi
      touch ".chaos_adevtool_${dev}_$tag"
    fi

    phase "$dev: lunch + overlay"
    lunch "$dev-cur-${BUILD_VARIANT:-user}"
    # Android 17 (soong-only) no longer reports PRODUCT_MAKEFILE; adevtool writes it here.
    pmk=vendor/google_devices/$dev/$dev.mk
    if [[ ! -f $pmk ]]; then
      pmk=$(grep -rlE "^PRODUCT_NAME[[:space:]]*:?=[[:space:]]*${dev}[[:space:]]*$" --include='*.mk' \
              vendor/google_devices device 2>/dev/null | head -1 || true)
    fi
    [[ -n $pmk && -f $pmk ]] || { echo "could not find the product makefile for $dev" >&2; exit 1; }
    line='$(call inherit-product, vendor/chaos/chaos.mk)'
    grep -qF "$line" "$pmk" || printf '\n# ChaOS\n%s\n' "$line" >> "$pmk"
    echo "overlay added to $pmk"
    # OTA snapshot (COW) compression: zstd instead of GrapheneOS's lz4. A sideloaded OTA has to
    # fit its whole COW in super beside the running slot; with lz4 the 2026121605 OTA was 29 MB
    # over and the sideload ended at "Your device is corrupt" (branding/ota_space.py has the
    # numbers). Set it where adevtool sets it; an inherited makefile can't override that.
    vabc=vendor/adevtool/config/mk/google_devices/common/device-common-gs201-plus.mk
    grep -qE '^PRODUCT_VIRTUAL_AB_COMPRESSION_METHOD := (lz4|zstd)$' "$vabc" \
      || { echo "VABC compression setting not found in $vabc" >&2; exit 1; }
    sed -i 's/^PRODUCT_VIRTUAL_AB_COMPRESSION_METHOD := lz4$/PRODUCT_VIRTUAL_AB_COMPRESSION_METHOD := zstd/' "$vabc"
    echo "OTA snapshot compression: $(grep -E '^PRODUCT_VIRTUAL_AB_COMPRESSION_METHOD' "$vabc")"
    # update_engine: let a recovery sideload finish when it had to fall back to overwriting the
    # running slot (COW didn't fit in super). PreparePartitionsForUpdate cancels the snapshot
    # update (state None) and sets recovery_fallback_to_direct_update_, but PostinstallRunnerAction
    # still calls MapAllPartitions -> MapAllSnapshots, which refuses in state None. The install
    # then aborts with ErrorCode::kPostInstallMountError (63) after the running slot is already
    # overwritten: no bootable slot ("Your device is corrupt"). Seen on komodo 2026-12-16.
    ue=system/update_engine/aosp/dynamic_partition_control_android.cc
    if ! grep -q 'ChaOS: recovery fallback' "$ue"; then
      python3 - "$ue" <<'PYEOF'
import sys
p = sys.argv[1]; s = open(p).read()
old = """  if (!target_supports_snapshot_) {
    return true;
  }
  return GetSnapshotManager()->MapAllSnapshots(kMapSnapshotTimeout);"""
new = """  if (!target_supports_snapshot_) {
    return true;
  }
  // ChaOS: recovery fallback to a direct update has no snapshots to map.
  if (recovery_fallback_to_direct_update_) {
    LOG(INFO) << "Recovery fell back to a direct update, no snapshots to map";
    return true;
  }
  return GetSnapshotManager()->MapAllSnapshots(kMapSnapshotTimeout);"""
if s.count(old) != 1:
    sys.exit("update_engine: MapAllPartitions not found as expected in " + p)
open(p, "w").write(s.replace(old, new))
PYEOF
    fi
    grep -q 'ChaOS: recovery fallback' "$ue" || { echo "update_engine fallback patch missing" >&2; exit 1; }
    echo "update_engine: recovery fallback patch in place"
    bash /build/chaos/remote/shannon.sh "$dev" "$SRC" "${SHANNON_DIAG:-0}"
    bash /build/chaos/remote/dmd.sh "$dev" "$SRC" "${DMD:-1}"
    lunch "$dev-cur-${BUILD_VARIANT:-user}"

    phase "$dev: build"
    # Incremental only works for one device per run: two devices' out/ dirs don't fit on 400 GB.
    if [[ ${INCREMENTAL:-0} == 1 && $(wc -w <<<"$DEVICES") -eq 1 && $(cat out/.chaos_dev 2>/dev/null) == "$dev" ]]; then
      echo "incremental build: reusing out/"
    else
      rm -rf out
    fi
    mkdir -p out && echo "$dev" > out/.chaos_dev
    # Fail fast on the ChaOS daemon + SELinux policy before the long build.
    if [[ -f vendor/chaos/wifimon/.enabled ]]; then m selinux_policy chaos_wifimon chaos_wifimon_test; else m selinux_policy; fi
    m target-files-package
    m otatools-package

    # Staged product partition: make-built trees use out/target/product/<dev>/product; Android 17
    # (soong-only) stages it under fsgen's generated product image instead.
    # (An incremental out/ can hold both; use the one that has the staged media.)
    prod=""
    for d in out/soong/.intermediates/build/soong/fsgen/${dev}_generated_product_image/android_common/product \
             out/target/product/$dev/product; do
      [[ -f $d/media/bootanimation.zip ]] && { prod=$d; break; }
    done
    [[ -n $prod ]] || { echo "can't find the staged product partition (with media/bootanimation.zip) for $dev" >&2; exit 1; }
    built_anim=$prod/media/bootanimation.zip
    if ! cmp -s "$built_anim" vendor/chaos/media/bootanimation.zip; then
      echo "built image does not contain the ChaOS boot animation ($built_anim)" >&2; exit 1
    fi
    echo "boot animation verified in $built_anim"
    if [[ -d vendor/chaos/rro/ChaOSFrameworkOverlay ]]; then
      rro=$(find "$prod/overlay" -name 'ChaOSFrameworkOverlay*.apk' 2>/dev/null | head -1)
      [[ -n $rro ]] || { echo "wallpaper overlay ChaOSFrameworkOverlay missing from the product image" >&2; exit 1; }
      echo "wallpaper overlay verified: $rro"
    fi
    if [[ -f vendor/chaos/wallpapers/Android.bp ]]; then
      found=$(find "$prod/app" "$prod/priv-app" -name 'ChaOSWallpapers*.apk' 2>/dev/null | head -1)
      [[ -n $found ]] || { echo "wallpaper collection ChaOSWallpapers missing from the product image" >&2; exit 1; }
      echo "wallpaper collection verified: $found"
    fi
    if [[ -f vendor/chaos/wifimon/.enabled && " komodo caiman comet tokay " == *" $dev "* ]]; then
      [[ -x $prod/bin/chaos_wifimon && -f $prod/etc/init/chaos_wifimon.rc ]] \
        || { echo "chaos_wifimon (WIFI_MONITOR=1) missing from the $dev product image" >&2; exit 1; }
      echo "Wi-Fi monitor service verified: $prod/bin/chaos_wifimon"
    fi
    rro=$(find "$prod/overlay" -name 'ChaOSSettingsProviderOverlay*.apk' 2>/dev/null | head -1)
    [[ -n $rro ]] || { echo "ChaOSSettingsProviderOverlay (auto-rotate default) missing from the product image" >&2; exit 1; }
    for gone in Auditor InfoApp; do
      [[ -z $(find "$prod/app" "$prod/priv-app" -maxdepth 1 -name "$gone" 2>/dev/null) ]] \
        || { echo "$gone is still in the product image; brand.sh should have removed it" >&2; exit 1; }
    done
    echo "auto-rotate overlay verified; Auditor and InfoApp absent"
    for app in vendor/chaos/apps/*/app.json; do
      [[ -f $app ]] || continue
      name=$(basename "$(dirname "$app")")
      found=$(find "$prod/priv-app" "$prod/app" -name "ChaOS_${name}*.apk" 2>/dev/null | head -1)
      [[ -n $found ]] || { echo "OEM app ChaOS_$name missing from the product image" >&2; exit 1; }
      echo "OEM app verified: $found"
    done
    if [[ -f vendor/chaos/wea/.enabled ]]; then
      found=$(find "$prod/app" "$prod/priv-app" -name 'ChaOS_Wea*.apk' 2>/dev/null | head -1)
      [[ -n $found ]] || { echo "ChaOS_Wea missing from the product image" >&2; exit 1; }
      echo "WEA app verified: $found"
    fi

    phase "$dev: sign + release"
    make_keys "$dev"
    # Keys have no passphrase; answer the scripts' passphrase prompts with empty lines.
    script/finalize.sh < <(yes '')
    script/generate-release.sh "$dev" "$BUILD_NUMBER" < <(yes '')
    set -u

    rel=releases/$BUILD_NUMBER/release-$dev-$BUILD_NUMBER
    [[ -d $rel ]] || { echo "expected release dir $rel missing" >&2; ls -R releases | head -50; exit 1; }
    mkdir -p "$OUT_REL/$BUILD_NUMBER"
    cp -a "$rel" "$OUT_REL/$BUILD_NUMBER/"
    # The GrapheneOS release this build is based on: published in releases.json ("gos"), which
    # ./chaos watch compares with GrapheneOS's current stable release.
    echo "$tag" > "$OUT_REL/$BUILD_NUMBER/release-$dev-$BUILD_NUMBER/$dev-gos"
    cp -a releases/$BUILD_NUMBER/*-{stable,beta,testing} "$OUT_REL/$BUILD_NUMBER/" 2>/dev/null || true
    # Summary of the factory zip for the flasher, so ./chaos can publish it without downloading it.
    for fz in "$OUT_REL/$BUILD_NUMBER/release-$dev-$BUILD_NUMBER/$dev-factory-$BUILD_NUMBER.zip"; do
      [[ -f $fz ]] && python3 "$SCAFFOLD/flasher/serve.py" --inspect "$fz" > "$fz.json"
    done
    rm -rf "releases/$BUILD_NUMBER"   # copied to $OUT_REL; keep the (cached) tree small
    echo "$dev done: $(du -sh "$OUT_REL/$BUILD_NUMBER/release-$dev-$BUILD_NUMBER" | cut -f1)"

    if [[ ${INCREMENTAL:-0} == 1 && $(wc -w <<<"$DEVICES") -eq 1 ]]; then
      echo "keeping out/ for the next incremental build"
    else
      rm -rf out   # free disk before the next device
    fi
  done
done

phase "done"
echo "$BUILD_NUMBER" > $B/DONE
