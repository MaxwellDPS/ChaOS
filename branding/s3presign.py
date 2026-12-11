#!/usr/bin/env python3
"""Print a presigned S3 URL (AWS Signature V4, query-string auth) for one object.

Used by ./chaos so a build droplet can upload its release zips straight to Wasabi with a
one-off PUT URL per file, without holding any Wasabi credentials (the AWS CLI can only
presign GET). Credentials come from the environment: WASABI_ACCESS_KEY, WASABI_SECRET_KEY.

Usage: s3presign.py METHOD REGION BUCKET KEY [EXPIRES_SECONDS]
"""
import datetime
import hashlib
import hmac
import os
import sys
from urllib.parse import quote


def presign(method, region, bucket, key, access, secret, expires=7200, now=None):
    host = f"s3.{region}.wasabisys.com"
    now = now or datetime.datetime.now(datetime.timezone.utc)
    amz_date = now.strftime("%Y%m%dT%H%M%SZ")
    day = now.strftime("%Y%m%d")
    scope = f"{day}/{region}/s3/aws4_request"
    uri = "/" + quote(bucket, safe="") + "/" + quote(key, safe="/~")
    params = {
        "X-Amz-Algorithm": "AWS4-HMAC-SHA256",
        "X-Amz-Credential": f"{access}/{scope}",
        "X-Amz-Date": amz_date,
        "X-Amz-Expires": str(int(expires)),
        "X-Amz-SignedHeaders": "host",
    }
    query = "&".join(f"{quote(k, safe='~')}={quote(v, safe='~')}" for k, v in sorted(params.items()))
    canonical = "\n".join([method, uri, query, f"host:{host}\n", "host", "UNSIGNED-PAYLOAD"])
    to_sign = "\n".join(["AWS4-HMAC-SHA256", amz_date, scope,
                         hashlib.sha256(canonical.encode()).hexdigest()])

    def h(k, msg):
        return hmac.new(k, msg.encode(), hashlib.sha256).digest()

    k = h(h(h(h(("AWS4" + secret).encode(), day), region), "s3"), "aws4_request")
    sig = hmac.new(k, to_sign.encode(), hashlib.sha256).hexdigest()
    return f"https://{host}{uri}?{query}&X-Amz-Signature={sig}"


def main():
    if len(sys.argv) not in (5, 6):
        sys.exit(__doc__)
    method, region, bucket, key = sys.argv[1:5]
    expires = int(sys.argv[5]) if len(sys.argv) == 6 else 7200
    access, secret = os.environ.get("WASABI_ACCESS_KEY"), os.environ.get("WASABI_SECRET_KEY")
    if not access or not secret:
        sys.exit("WASABI_ACCESS_KEY / WASABI_SECRET_KEY not set")
    print(presign(method.upper(), region, bucket, key, access, secret, expires))


if __name__ == "__main__":
    main()
