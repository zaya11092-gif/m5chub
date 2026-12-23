from __future__ import annotations
import binascii
import struct


def enhex(s):
    return binascii.b2a_hex(s).decode()


def unhex(s):
    return binascii.a2b_hex(s)


def b64e(s):
    return binascii.b2a_base64(s).decode().strip()


def b64d(s):
    return binascii.a2b_base64(s)


def ppcs_crc16(data):
    crc = 0x0000
    for byte in data:
        crc ^= byte << 8
        for _ in range(8):
            crc = ((crc << 1) ^ 0x1021) & 0xFFFF if crc & 0x8000 else (crc << 1) & 0xFFFF
    return struct.pack("<H", crc16(data))
