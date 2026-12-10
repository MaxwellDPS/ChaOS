#!/usr/bin/env bash
# Keep unfiltered BLE scans from privileged system apps running with the screen off.
#
# Android suspends every BLE scan that has no ScanFilter while the screen is off
# ("Cannot start unfiltered scan in screen-off"), independent of Doze or the power-save
# allowlist. Signals-analysis apps (Flock-You) need to see every advertiser, so filters
# aren't an option. This exempts scans from apps holding NETWORK_SETTINGS, a
# signature|privileged permission only system/allowlisted priv-apps get; ScanClient already
# records it. Ordinary apps are unaffected.
#
# Usage: ble_screenoff.sh <tree>
set -euo pipefail
F=$1/packages/modules/Bluetooth/android/app/src/com/android/bluetooth/le_scan/ScanUtil.kt
[[ -f $F ]] || { echo "ble_screenoff: $F not found (Bluetooth source moved?)" >&2; exit 1; }

OLD='fun requiresScreenOn(client: ScanClient) = !client.isOpportunistic && !client.isFiltered'
NEW='fun requiresScreenOn(client: ScanClient) = !client.isOpportunistic \&\& !client.isFiltered \&\& !client.hasNetworkSettingsPermission // ChaOS: privileged scanners keep running screen-off'

if grep -qF 'ChaOS: privileged scanners keep running screen-off' "$F"; then
  echo "ble_screenoff: already applied"
elif grep -qF "$OLD" "$F"; then
  sed -i "s#^\( *\)${OLD}\$#\1${NEW}#" "$F"
  grep -qF 'ChaOS: privileged scanners keep running screen-off' "$F" \
    || { echo "ble_screenoff: patch did not apply" >&2; exit 1; }
  echo "ble_screenoff: applied"
else
  echo "ble_screenoff: requiresScreenOn() changed upstream; update remote/ble_screenoff.sh" >&2
  grep -n 'fun requiresScreenOn' "$F" >&2 || true
  exit 1
fi
grep -n 'fun requiresScreenOn' "$F"
