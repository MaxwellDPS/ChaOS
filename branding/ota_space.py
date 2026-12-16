#!/usr/bin/env python3
"""Check that a Virtual A/B OTA can be installed from recovery (adb sideload).

When an OTA is sideloaded from recovery, /data isn't available, so the whole COW (snapshot)
data has to fit in the super partition next to the running slot. If it doesn't fit,
update_engine falls back to deleting the running slot and overwriting in place. On komodo
(2026-12-16) that fallback left the phone at "Your device is corrupt" with no slot to fall
back to.

The check, using only the new OTA's payload manifest:
    sum(estimate_cow_size) + sum(new sizes) <= dynamic partition group size
The new sizes stand in for the running slot's sizes. That's exact when partitions didn't
grow, and when they did grow it errs on the safe side.

Measured: komodo 2026121600 needed 3,495,557,529 bytes for the COW, against 3,662,471,168
bytes free (it fits); 2026121605 needed 3,691,167,749 (it doesn't).

Usage: ota_space.py <ota.zip | https://.../ota.zip>    exit 0 = fits, 1 = doesn't fit, 2 = error
"""
import struct
import subprocess
import sys


def varint(b, i):
    r = s = 0
    while True:
        c = b[i]
        i += 1
        r |= (c & 0x7F) << s
        s += 7
        if not c & 0x80:
            return r, i


def fields(b):
    i, out = 0, []
    while i < len(b):
        k, i = varint(b, i)
        f, t = k >> 3, k & 7
        if t == 0:
            v, i = varint(b, i)
        elif t == 2:
            n, i = varint(b, i)
            v = b[i:i + n]
            i += n
        elif t == 1:
            v = b[i:i + 8]
            i += 8
        elif t == 5:
            v = b[i:i + 4]
            i += 4
        else:
            raise ValueError(f"wire type {t}")
        out.append((f, v))
    return out


def head(src, n=1 << 20):
    if src.startswith(("http://", "https://")):
        r = subprocess.run(["curl", "-sfL", "-r", f"0-{n - 1}", src], capture_output=True)
        if r.returncode:
            sys.exit(f"ota_space: cannot fetch {src} (curl {r.returncode})")
        return r.stdout
    with open(src, "rb") as f:
        return f.read(n)


def main():
    if len(sys.argv) != 2:
        print(__doc__, file=sys.stderr)
        return 2
    d = head(sys.argv[1])
    i = d.find(b"CrAU")
    if i < 0:
        print("ota_space: no payload.bin (CrAU) in the first MiB", file=sys.stderr)
        return 2
    _, _ver, msz, _sig = struct.unpack(">4sQQI", d[i:i + 24])
    if i + 24 + msz > len(d):
        print("ota_space: manifest is longer than the bytes read", file=sys.stderr)
        return 2
    parts, groups = {}, []
    for f, v in fields(d[i + 24:i + 24 + msz]):
        if f == 13:  # PartitionUpdate
            pf = fields(v)
            name = next(x for a, x in pf if a == 1).decode()
            size = next((dict(fields(x)).get(1) for a, x in pf if a == 7), 0)
            est = next((x for a, x in pf if a == 19), 0)  # estimate_cow_size
            parts[name] = (size, est)
        elif f == 15:  # DynamicPartitionMetadata
            for a, x in fields(v):
                if a == 1:  # DynamicPartitionGroup: name, size, partition_names
                    g = fields(x)
                    groups.append((next(y for k, y in g if k == 1).decode(),
                                   next(y for k, y in g if k == 2),
                                   [y.decode() for k, y in g if k == 3]))
    if not groups:
        print("ota_space: no dynamic partition groups in the manifest", file=sys.stderr)
        return 2
    ok = True
    for gname, gsize, names in groups:
        new = sum(parts[n][0] for n in names if n in parts)
        cow = sum(parts[n][1] for n in names if n in parts)
        if not cow:
            print(f"ota_space: {gname}: no estimate_cow_size in the manifest (not Virtual A/B?)", file=sys.stderr)
            return 2
        free = gsize - new
        fits = cow <= free
        ok &= fits
        print(f"ota_space: {gname}: COW {cow:,} bytes, free in super beside the running slot {free:,}"
              f" -> {'fits' if fits else f'{cow - free:,} bytes short'}"
              f" ({', '.join(f'{n} {parts[n][0]:,}' for n in names if n in parts)})")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
