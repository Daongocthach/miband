"""Local configuration storage for Mi Band 9 MAC address and authKey."""

from __future__ import annotations

import json
import os
import re
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Optional

DEFAULT_CONFIG_PATH = Path.home() / ".miband9" / "config.json"

MAC_RE = re.compile(r"^([0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}$")
HEX32_RE = re.compile(r"^[0-9A-Fa-f]{32}$")


@dataclass
class BandConfig:
    mac: str = ""
    auth_key: str = ""
    device_name: str = ""
    spp_channel: int = 5
    capability: int = 25171686

    def validate(self) -> None:
        if not self.mac or not MAC_RE.match(self.mac):
            raise ValueError(
                f"Invalid MAC address: {self.mac!r}. Expected format like AA:BB:CC:DD:EE:FF"
            )
        if not self.auth_key or not HEX32_RE.match(self.auth_key):
            raise ValueError(
                f"Invalid auth_key: expected 32 hex characters (16 bytes), got length {len(self.auth_key)}"
            )


def normalize_mac(mac: str) -> str:
    cleaned = mac.strip().replace("-", ":").upper()
    if not MAC_RE.match(cleaned):
        raise ValueError(f"Invalid MAC address: {mac!r}")
    return cleaned


def normalize_auth_key(key: str) -> str:
    cleaned = key.strip().lower()
    if cleaned.startswith("0x"):
        cleaned = cleaned[2:]
    if not HEX32_RE.match(cleaned):
        raise ValueError(f"Invalid authKey: expected 32 hex chars, got {len(cleaned)} chars")
    return cleaned


def get_config_path(custom_path: Optional[Path] = None) -> Path:
    if custom_path is not None:
        return custom_path
    env_path = os.environ.get("MIBAND9_CONFIG")
    if env_path:
        return Path(env_path).expanduser()
    return DEFAULT_CONFIG_PATH


def load_config(custom_path: Optional[Path] = None) -> BandConfig:
    path = get_config_path(custom_path)
    if not path.exists():
        return BandConfig()
    data = json.loads(path.read_text(encoding="utf-8"))
    return BandConfig(
        mac=data.get("mac", ""),
        auth_key=data.get("auth_key", ""),
        device_name=data.get("device_name", ""),
        spp_channel=int(data.get("spp_channel", 5)),
        capability=int(data.get("capability", 25171686)),
    )


def save_config(cfg: BandConfig, custom_path: Optional[Path] = None) -> Path:
    path = get_config_path(custom_path)
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(asdict(cfg), indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    try:
        os.chmod(path, 0o600)
    except OSError:
        pass
    return path
