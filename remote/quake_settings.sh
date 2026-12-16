#!/usr/bin/env bash
# Settings > System > Developer options > ChaOS > Earthquake Alerts (for the com.chaos.quakealert OEM app).
#
#  1) Copies vendor/chaos/settings/quake/java/*.java -> packages/apps/Settings/src/com/android/settings/chaos/
#     and vendor/chaos/settings/quake/res/{xml,values,drawable}/* -> packages/apps/Settings/res/...
#     (all files are chaos_* / *Chaos* names; overwritten on every run so edits here take effect).
#  2) Adds a "ChaOS" category + entry at the bottom of res/xml/development_settings.xml
#     (once; guarded by a marker), and removes the System > ChaOS entry older builds added
#     to res/xml/system_dashboard_fragment.xml.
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
D=$S/res/xml/development_settings.xml
MARK='ChaOS: Settings > System > Developer options > ChaOS'

[[ -d $S/src/com/android/settings ]] || { echo "quake_settings: $S not found" >&2; exit 1; }
[[ -f $X ]] || { echo "quake_settings: $X not found" >&2; exit 1; }
[[ -f $D ]] || { echo "quake_settings: $D not found" >&2; exit 1; }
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

# 2) Developer options > ChaOS entry. Builds before 2026-12-13 put it under System; the
#    tree is reused between builds, so take that one out first.
python3 - "$X" "$D" "$MARK" <<'EOF'
import re, sys
sysx, devx, mark = sys.argv[1], sys.argv[2], sys.argv[3]

old = open(sysx).read()
stripped = re.sub(r'    <!-- ChaOS: Settings > System > ChaOS \(remote/quake_settings\.sh\) -->\n'
                  r'.*?</PreferenceCategory>\n\n', '', old, flags=re.S)
if stripped != old:
    open(sysx, "w").write(stripped)
    print("quake_settings: removed old System > ChaOS entry")
if 'android:key="chaos_settings"' in stripped:
    sys.exit("quake_settings: a System > ChaOS entry is still in " + sysx)

s = open(devx).read()
if mark in s:
    # Builds before 2026-12-16 put it at the top (order -1000); the tree is reused, so move it.
    moved = s.replace('android:key="chaos_category"\n        android:title="@string/chaos_settings_category"\n        android:order="-1000">',
                      'android:key="chaos_category"\n        android:title="@string/chaos_settings_category"\n        android:order="100000">')
    if moved != s:
        open(devx, "w").write(moved)
        print("quake_settings: moved Developer options > ChaOS to the bottom")
    else:
        print("quake_settings: Developer options > ChaOS already present")
    sys.exit(0)
anchor = 'android:key="development_prefs_screen"'
if s.count(anchor) != 1:
    sys.exit("quake_settings: development_prefs_screen not found")
# Right after the root element's opening tag; order 100000 puts it below every stock category.
m = re.search(re.escape(anchor) + r'[^>]*>\n', s)
if not m:
    sys.exit("quake_settings: end of the development_prefs_screen tag not found")
add = f'''
    <!-- {mark} (remote/quake_settings.sh) -->
    <PreferenceCategory
        android:key="chaos_category"
        android:title="@string/chaos_settings_category"
        android:order="100000">

        <Preference
            android:key="chaos_settings"
            android:title="@string/chaos_settings_title"
            android:summary="@string/chaos_settings_summary"
            android:icon="@drawable/ic_chaos_settings"
            android:fragment="com.android.settings.chaos.ChaosSettingsFragment"/>
    </PreferenceCategory>
'''
s = s[:m.end()] + add + s[m.end():]
open(devx, "w").write(s)
print("quake_settings: added Developer options > ChaOS")
EOF
grep -q 'android:key="chaos_settings"' "$D" || { echo "quake_settings: entry missing after patch" >&2; exit 1; }
