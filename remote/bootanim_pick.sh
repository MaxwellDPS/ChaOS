#!/usr/bin/env bash
# Boot animation choice in Settings > Display > Boot animation.
#
# The build ships /product/media/bootanimation.zip (the default, "decode") and one
# alternative per extra zip, /product/media/bootanimation-<name>.zip (vendor/chaos/chaos.mk).
# Settings writes the choice to persist.chaos.bootanim; bootanimation plays
# bootanimation-<name>.zip when that file exists and falls back to the default otherwise.
#
#  1) frameworks/base/cmds/bootanimation/BootAnimation.cpp: look up the chosen zip first.
#  2) packages/apps/Settings: a ListPreference in Display > Appearance, its controller
#     (vendor/chaos/settings/*.java) and strings.
# SELinux: vendor/chaos/sepolicy/common/chaos_bootanim.te.
#
# Usage: bootanim_pick.sh <tree>
set -euo pipefail
T=$1
HERE=$(cd "$(dirname "$0")/.." && pwd)
MARK='ChaOS: boot animation chosen in Settings'

# 1) bootanimation
F=$T/frameworks/base/cmds/bootanimation/BootAnimation.cpp
[[ -f $F ]] || { echo "bootanim_pick: $F not found" >&2; exit 1; }
if ! grep -qF "$MARK" "$F"; then
  python3 - "$F" "$MARK" <<'EOF'
import sys
path, mark = sys.argv[1], sys.argv[2]
s = open(path).read()
anchor = "    std::vector<std::string> bootFiles;\n    bootFiles.push_back(APEX_BOOTANIMATION_FILE);\n"
if s.count(anchor) != 1:
    sys.exit("bootanim_pick: findBootAnimationFile() anchor not found")
add = f'''    std::vector<std::string> bootFiles;
    // {mark} (persist.chaos.bootanim): bootanimation-<name>.zip,
    // lower-case letters only; a missing file falls through to the default.
    const std::string chaosAnim = android::base::GetProperty("persist.chaos.bootanim", "");
    if (!chaosAnim.empty() && chaosAnim.size() <= 32 &&
            chaosAnim.find_first_not_of("abcdefghijklmnopqrstuvwxyz") == std::string::npos) {{
        bootFiles.push_back(std::string(PRODUCT_BOOTANIMATION_DIR) + "bootanimation-" +
                chaosAnim + ".zip");
    }}
    bootFiles.push_back(APEX_BOOTANIMATION_FILE);
'''
s = s.replace(anchor, add)
open(path, "w").write(s)
EOF
  echo "bootanim_pick: patched BootAnimation.cpp"
else
  echo "bootanim_pick: BootAnimation.cpp already patched"
fi

# 2) Settings
S=$T/packages/apps/Settings
X=$S/res/xml/display_settings.xml
[[ -f $X ]] || { echo "bootanim_pick: $X not found" >&2; exit 1; }
cp "$HERE/vendor/chaos/settings/ChaosBootAnimationPreferenceController.java" \
   "$S/src/com/android/settings/display/"
cp "$HERE/vendor/chaos/settings/strings_chaos.xml" "$S/res/values/strings_chaos.xml"
if ! grep -q 'android:key="chaos_boot_animation"' "$X"; then
  python3 - "$X" <<'EOF'
import sys
path = sys.argv[1]
s = open(path).read()
anchor = '''            settings:controller="com.android.settings.accessibility.TextReadingFragmentForDisplaySettingsController"/>
    </PreferenceCategory>'''
if s.count(anchor) != 1:
    sys.exit("bootanim_pick: Display > Appearance anchor not found")
s = s.replace(anchor, '''            settings:controller="com.android.settings.accessibility.TextReadingFragmentForDisplaySettingsController"/>

        <ListPreference
            android:key="chaos_boot_animation"
            android:title="@string/chaos_boot_animation_title"
            android:dialogTitle="@string/chaos_boot_animation_title"
            android:entries="@array/chaos_boot_animation_entries"
            android:entryValues="@array/chaos_boot_animation_values"
            android:persistent="false"
            settings:controller="com.android.settings.display.ChaosBootAnimationPreferenceController"/>
    </PreferenceCategory>''')
open(path, "w").write(s)
EOF
  echo "bootanim_pick: added Settings > Display > Boot animation"
else
  echo "bootanim_pick: Settings entry already present"
fi
