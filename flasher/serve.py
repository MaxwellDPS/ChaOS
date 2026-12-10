#!/usr/bin/env python3
"""Serve the ChaOS web installer on http://127.0.0.1:<port>/ (localhost only).

Finds the newest factory image per device under releases/, checks every partition in it
is one the (patched) fastboot.js flashes, writes releases.json, and serves:
  /                -> flasher/
  /releases/...    -> releases/   (factory zips)
"""
import argparse
import hashlib
import http.server
import json
import re
import sys
import zipfile
from functools import partial
from pathlib import Path

ROOT = Path(__file__).resolve().parent
RELEASES = ROOT.parent / "releases"

# Must match BOOT_CRITICAL_IMAGES + SYSTEM_IMAGES in vendor/fastboot.mjs, plus what it handles specially.
FLASHED = {
    "boot", "dt", "dtbo", "init_boot", "pvmfw", "recovery", "vbmeta_system", "vbmeta_vendor",
    "vbmeta", "vendor_boot", "vendor_kernel_boot",
    "odm", "odm_dlkm", "product", "system_ext", "system", "system_dlkm", "vendor_dlkm", "vendor",
    "super_empty",
}


def inspect(zip_path, device):
    """Return (fingerprint, step_count, problems) for a factory zip."""
    problems = []
    with zipfile.ZipFile(zip_path) as outer:
        names = outer.namelist()
        pkmd = next((n for n in names if n.endswith("avb_pkmd.bin")), None)
        fingerprint = None
        if pkmd:
            h = hashlib.sha256(outer.read(pkmd)).hexdigest().upper()
            fingerprint = ":".join(h[i:i + 2] for i in range(0, len(h), 2))
        else:
            problems.append("no avb_pkmd.bin: the custom verified boot key would not be flashed")
        steps = sum(1 for n in names if re.search(r"(?:^|/)(bootloader|radio)-.+\.img$", n))
        inner = next((n for n in names if re.search(r"image-.+\.zip$", n)), None)
        if not inner:
            problems.append("no image-*.zip inside the factory zip")
            return fingerprint, steps, problems
        with outer.open(inner) as f, zipfile.ZipFile(f) as images:
            inner_names = images.namelist()
            # Newer factory images ship fastboot-info.txt, which is what flash-all.sh /
            # `fastboot update` follows. Images it doesn't flash (Pixel 9's abl, bl1, modem,
            # ...: duplicates of what the bootloader/radio images carry) are skipped by the CLI
            # too, so only an image the CLI *would* flash and we wouldn't is a problem.
            cli_flashes = None
            if "fastboot-info.txt" in inner_names:
                cli_flashes = set()
                for line in images.read("fastboot-info.txt").decode().splitlines():
                    words = line.split()
                    if words[:1] == ["flash"]:
                        cli_flashes.add(next(w for w in words[1:] if not w.startswith("--")))
            for n in inner_names:
                if not n.endswith(".img"):
                    continue
                part = re.sub(r"(-.+)?\.img$", "", Path(n).name)
                if part in FLASHED:
                    steps += 1
                elif cli_flashes is None or part in cli_flashes:
                    problems.append(f"{n}: partition '{part}' would NOT be flashed by the web installer")
            for part in sorted((cli_flashes or set()) - FLASHED):
                if not any(re.sub(r"(-.+)?\.img$", "", Path(n).name) == part for n in inner_names):
                    problems.append(f"fastboot-info.txt flashes '{part}' but the image is missing")
    steps += 2 if pkmd else 1  # avb key + userdata wipe
    return fingerprint, steps, problems


def find_releases():
    found = {}
    for z in RELEASES.glob("*/release-*/*-factory-*.zip"):
        m = re.match(r"(?P<dev>[a-z0-9]+)-factory-(?P<build>\d+)\.zip$", z.name)
        if not m:
            continue
        dev, build = m["dev"], m["build"]
        if dev not in found or build > found[dev]["build"]:
            found[dev] = {"build": build, "path": z}
    return found


class Handler(http.server.SimpleHTTPRequestHandler):
    def translate_path(self, path):
        clean = path.split("?", 1)[0].split("#", 1)[0]
        if clean.startswith("/releases/"):
            rel = Path(clean[len("/releases/"):])
            target = (RELEASES / rel).resolve()
            if RELEASES.resolve() in target.parents:
                return str(target)
            return str(ROOT / "__denied__")
        return super().translate_path(path)

    def end_headers(self):
        self.send_header("Cache-Control", "no-store")
        super().end_headers()

    def log_message(self, fmt, *args):
        line = str(args[0]) if args else ""
        if "/releases/" in line or (fmt.startswith("code") and args):
            sys.stderr.write((fmt % args) + "\n")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=8484)
    ap.add_argument("--check-only", action="store_true")
    ap.add_argument("--releases", type=Path, help="releases dir (default: ../releases)")
    ap.add_argument("--flat", action="store_true",
                    help="releases.json URLs are bare file names (for the host, which serves "
                         "factory zips from the site root next to the OTA files)")
    ap.add_argument("--base-url", default="",
                    help="prefix for factory zip URLs, e.g. a public bucket (implies --flat)")
    a = ap.parse_args()
    global RELEASES
    if a.releases:
        RELEASES = a.releases.resolve()

    devices, bad = {}, False
    for dev, r in sorted(find_releases().items()):
        fp, steps, problems = inspect(r["path"], dev)
        url = a.base_url + r["path"].name if (a.flat or a.base_url) else "releases/" + r["path"].relative_to(RELEASES).as_posix()
        devices[dev] = {"build": r["build"], "url": url, "size": r["path"].stat().st_size,
                        "fingerprint": fp, "steps": steps}
        print(f"{dev}: build {r['build']}, {r['path'].stat().st_size / 1e9:.2f} GB, {steps} flash steps")
        print(f"  verified boot key: {fp}")
        for p in problems:
            bad = True
            print(f"  PROBLEM: {p}")
    if not devices:
        print("no factory images under releases/. Finish a build (./chaos build) first.")
    (ROOT / "releases.json").write_text(json.dumps({"devices": devices}, indent=2))
    if bad:
        sys.exit("refusing to serve: fix the problems above (update FLASHED + vendor/fastboot.mjs lists)")
    if a.check_only:
        return

    srv = http.server.ThreadingHTTPServer(("127.0.0.1", a.port), partial(Handler, directory=str(ROOT)))
    print(f"\nChaOS installer: http://localhost:{a.port}/  (open in Chrome; Ctrl-C to stop)")
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
