#!/usr/bin/env python3
"""Read package name, version and requested permissions from an APK.

Pure Python: parses the binary AndroidManifest.xml (AXML) directly, so no
Android SDK is needed. Prints JSON.
"""
import json
import struct
import sys
import zipfile

RES_STRING_POOL = 0x0001
RES_XML_START_ELEMENT = 0x0102
UTF8_FLAG = 1 << 8
TYPE_STRING = 0x03
TYPE_INT_DEC = 0x10
TYPE_INT_BOOLEAN = 0x12


def _strings(buf, off):
    _, hsize, _ = struct.unpack_from("<HHI", buf, off)
    count, _styles, flags, str_start, _ = struct.unpack_from("<IIIII", buf, off + 8)
    offsets = struct.unpack_from(f"<{count}I", buf, off + hsize)
    base = off + str_start
    utf8 = flags & UTF8_FLAG
    out = []
    for o in offsets:
        p = base + o
        if utf8:
            # utf16 length (1-2 bytes), then utf8 length (1-2 bytes)
            n = buf[p]; p += 2 if n & 0x80 else 1
            n = buf[p]
            if n & 0x80:
                n = ((n & 0x7F) << 8) | buf[p + 1]; p += 2
            else:
                p += 1
            out.append(buf[p:p + n].decode("utf-8", "replace"))
        else:
            n = struct.unpack_from("<H", buf, p)[0]; p += 2
            if n & 0x8000:
                n = ((n & 0x7FFF) << 16) | struct.unpack_from("<H", buf, p)[0]; p += 2
            out.append(buf[p:p + 2 * n].decode("utf-16-le", "replace"))
    return out


def parse_manifest(buf):
    strings = []
    info = {"package": None, "versionName": None, "versionCode": None,
            "sharedUserId": None, "permissions": [], "debuggable": False, "testOnly": False}
    off = struct.unpack_from("<HHI", buf, 0)[1]  # skip XML header
    while off + 8 <= len(buf):
        ctype, hsize, csize = struct.unpack_from("<HHI", buf, off)
        if csize == 0:
            break
        if ctype == RES_STRING_POOL:
            strings = _strings(buf, off)
        elif ctype == RES_XML_START_ELEMENT:
            name_i = struct.unpack_from("<I", buf, off + 20)[0]
            attr_start, attr_size, attr_count = struct.unpack_from("<HHH", buf, off + 24)
            tag = strings[name_i] if name_i < len(strings) else ""
            attrs = {}
            a = off + 16 + attr_start
            for i in range(attr_count):
                p = a + i * attr_size
                _ns, aname, raw, _sz, _r0, dtype, data = struct.unpack_from("<IIIHBBI", buf, p)
                key = strings[aname] if aname < len(strings) else ""
                if raw != 0xFFFFFFFF and raw < len(strings):
                    attrs[key] = strings[raw]
                elif dtype == TYPE_STRING and data < len(strings):
                    attrs[key] = strings[data]
                elif dtype in (TYPE_INT_DEC, TYPE_INT_BOOLEAN):
                    attrs[key] = data
            if tag == "manifest":
                info["package"] = attrs.get("package")
                info["versionName"] = attrs.get("versionName")
                info["versionCode"] = attrs.get("versionCode")
                info["sharedUserId"] = attrs.get("sharedUserId")
            elif tag == "application":
                info["debuggable"] = bool(attrs.get("debuggable", 0))
                info["testOnly"] = bool(attrs.get("testOnly", 0))
            elif tag in ("uses-permission", "uses-permission-sdk-23") and attrs.get("name"):
                if attrs["name"] not in info["permissions"]:
                    info["permissions"].append(attrs["name"])
        off += csize
    return info


def apk_info(path):
    with zipfile.ZipFile(path) as z:
        info = parse_manifest(z.read("AndroidManifest.xml"))
        names = z.namelist()
    info["abis"] = sorted({n.split("/")[1] for n in names if n.startswith("lib/") and n.count("/") >= 2})
    info["signed_v1"] = any(n.startswith("META-INF/") and n.endswith((".RSA", ".EC", ".DSA")) for n in names)
    if not info["package"]:
        raise ValueError("could not read package name from manifest")
    return info


if __name__ == "__main__":
    print(json.dumps(apk_info(sys.argv[1]), indent=2))
