#!/usr/bin/env python3
"""Checks and feed file for ./chaos app publish.

  check <apkinfo.json> <app.json>   refuse an APK that must not go out without an OS build
  feed  <apkinfo.json> <device> <base url> <signed.apk> <signed.apk.idsig>
                                    print the update file Flock-You's self-updater reads
"""
import hashlib
import json
import sys
from pathlib import Path

# Requested by the self-updater. Neither is a privileged permission, so an image whose
# allowlist predates them still grants them.
NOT_PRIVILEGED = {
    "android.permission.REQUEST_INSTALL_PACKAGES",
    "android.permission.UPDATE_PACKAGES_WITHOUT_USER_ACTION",
}


def new_permissions(info, conf):
    return sorted(set(info["permissions"]) - set(conf["permissions"]) - NOT_PRIVILEGED)


def problems(info, conf):
    out = []
    if info["package"] != conf["package"]:
        out.append(f"the APK is {info['package']}, not {conf['package']}")
    if info["debuggable"] or info["testOnly"]:
        out.append("the APK is debuggable or testOnly; use a release build")
    if not isinstance(info["versionCode"], int) or info["versionCode"] <= 1 or not info["versionName"]:
        out.append("the APK has no release version (versionCode must be above 1)")
    if "arm64-v8a" not in info["abis"]:
        out.append("the APK has no arm64-v8a libraries")
    return out


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


def object_name(info, apk):
    # The hash keeps a re-signed APK of the same version from replacing the one the live feed names.
    return f"{info['versionCode']}-{sha256(apk)[:12]}.apk"


def feed(info, device, base, apk, idsig):
    name = object_name(info, apk)
    return {
        "package": info["package"],
        "device": device,
        "versionCode": info["versionCode"],
        "versionName": info["versionName"],
        "apk": {"url": base + name, "size": Path(apk).stat().st_size, "sha256": sha256(apk)},
        "idsig": {"url": base + name + ".idsig", "size": Path(idsig).stat().st_size, "sha256": sha256(idsig)},
    }


def main(argv):
    if len(argv) < 2:
        sys.exit(__doc__)
    info = json.loads(Path(argv[1]).read_text())
    if argv[0] == "check":
        conf = json.loads(Path(argv[2]).read_text())
        bad = problems(info, conf)
        if bad:
            sys.exit("error: " + "; ".join(bad))
        for p in new_permissions(info, conf):
            print(p)
    elif argv[0] == "feed":
        print(json.dumps(feed(info, *argv[2:6]), indent=2))
    else:
        sys.exit(__doc__)


if __name__ == "__main__":
    main(sys.argv[1:])
