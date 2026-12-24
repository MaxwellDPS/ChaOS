#!/usr/bin/env bash
# Let Flock-You install its own updates (./chaos app publish) without an OS build.
#
# GrapheneOS accepts an update of a system app only from its own app store or from adb ("System
# app updates from unknown sources are blocked"), and user builds have no override. This adds one
# exception: com.flockyou installing an update of itself. Everything else still
# applies: same signing key, no older version, fs-verity, and Android's own confirmation rules.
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
old = "            if (!isFirstPartyInstaller && mInstallerUid != Process.SHELL_UID) {\n"
new = f"""            // {mark}. The initiating package name is checked
            // against the caller's uid when the session is created; the uid check here also
            // covers a session that was handed to another installer.
            boolean isChaosSelfUpdate = "com.flockyou".equals(mPackageName)
                    && mPackageName.equals(mInstallSource.mInitiatingPackageName)
                    && UserHandle.getAppId(mInstallerUid) == existingPkgSetting.getAppId();
            if (!isFirstPartyInstaller && !isChaosSelfUpdate
                    && mInstallerUid != Process.SHELL_UID) {{
"""
if s.count(old) != 1 or "import android.os.UserHandle;" not in s:
    sys.exit("app_self_update: PackageInstallerSession changed; update remote/app_self_update.sh")
open(path, "w").write(s.replace(old, new))
EOF
echo "app_self_update: patched PackageInstallerSession"
