#!/usr/bin/env bash
# Let Flock-You install its own updates (./chaos app publish) without an OS build.
#
# GrapheneOS accepts an update of a system app only from its own app store or from adb ("System
# app updates from unknown sources are blocked"), and user builds have no override. This adds one
# exception: com.flockyou installing an update of itself. The same signing key, no older version,
# fs-verity and user restrictions still apply.
#
# The update must also go through without Android's confirmation screen. That screen reads the APK
# in the package installer app, which SELinux does not let measure fs-verity, so for a system app
# it always ends in "Can't install app". Android skips it only for apps targeting API 35 that the
# user allowed under "Install unknown apps", or with INSTALL_SELF_UPDATES, which an update of a
# system app cannot gain unless the copy in the image requests it.
#
# Usage: app_self_update.sh <tree>
set -euo pipefail
F=$1/frameworks/base/services/core/java/com/android/server/pm/PackageInstallerSession.java
[[ -f $F ]] || { echo "app_self_update: $F not found" >&2; exit 1; }
MARK='ChaOS: an OEM app may update itself'

if grep -qF "$MARK" "$F"; then
  echo "app_self_update: already applied"; exit 0
fi

python3 - "$F" "$MARK" <<'EOF'
import sys
path, mark = sys.argv[1], sys.argv[2]
s = open(path).read()
CHANGED = "app_self_update: PackageInstallerSession changed; update remote/app_self_update.sh"


def patch(old, new):
    global s
    if s.count(old) != 1:
        sys.exit(CHANGED)
    s = s.replace(old, new)


if "import android.os.UserHandle;" not in s:
    sys.exit(CHANGED)

patch("            if (!isFirstPartyInstaller && mInstallerUid != Process.SHELL_UID) {\n",
      f"""            // {mark}. The initiating package name is checked
            // against the caller's uid when the session is created; the uid check here also
            // covers a session that was handed to another installer.
            boolean isChaosSelfUpdate = "com.flockyou".equals(mPackageName)
                    && mPackageName.equals(mInstallSource.mInitiatingPackageName)
                    && UserHandle.getAppId(mInstallerUid) == existingPkgSetting.getAppId();
            if (!isFirstPartyInstaller && !isChaosSelfUpdate
                    && mInstallerUid != Process.SHELL_UID) {{
""")

# computeUserActionRequirement(): after the user restriction check, before "unknown sources".
RESTRICTED = """            // inform the installer to account for device policy use cases
            return USER_ACTION_REQUIRED;
        }
"""
patch(RESTRICTED, RESTRICTED + """
        // ChaOS: no confirmation screen here. The package installer app cannot read an update of
        // a system app, because SELinux denies it the fs-verity measurement.
        if (isSelfUpdate && "com.flockyou".equals(packageName)
                && packageName.equals(mInstallSource.mInitiatingPackageName)) {
            return userActionNotTypicallyNeededResponse;
        }
""")
open(path, "w").write(s)
EOF
echo "app_self_update: patched PackageInstallerSession"
