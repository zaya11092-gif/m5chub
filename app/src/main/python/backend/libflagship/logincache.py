from __future__ import annotations
from libflagship.util import unhex, b64d
import json
import pyaes

cachekey = unhex("1b55f97793d58864571e1055838cac97")


def guess_region(cc):
    us_regions = {"US", "CA", "MX", "BR", "AR", "CU", "BS", "AU", "NZ"}
    if cc in us_regions:
        return "us"
    else:
        return "eu"


def decrypt(data, key=cachekey):
    raw = b64d(data)

    # pure-python ECB (Android: no Cryptodome); input is null-padded
    aes = pyaes.AESModeOfOperationECB(bytes(key))
    out = bytearray()
    for i in range(0, len(raw) - len(raw) % 16, 16):
        out += aes.decrypt(raw[i:i + 16])
    return bytes(out).rstrip(b"\x00").decode()


def load(data, key=cachekey):
    try:
        raw = decrypt(data, key)
    except Exception:
        # older versions of AnkerMake Slicer (now eufyMake Studio) saved unencrypted login
        # credentials in login, so attempt to decode the file contents as-is
        raw = data

    return json.loads(raw.strip())
