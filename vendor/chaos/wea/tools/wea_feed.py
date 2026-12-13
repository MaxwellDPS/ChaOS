#!/usr/bin/env python3
"""ChaOS WEA feed helper: build alert JSON for System > Developer options > ChaOS > WEA Alerts feeds.

  wea_feed.py alert --class extreme --body "Test" [--id X] [--slot 0] [--expires-in 3600]
      Print one alert (unsigned builds). Serve it, or {"alerts":[...]}, at an https:// URL,
      or send it as a text message on a wss:// socket.

  wea_feed.py keygen KEY.pem
      New EC P-256 key. Prints the base64 public key for WEA_FEED_PUBKEY (optional signing).
  wea_feed.py pubkey KEY.pem
  wea_feed.py sign KEY.pem --class extreme --body "Test" [...]
      Print a signed envelope (builds with WEA_FEED_PUBKEY accept only these).

Needs the openssl CLI for keygen/pubkey/sign. Classes: see CLASSES below.
"""
import argparse
import base64
import json
import subprocess
import sys
import time
import uuid

CLASSES = ["presidential", "extreme", "severe", "amber", "public_safety", "rmt", "exercise",
           "state_local_test", "etws_earthquake", "etws_tsunami", "etws_earthquake_tsunami",
           "etws_test", "etws_other"]


def b64url(b):
    return base64.urlsafe_b64encode(b).rstrip(b"=").decode()


def build_alert(a):
    now = int(time.time())
    alert = {"id": a.id or str(uuid.uuid4()), "class": a.cls, "body": a.body, "issued": now}
    if a.expires_in:
        alert["expires"] = now + a.expires_in
    if a.slot:
        alert["slot"] = a.slot
    if a.etws_primary:
        alert["etws_primary"] = True
    return alert


def pubkey_b64(key):
    der = subprocess.run(["openssl", "ec", "-in", key, "-pubout", "-outform", "DER"],
                         check=True, capture_output=True).stdout
    return base64.b64encode(der).decode()


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)

    def alert_args(p):
        p.add_argument("--class", dest="cls", required=True, choices=CLASSES)
        p.add_argument("--body", default="")
        p.add_argument("--id")
        p.add_argument("--slot", type=int, default=0)
        p.add_argument("--expires-in", type=int, default=0, help="seconds")
        p.add_argument("--etws-primary", action="store_true")

    alert_args(sub.add_parser("alert"))
    sub.add_parser("keygen").add_argument("key")
    sub.add_parser("pubkey").add_argument("key")
    s = sub.add_parser("sign")
    s.add_argument("key")
    alert_args(s)
    a = ap.parse_args()

    if a.cmd == "alert":
        print(json.dumps(build_alert(a)))
    elif a.cmd == "keygen":
        subprocess.run(["openssl", "ecparam", "-name", "prime256v1", "-genkey", "-noout", "-out", a.key],
                       check=True)
        print(pubkey_b64(a.key))
    elif a.cmd == "pubkey":
        print(pubkey_b64(a.key))
    elif a.cmd == "sign":
        payload = json.dumps(build_alert(a), separators=(",", ":")).encode()
        sig = subprocess.run(["openssl", "dgst", "-sha256", "-sign", a.key], input=payload,
                             check=True, capture_output=True).stdout
        print(json.dumps({"v": 1, "payload": b64url(payload), "sig": b64url(sig)}))
    return 0


if __name__ == "__main__":
    sys.exit(main())
