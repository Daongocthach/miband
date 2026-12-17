"""Xiaomi Mi Band 9 (Vela v5) framing, cryptography, and Protobuf codec."""

from __future__ import annotations

import hashlib
import hmac
import struct
import zlib
from dataclasses import dataclass
from typing import Dict, List, Optional, Tuple

from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
from cryptography.hazmat.primitives.ciphers.aead import AESCCM

MAGIC = b"\xA5\xA5"

# Standard SessionConfig frame sent immediately upon SPP connect
SESSION_CONFIG_FRAME = bytes.fromhex(
    "a5a5020016001d4d0101030001000002020000fc03020020000402001027"
)


class PktType:
    ACK = 1
    SESSION_CONFIG = 2
    DATA = 3


class Channel:
    PB = 1
    MASS = 2
    MASS_VOICE = 3
    FILE_SENSOR = 4
    FILE_FITNESS = 5
    OTA = 6
    NETWORK = 7
    LYRA = 8
    FILE_RESEARCH = 9


class OpCode:
    PLAIN = 1
    ENCRYPTED = 2


# ---------------------------------------------------------------------------
# Framing & CRC16-ARC
# ---------------------------------------------------------------------------

def crc16_arc(data: bytes) -> int:
    crc = 0x0000
    for b in data:
        crc ^= b
        for _ in range(8):
            crc = (crc >> 1) ^ 0xA001 if (crc & 1) else (crc >> 1)
    return crc & 0xFFFF


def encode_frame(pkt_type: int, seq: int, body: bytes) -> bytes:
    header = (
        MAGIC
        + bytes([pkt_type & 0x0F, seq & 0xFF])
        + struct.pack("<HH", len(body), crc16_arc(body))
    )
    return header + body


def encode_ack(seq: int) -> bytes:
    return encode_frame(PktType.ACK, seq, b"")


def encode_data_frame(seq: int, channel: int, opcode: int, payload: bytes) -> bytes:
    body = bytes([channel & 0xFF, opcode & 0xFF]) + payload
    return encode_frame(PktType.DATA, seq, body)


@dataclass
class Frame:
    pkt_type: int
    seq: int
    body: bytes

    def data_parts(self) -> Optional[Tuple[int, int, bytes]]:
        if self.pkt_type != PktType.DATA or len(self.body) < 2:
            return None
        return self.body[0], self.body[1], self.body[2:]


def parse_frames(buf: bytes) -> Tuple[List[Frame], bytes]:
    """Parse all complete valid frames from buf, returning (frames, remaining_bytes)."""
    frames: List[Frame] = []
    idx = 0
    n = len(buf)
    while idx < n:
        pos = buf.find(MAGIC, idx)
        if pos < 0:
            # Keep a trailing 0xA5 in case the second 0xA5 arrives next
            rem = buf[-1:] if buf.endswith(b"\xA5") else b""
            return frames, rem
        idx = pos
        if n - idx < 8:
            return frames, buf[idx:]
        pkt_type = buf[idx + 2] & 0x0F
        seq = buf[idx + 3]
        length, crc_given = struct.unpack("<HH", buf[idx + 4 : idx + 8])
        if n - idx < 8 + length:
            return frames, buf[idx:]
        body = buf[idx + 8 : idx + 8 + length]
        if crc16_arc(body) != crc_given:
            idx += 1
            continue
        frames.append(Frame(pkt_type=pkt_type, seq=seq, body=body))
        idx += 8 + length
    return frames, b""


# ---------------------------------------------------------------------------
# Minimal Protobuf wire encoder / decoder
# ---------------------------------------------------------------------------

def varint(val: int) -> bytes:
    if val < 0:
        val &= (1 << 64) - 1
    out = bytearray()
    while True:
        b = val & 0x7F
        val >>= 7
        if val:
            out.append(b | 0x80)
        else:
            out.append(b)
            return bytes(out)


def pb_tag(field: int, wire: int) -> bytes:
    return varint((field << 3) | wire)


def pb_uint(field: int, value: int) -> bytes:
    return pb_tag(field, 0) + varint(value)


def pb_bytes(field: int, value: bytes) -> bytes:
    return pb_tag(field, 2) + varint(len(value)) + value


def pb_str(field: int, value: str) -> bytes:
    return pb_bytes(field, value.encode("utf-8"))


def pb_float(field: int, value: float) -> bytes:
    return pb_tag(field, 5) + struct.pack("<f", value)


def parse_pb(data: bytes) -> Dict[int, List[object]]:
    """Decode raw protobuf bytes into {field_number: [values...]}."""
    out: Dict[int, List[object]] = {}
    i = 0
    n = len(data)
    while i < n:
        key = 0
        shift = 0
        while i < n:
            b = data[i]
            i += 1
            key |= (b & 0x7F) << shift
            shift += 7
            if not (b & 0x80):
                break
        field, wire = key >> 3, key & 7
        if wire == 0:
            v = 0
            shift = 0
            while i < n:
                b = data[i]
                i += 1
                v |= (b & 0x7F) << shift
                shift += 7
                if not (b & 0x80):
                    break
            out.setdefault(field, []).append(v)
        elif wire == 1:
            if i + 8 > n:
                break
            out.setdefault(field, []).append(data[i : i + 8])
            i += 8
        elif wire == 2:
            ln = 0
            shift = 0
            while i < n:
                b = data[i]
                i += 1
                ln |= (b & 0x7F) << shift
                shift += 7
                if not (b & 0x80):
                    break
            if i + ln > n:
                break
            out.setdefault(field, []).append(data[i : i + ln])
            i += ln
        elif wire == 5:
            if i + 4 > n:
                break
            out.setdefault(field, []).append(data[i : i + 4])
            i += 4
        else:
            break
    return out


# ---------------------------------------------------------------------------
# Cryptography (HKDF, HMAC, AES-CCM, AES-CTR)
# ---------------------------------------------------------------------------

@dataclass
class SessionKeys:
    dec_key: bytes
    enc_key: bytes
    dec_nonce: bytes
    enc_nonce: bytes


def derive_session_keys(auth_key: bytes, phone_nonce: bytes, watch_nonce: bytes) -> SessionKeys:
    if len(auth_key) != 16:
        raise ValueError("auth_key must be 16 bytes")
    hmac_key = hmac.new(phone_nonce + watch_nonce, auth_key, hashlib.sha256).digest()
    okm = bytearray()
    prev = b""
    for counter in range(1, 4):
        prev = hmac.new(hmac_key, prev + b"miwear-auth" + bytes([counter]), hashlib.sha256).digest()
        okm.extend(prev)
    return SessionKeys(
        dec_key=bytes(okm[0:16]),
        enc_key=bytes(okm[16:32]),
        dec_nonce=bytes(okm[32:36]),
        enc_nonce=bytes(okm[36:40]),
    )


def verify_watch_hmac(dec_key: bytes, watch_nonce: bytes, phone_nonce: bytes, watch_hmac: bytes) -> bool:
    expected = hmac.new(dec_key, watch_nonce + phone_nonce, hashlib.sha256).digest()
    return hmac.compare_digest(expected, watch_hmac)


def compute_phone_hmac(enc_key: bytes, phone_nonce: bytes, watch_nonce: bytes) -> bytes:
    return hmac.new(enc_key, phone_nonce + watch_nonce, hashlib.sha256).digest()


def encrypt_device_info(enc_key: bytes, enc_nonce: bytes, device_info_pb: bytes) -> bytes:
    nonce12 = enc_nonce + b"\x00" * 8
    return AESCCM(enc_key, tag_length=4).encrypt(nonce12, device_info_pb, None)


def aes_ctr_crypt(key: bytes, data: bytes) -> bytes:
    """Mi Band 9 vela-v5 uses AES-128-CTR with IV = key."""
    return Cipher(algorithms.AES(key), modes.CTR(key)).encryptor().update(data)


# ---------------------------------------------------------------------------
# Command builders (Account, System, RPK, DataUpload)
# ---------------------------------------------------------------------------

def build_auth_step1(phone_nonce: bytes) -> bytes:
    """Command{type=1, subtype=26, auth{phoneNonce(30){nonce(1)}}}"""
    phone_nonce_msg = pb_bytes(1, phone_nonce)
    auth_msg = pb_bytes(30, phone_nonce_msg)
    return pb_uint(1, 1) + pb_uint(2, 26) + pb_bytes(3, auth_msg)


def build_auth_device_info(
    model: str = "PLZ110",
    capability: int = 25171686,
    region: str = "CN",
) -> bytes:
    """AuthDeviceInfo: field1=0, field2=36.0f (fixed32), field3=model, field4=capability, field5=region."""
    return (
        pb_uint(1, 0)
        + pb_float(2, 36.0)
        + pb_str(3, model)
        + pb_uint(4, capability)
        + pb_str(5, region)
    )


def build_auth_step2(encrypted_nonces: bytes, encrypted_device_info: bytes) -> bytes:
    """Command{type=1, subtype=27, auth{authStep3(32){encryptedNonces(1), encryptedDeviceInfo(2)}}}"""
    step3 = pb_bytes(1, encrypted_nonces) + pb_bytes(2, encrypted_device_info)
    auth_msg = pb_bytes(32, step3)
    return pb_uint(1, 1) + pb_uint(2, 27) + pb_bytes(3, auth_msg)


def build_battery_cmd() -> bytes:
    return pb_uint(1, 2) + pb_uint(2, 1)


def build_device_info_cmd() -> bytes:
    return pb_uint(1, 2) + pb_uint(2, 2)


def build_rpk_list_cmd() -> bytes:
    return pb_uint(1, 20) + pb_uint(2, 0)


def build_rpk_install_request_cmd(package_name: str, file_size: int) -> bytes:
    """Command{type=20, subtype=1, rpkMessage(22){rpkInfo(2){id=1, unknown2=3, size=file_size}}}"""
    rpk_info = pb_str(1, package_name) + pb_uint(2, 3) + pb_uint(3, file_size)
    rpk_msg = pb_bytes(2, rpk_info)
    return pb_uint(1, 20) + pb_uint(2, 1) + pb_bytes(22, rpk_msg)


def build_rpk_uninstall_cmd(package_name: str, sha_bytes: bytes) -> bytes:
    """Command{type=20, subtype=3, rpkMessage(22){rpkDel(5){id=1, sha=2}}}"""
    item = pb_str(1, package_name) + pb_bytes(2, sha_bytes)
    rpk_del = pb_bytes(5, item)
    return pb_uint(1, 20) + pb_uint(2, 3) + pb_bytes(22, rpk_del)


def build_data_upload_request_cmd(md5_digest: bytes, file_size: int, upload_type: int = 64) -> bytes:
    """Command{type=22, subtype=0, dataUpload(24){dataUploadRequest(1){type=64, md5sum=2, size=3}}}"""
    req = pb_uint(1, upload_type) + pb_bytes(2, md5_digest) + pb_uint(3, file_size)
    du = pb_bytes(1, req)
    return pb_uint(1, 22) + pb_uint(2, 0) + pb_bytes(24, du)


def build_mass_blob(rpk_data: bytes, md5_digest: bytes, upload_type: int = 64) -> bytes:
    """Construct Mass channel payload: 00 | type(64) | md5(16B) | len(4B LE) | data | crc32(4B LE)."""
    inner = b"\x00" + bytes([upload_type]) + md5_digest + struct.pack("<I", len(rpk_data)) + rpk_data
    crc = zlib.crc32(inner) & 0xFFFFFFFF
    return inner + struct.pack("<I", crc)


def iter_mass_chunks(blob: bytes, frag_size: int = 963) -> List[bytes]:
    """Split Mass blob into numbered payloads: u16(total) | u16(index_1_based) | frag."""
    total = (len(blob) + frag_size - 1) // frag_size
    chunks: List[bytes] = []
    for idx in range(total):
        frag = blob[idx * frag_size : (idx + 1) * frag_size]
        chunks.append(struct.pack("<HH", total, idx + 1) + frag)
    return chunks
