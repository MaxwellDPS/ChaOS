#!/usr/bin/env bash
# Let privileged Wi-Fi scanners keep scanning in Doze.
#
# Stock WifiServiceImpl.startScan() refuses every caller while the device is in deep idle
# (it sends a failed-scan broadcast and returns false). WifiScanner single scans are not
# gated by idle, but only accept SCAN_TYPE_LOW_LATENCY from apps without NETWORK_STACK.
#
# This exempts callers holding NETWORK_SETTINGS from the idle refusal, the same holders
# ScanRequestProxy already exempts from scan throttling. On ChaOS that's Settings,
# SystemUI and the platform-signed OEM app (Flock-You), so its WifiManager.startScan()
# path keeps working in deep idle and the WifiScanner path is only a second route.
# Third-party apps can't hold NETWORK_SETTINGS (signature|privileged), so they are unchanged.
#
# Usage: wifi_idle.sh <tree>
set -euo pipefail
F=$1/packages/modules/Wifi/service/java/com/android/server/wifi/WifiServiceImpl.java
[[ -f $F ]] || { echo "wifi_idle: $F not found" >&2; exit 1; }
MARK='ChaOS: NETWORK_SETTINGS holders may scan in device idle'

if grep -qF "$MARK" "$F"; then
  echo "wifi_idle: already applied"; exit 0
fi

python3 - "$F" "$MARK" <<'EOF'
import re, sys
path, mark = sys.argv[1], sys.argv[2]
s = open(path).read()
pat = (r'(mLog\.info\("startScan uid=%"\)\.c\(callingUid\)\.flush\(\);\n'
       r'[ \t]*synchronized \(this\) \{\n)([ \t]*)if \(mInIdleMode\) \{')
new, n = re.subn(pat,
    lambda m: (m.group(1) + m.group(2) + "// " + mark + "\n" + m.group(2)
               + "if (mInIdleMode\n" + m.group(2)
               + "        && !mWifiPermissionsUtil.checkNetworkSettingsPermission(callingUid)) {"),
    s, count=1)
if n != 1:
    sys.exit("wifi_idle: could not patch WifiServiceImpl.startScan; update remote/wifi_idle.sh")
open(path, "w").write(new)
EOF
echo "wifi_idle: patched WifiServiceImpl.startScan"
