#!/usr/bin/env bash
# Let privileged system scanners (signals-analysis apps such as Flock-You) run BLE scans
# unthrottled with the screen off and in Doze.
#
# Stock Bluetooth limits every app's LE scans in three ways that Doze/power-save allowlisting
# does not lift:
#   1. scans without a (non-empty) ScanFilter are suspended while the screen is off
#      ("Cannot start unfiltered scan in screen-off")
#   2. scan mode is downgraded (screen off, background, allowance throttling) via
#      ScanClient.updateScanMode
#   3. long-running scans are cut to opportunistic after the scan timeout
# Each is lifted only for clients holding NETWORK_SETTINGS, a signature|privileged
# permission that only system and allowlisted priv-apps get; ScanClient already records it.
# Ordinary apps keep the stock behaviour.
#
# Usage: ble_screenoff.sh <tree>
set -euo pipefail
D=$1/packages/modules/Bluetooth/android/app/src/com/android/bluetooth/le_scan
[[ -f $D/ScanUtil.kt && -f $D/ScanClient.kt ]] || { echo "ble_screenoff: $D sources not found" >&2; exit 1; }

python3 - "$D" <<'EOF'
import re, sys
d = sys.argv[1]
MARK = "ChaOS(ble-v2): privileged scanners"
V1 = ("fun requiresScreenOn(client: ScanClient) = !client.isOpportunistic && !client.isFiltered"
      " && !client.hasNetworkSettingsPermission // ChaOS: privileged scanners keep running screen-off")
V1_ORIG = "fun requiresScreenOn(client: ScanClient) = !client.isOpportunistic && !client.isFiltered"

def patch(name, edits):
    path = f"{d}/{name}"
    s = open(path).read().replace(V1, V1_ORIG)  # undo the first (one-line) version, if present
    if MARK in s:
        print(f"ble_screenoff: {name} already patched"); return
    for what, pattern, repl in edits:
        s, n = re.subn(pattern, repl, s, count=1, flags=re.M)
        if n != 1:
            sys.exit(f"ble_screenoff: could not patch {what} in {name}; update remote/ble_screenoff.sh")
    open(path, "w").write(s)
    print(f"ble_screenoff: patched {name} ({len(edits)} edits)")

patch("ScanUtil.kt", [
    ("requiresScreenOn",
     r"^([ \t]*)fun requiresScreenOn\(client: ScanClient\) = !client\.isOpportunistic && !client\.isFiltered$",
     r"\1// " + MARK + r" keep unfiltered scans running with the screen off\n"
     r"\1fun requiresScreenOn(client: ScanClient) =\n"
     r"\1    !client.isOpportunistic && !client.isFiltered && !client.hasNetworkSettingsPermission"),
    ("isExemptFromScanTimeout",
     r"^([ \t]*)fun isExemptFromScanTimeout\(client: ScanClient\) = client\.isOpportunistic \|\| client\.isFirstMatch$",
     r"\1// " + MARK + r" are not cut to opportunistic after the scan timeout\n"
     r"\1fun isExemptFromScanTimeout(client: ScanClient) =\n"
     r"\1    client.isOpportunistic || client.isFirstMatch || client.hasNetworkSettingsPermission"),
])
patch("ScanClient.kt", [
    ("updateScanMode",
     r"^([ \t]*)fun updateScanMode\(newScanMode: Int\): Boolean \{\n",
     r"\1fun updateScanMode(requested: Int): Boolean {\n"
     r"\1    // " + MARK + r" keep the scan mode they asked for (no screen-off,\n"
     r"\1    // background or allowance downgrade)\n"
     r"\1    val newScanMode = if (hasNetworkSettingsPermission) settings.scanMode else requested\n"),
])
EOF
grep -n "hasNetworkSettingsPermission" "$D/ScanUtil.kt" "$D/ScanClient.kt" | grep -v "val hasNetworkSettingsPermission"
