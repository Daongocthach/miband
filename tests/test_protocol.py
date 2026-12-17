"""Unit tests for Mi Band 9 Vela v5 framing, crypto, and protobuf builders."""

from __future__ import annotations

import hashlib
import struct
import zlib

from miband9.protocol import (
    Channel,
    OpCode,
    PktType,
    aes_ctr_crypt,
    build_auth_device_info,
    build_auth_step1,
    build_data_upload_request_cmd,
    build_mass_blob,
    build_rpk_install_request_cmd,
    compute_phone_hmac,
    crc16_arc,
    derive_session_keys,
    encode_data_frame,
    encode_frame,
    encrypt_device_info,
    iter_mass_chunks,
    parse_frames,
    parse_pb,
    verify_watch_hmac,
)


def test_frame_roundtrip_with_garbage_and_partial() -> None:
    payload = b"\x08\x01\x10\x1a"
    f1 = encode_data_frame(seq=7, channel=Channel.PB, opcode=OpCode.PLAIN, payload=payload)
    f2 = encode_frame(PktType.ACK, seq=8, body=b"")

    stream = b"\x00\xffnoise" + f1 + f2 + f1[:5]
    frames, rem = parse_frames(stream)
    assert len(frames) == 2
    assert frames[0].pkt_type == PktType.DATA
    assert frames[0].seq == 7
    assert frames[0].data_parts() == (Channel.PB, OpCode.PLAIN, payload)
    assert frames[1].pkt_type == PktType.ACK
    assert frames[1].seq == 8
    assert rem == f1[:5]


def test_kdf_hmac_ccm_and_ctr() -> None:
    auth_key = bytes(range(16))
    p_nonce = bytes(range(16, 32))
    w_nonce = bytes(range(32, 48))

    keys = derive_session_keys(auth_key, p_nonce, w_nonce)
    assert len(keys.dec_key) == 16
    assert len(keys.enc_key) == 16
    assert len(keys.dec_nonce) == 4
    assert len(keys.enc_nonce) == 4

    # Watch HMAC verification
    watch_hmac = compute_phone_hmac(keys.dec_key, w_nonce, p_nonce)
    assert verify_watch_hmac(keys.dec_key, w_nonce, p_nonce, watch_hmac)
    assert not verify_watch_hmac(keys.dec_key, w_nonce, p_nonce, b"\x00" * 32)

    # AES-CCM device info encryption
    dev_info = build_auth_device_info()
    ct = encrypt_device_info(keys.enc_key, keys.enc_nonce, dev_info)
    assert len(ct) == len(dev_info) + 4  # 4-byte CCM tag

    # AES-CTR symmetry
    msg = b"hello miband 9"
    enc = aes_ctr_crypt(keys.enc_key, msg)
    assert enc != msg
    assert aes_ctr_crypt(keys.enc_key, enc) == msg


def test_rpk_command_and_mass_blob() -> None:
    step1 = parse_pb(build_auth_step1(b"\x11" * 16))
    assert step1[1] == [1] and step1[2] == [26]

    cmd = parse_pb(build_rpk_install_request_cmd("com.test.app", 12345))
    assert cmd[1] == [20] and cmd[2] == [1]
    rpk_msg = parse_pb(cmd[22][0])
    rpk_info = parse_pb(rpk_msg[2][0])
    assert rpk_info[1] == [b"com.test.app"]
    assert rpk_info[2] == [3]  # unknown2 must be 3
    assert rpk_info[3] == [12345]

    data = b"RPK_PAYLOAD" * 300
    md5 = hashlib.md5(data).digest()
    du_cmd = parse_pb(build_data_upload_request_cmd(md5, len(data)))
    assert du_cmd[1] == [22] and du_cmd[2] == [0]

    blob = build_mass_blob(data, md5)
    assert blob[:2] == b"\x00\x40"
    assert blob[2:18] == md5
    assert struct.unpack("<I", blob[18:22])[0] == len(data)
    expected_crc = zlib.crc32(blob[:-4]) & 0xFFFFFFFF
    assert struct.unpack("<I", blob[-4:])[0] == expected_crc

    chunks = iter_mass_chunks(blob, frag_size=963)
    assert len(chunks) == (len(blob) + 962) // 963
    total, first_idx = struct.unpack("<HH", chunks[0][:4])
    assert total == len(chunks) and first_idx == 1
    assert crc16_arc(b"123456789") == 0xBB3D
