"""Unit tests for .rpk manifest inspection."""

from __future__ import annotations

import json
import zipfile
from pathlib import Path

from miband9.rpk import inspect_rpk


def test_inspect_rpk_reads_manifest(tmp_path: Path) -> None:
    rpk_path = tmp_path / "demo.rpk"
    manifest = {
        "package": "com.thach.demo",
        "name": "Demo App",
        "versionName": "1.0.2",
        "versionCode": 3,
    }
    with zipfile.ZipFile(rpk_path, "w") as zf:
        zf.writestr("manifest.json", json.dumps(manifest))
        zf.writestr("app.js", "console.log('hi');")

    info = inspect_rpk(rpk_path)
    assert info.package == "com.thach.demo"
    assert info.name == "Demo App"
    assert info.version_name == "1.0.2"
    assert info.version_code == 3
    assert info.size == rpk_path.stat().st_size
    assert len(info.md5_hex) == 32
