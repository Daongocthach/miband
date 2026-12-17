"""Unit tests for Mi Fitness .zip/.gz/.log credential extraction."""

from __future__ import annotations

import base64
import gzip
import io
import zipfile
from pathlib import Path

from miband9.key_extractor import extract_from_path


def test_extract_from_nested_zip_and_gz(tmp_path: Path) -> None:
    key_hex = "a1b2c3d4e5f60718293a4b5c6d7e8f90"
    mac = "AA:BB:CC:DD:EE:11"

    log_text = (
        "2026-12-16 10:00:00 I/MiWear: Connecting device model=miwear.watch.n66 "
        f'name="Xiaomi Smart Band 9" mac={mac} encryptKey={key_hex}\n'
    )
    gz_bytes = gzip.compress(log_text.encode("utf-8"))

    inner_buf = io.BytesIO()
    with zipfile.ZipFile(inner_buf, "w") as inner_zip:
        inner_zip.writestr("XiaomiFit.main.log.gz", gz_bytes)

    outer_zip_path = tmp_path / "mifitness_export.zip"
    with zipfile.ZipFile(outer_zip_path, "w") as outer_zip:
        outer_zip.writestr("logs/inner.zip", inner_buf.getvalue())

    creds = extract_from_path(outer_zip_path)
    assert len(creds) == 1
    assert creds[0].auth_key == key_hex
    assert creds[0].mac == mac
    assert "n66" in creds[0].model


def test_extract_base64_encrypt_key(tmp_path: Path) -> None:
    raw_key = bytes.fromhex("112233445566778899aabbccddeeff00")
    b64_key = base64.b64encode(raw_key).decode("ascii")
    log_file = tmp_path / "Transfer.device.log"
    log_file.write_text(
        f'{{"mac": "12:34:56:78:9A:BC", "encryptKey": "{b64_key}"}}\n',
        encoding="utf-8",
    )

    creds = extract_from_path(log_file)
    assert len(creds) == 1
    assert creds[0].auth_key == raw_key.hex()
    assert creds[0].mac == "12:34:56:78:9A:BC"
