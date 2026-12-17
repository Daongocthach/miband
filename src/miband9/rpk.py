"""Inspect Xiaomi Vela Quick App (.rpk) packages."""

from __future__ import annotations

import hashlib
import json
import zipfile
from dataclasses import dataclass
from pathlib import Path


@dataclass
class RpkPackageInfo:
    path: Path
    package: str
    name: str
    version_name: str
    version_code: int
    size: int
    md5_hex: str


def inspect_rpk(path: Path) -> RpkPackageInfo:
    """Read manifest.json and compute size/MD5 for an .rpk file."""
    path = Path(path).expanduser().resolve()
    if not path.is_file():
        raise FileNotFoundError(f"RPK file not found: {path}")

    raw = path.read_bytes()
    md5_hex = hashlib.md5(raw).hexdigest()

    package = ""
    name = ""
    version_name = ""
    version_code = 0

    if zipfile.is_zipfile(path):
        with zipfile.ZipFile(path, "r") as zf:
            manifest_name = None
            for candidate in zf.namelist():
                if candidate == "manifest.json" or candidate.endswith("/manifest.json"):
                    manifest_name = candidate
                    break
            if manifest_name:
                manifest = json.loads(zf.read(manifest_name).decode("utf-8"))
                package = str(manifest.get("package", "")).strip()
                name = str(manifest.get("name", "")).strip()
                version_name = str(manifest.get("versionName", "")).strip()
                try:
                    version_code = int(manifest.get("versionCode", 0))
                except (ValueError, TypeError):
                    version_code = 0

    return RpkPackageInfo(
        path=path,
        package=package,
        name=name,
        version_name=version_name,
        version_code=version_code,
        size=len(raw),
        md5_hex=md5_hex,
    )
