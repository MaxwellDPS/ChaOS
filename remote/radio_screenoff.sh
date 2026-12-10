#!/usr/bin/env bash
# Keep cellular modem reporting at full rate with the screen off / in Doze.
#
# Stock DeviceStateMonitor (phone process) tells the modem to stop unsolicited signal
# strength, full network state, physical channel config, link capacity, barring and NR
# reports whenever the screen is off and the phone isn't charging, and slows CellInfo
# requests to the long interval. Apps watching the cellular environment (IMSI-catcher
# detection in Flock-You) then miss changes until the screen comes back on.
#
# This makes DeviceStateMonitor behave as if the screen were on for those decisions.
# It costs some modem power while the screen is off. It is device-wide: the modem reports
# to the phone process, which hands data only to apps that already hold the permissions.
#
# Usage: radio_screenoff.sh <tree>
set -euo pipefail
F=$1/frameworks/opt/telephony/src/java/com/android/internal/telephony/DeviceStateMonitor.java
[[ -f $F ]] || { echo "radio_screenoff: $F not found" >&2; exit 1; }
MARK='ChaOS: full modem reporting with the screen off'

if grep -qF "$MARK" "$F"; then
  echo "radio_screenoff: already applied"; exit 0
fi

python3 - "$F" "$MARK" <<'EOF'
import re, sys
path, mark = sys.argv[1], sys.argv[2]
s = open(path).read()

def sub(pattern, repl, what):
    global s
    new, n = re.subn(pattern, repl, s, count=1, flags=re.S)
    if n != 1:
        sys.exit(f"radio_screenoff: could not patch {what}; update remote/radio_screenoff.sh")
    s = new

# 1. a constant next to the existing always-on signal strength flag
sub(r"(\n(\s*)private boolean mIsAlwaysSignalStrengthReportingEnabled;)",
    r"\1\n\2// " + mark + r"\n\2private static final boolean CHAOS_FULL_REPORTS_SCREEN_OFF = true;",
    "field")
# 2. the common high-power policy (signal strength, LCE, barring, display network type)
sub(r"return \(mIsCharging \|\| mIsScreenOn \|\| mIsAutomotiveProjectionActive\) && mIsRadioOn;",
    "return (mIsCharging || mIsScreenOn || mIsAutomotiveProjectionActive\n"
    "                || CHAOS_FULL_REPORTS_SCREEN_OFF) && mIsRadioOn;",
    "shouldEnableHighPowerConsumptionIndications")
# 3. low-data hint to the modem
sub(r"return \(!mIsCharging && !mIsTetheringOn && !mIsScreenOn\) \|\| !mIsRadioOn;",
    "return (!mIsCharging && !mIsTetheringOn && !mIsScreenOn\n"
    "                && !CHAOS_FULL_REPORTS_SCREEN_OFF) || !mIsRadioOn;",
    "isLowDataExpected")
# 4. CellInfo request rate
sub(r"(public int computeCellInfoMinInterval\(\) \{\n)",
    r"\1        if (CHAOS_FULL_REPORTS_SCREEN_OFF) return CELL_INFO_INTERVAL_SHORT_MS;\n",
    "computeCellInfoMinInterval")
# 5. NR tracking (full network state, dormancy, physical channel config)
sub(r"(private boolean shouldEnableNrTrackingIndications\(\) \{\n)",
    r"\1        if (CHAOS_FULL_REPORTS_SCREEN_OFF) return true;\n",
    "shouldEnableNrTrackingIndications")
open(path, "w").write(s)
EOF
grep -c "CHAOS_FULL_REPORTS_SCREEN_OFF" "$F" | sed 's/^/radio_screenoff: applied (/; s/$/ uses)/'
