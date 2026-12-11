#!/usr/bin/env bash
# Settings > System > ChaOS > Earthquake Alerts (for the com.chaos.quakealert OEM app).
#
#  1) Copies vendor/chaos/settings/quake/java/*.java -> packages/apps/Settings/src/com/android/settings/chaos/
#     and vendor/chaos/settings/quake/res/{xml,values,drawable}/* -> packages/apps/Settings/res/...
#     (all files are chaos_* / *Chaos* names; overwritten on every run so edits here take effect).
#  2) Adds a "ChaOS" category + entry to res/xml/system_dashboard_fragment.xml, right after
#     System updates (once; guarded by a marker).
#
# No Soong module, no SELinux, no system property: configuration lives in Settings.Global
# chaos_quake_* keys, read by the app. Idempotent (the tree is reused between builds).
#
# Usage: quake_settings.sh <tree>
set -euo pipefail
T=$1
HERE=$(cd "$(dirname "$0")/.." && pwd)
SRC=$HERE/vendor/chaos/settings/quake
S=$T/packages/apps/Settings
X=$S/res/xml/system_dashboard_fragment.xml
MARK='ChaOS: Settings > System > ChaOS'

[[ -d $S/src/com/android/settings ]] || { echo "quake_settings: $S not found" >&2; exit 1; }
[[ -f $X ]] || { echo "quake_settings: $X not found" >&2; exit 1; }
[[ -d $SRC/java ]] || { echo "quake_settings: $SRC missing" >&2; exit 1; }

# 1) sources and resources
mkdir -p "$S/src/com/android/settings/chaos"
cp "$SRC"/java/*.java "$S/src/com/android/settings/chaos/"
for d in xml values drawable; do
  for f in "$SRC/res/$d"/*; do
    dst=$S/res/$d/$(basename "$f")
    # never clobber a stock Settings file that happens to share a name
    if [[ -e $dst ]] && ! grep -q 'ChaOS' "$dst"; then
      echo "quake_settings: refusing to overwrite stock $dst" >&2; exit 1
    fi
    cp "$f" "$dst"
  done
done
echo "quake_settings: copied $(ls "$SRC"/java/*.java | wc -l | tr -d ' ') classes and resources"

# 2) System > ChaOS entry
if ! grep -qF "$MARK" "$X"; then
  python3 - "$X" "$MARK" <<'EOF'
import sys
path, mark = sys.argv[1], sys.argv[2]
s = open(path).read()
anchor = '''    <PreferenceCategory
        android:key="languages_input_category"'''
if s.count(anchor) != 1:
    sys.exit("quake_settings: System > languages_input_category anchor not found")
add = f'''    <!-- {mark} (remote/quake_settings.sh) -->
    <PreferenceCategory
        android:key="chaos_category"
        android:title="@string/chaos_settings_category"
        android:order="-395">

        <Preference
            android:key="chaos_settings"
            android:title="@string/chaos_settings_title"
            android:summary="@string/chaos_settings_summary"
            android:icon="@drawable/ic_chaos_settings"
            android:fragment="com.android.settings.chaos.ChaosSettingsFragment"/>
    </PreferenceCategory>

'''
s = s.replace(anchor, add + anchor)
open(path, "w").write(s)
EOF
  echo "quake_settings: added System > ChaOS"
else
  echo "quake_settings: System > ChaOS already present"
fi
grep -q 'android:key="chaos_settings"' "$X" || { echo "quake_settings: entry missing after patch" >&2; exit 1; }
