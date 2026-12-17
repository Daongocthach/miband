"""Extract Mi Band 9 authKey (encryptKey / token) and MAC from Mi Fitness logs (.zip / .gz / .log)."""

from __future__ import annotations

import base64
import gzip
import io
import re
import zipfile
from dataclasses import dataclass
from pathlib import Path
from typing import Iterable, List, Optional

# Match 32-hex-char keys labeled as encryptKey / authKey / token
_HEX_KEY_PATTERNS = [
    re.compile(r'["\']?(?:encrypt_?key|encryptKey)["\']?\s*[:=]\s*["\']?([0-9a-fA-F]{32})["\']?'),
    re.compile(r'["\']?(?:auth_?key|authKey)["\']?\s*[:=]\s*["\']?([0-9a-fA-F]{32})["\']?'),
    re.compile(r'["\']?(?:bind_?key|bindKey)["\']?\s*[:=]\s*["\']?([0-9a-fA-F]{32})["\']?'),
    re.compile(r'\btoken\s*[:=]\s*["\']?([0-9a-fA-F]{32})["\']?', re.IGNORECASE),
]

# Sometimes encryptKey / authKey is base64-encoded 16 bytes (24 chars ending with ==)
_B64_KEY_PATTERN = re.compile(
    r'["\']?(?:encrypt_?key|encryptKey|auth_?key|authKey)["\']?\s*[:=]\s*["\']?([A-Za-z0-9+/]{22}==)["\']?'
)

_MAC_LABELED_PATTERN = re.compile(
    r'["\']?(?:mac|bt_?mac|ble_?mac|address|device_?mac)["\']?\s*[:=]\s*["\']?([0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5})["\']?',
    re.IGNORECASE,
)
_MAC_ANY_PATTERN = re.compile(r'\b([0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5})\b')

_MODEL_PATTERN = re.compile(
    r'["\']?(?:model|deviceModel|product)["\']?\s*[:=]\s*["\']?([A-Za-z0-9._-]{3,40})["\']?'
)
_NAME_PATTERN = re.compile(
    r'["\']?(?:name|deviceName)["\']?\s*[:=]\s*["\']?([^"\',\r\n}{]{2,48})["\']?'
)

_IGNORED_MACS = {"00:00:00:00:00:00", "FF:FF:FF:FF:FF:FF", "02:00:00:00:00:00"}


@dataclass
class ExtractedCredential:
    auth_key: str
    mac: str = ""
    model: str = ""
    device_name: str = ""
    source: str = ""
    line_no: int = 0
    confidence: int = 0  # higher is better

    @property
    def masked_key(self) -> str:
        if len(self.auth_key) >= 12:
            return f"{self.auth_key[:6]}...{self.auth_key[-6:]}"
        return self.auth_key


def _decode_b64_key(val: str) -> Optional[str]:
    try:
        raw = base64.b64decode(val, validate=True)
        if len(raw) == 16:
            return raw.hex().lower()
    except Exception:
        return None
    return None


def _extract_mac_from_text(text: str) -> str:
    for pattern in (_MAC_LABELED_PATTERN, _MAC_ANY_PATTERN):
        for m in pattern.finditer(text):
            mac = m.group(1).upper()
            if mac not in _IGNORED_MACS:
                return mac
    return ""


def _scan_text_lines(text: str, source: str) -> List[ExtractedCredential]:
    results: List[ExtractedCredential] = []
    lines = text.splitlines()
    file_level_mac = ""

    # First pass: collect a fallback MAC if the file mentions a band MAC
    for line in lines:
        if "mac" in line.lower() or "n66" in line.lower() or "band" in line.lower():
            m = _extract_mac_from_text(line)
            if m:
                file_level_mac = m
                break

    for idx, line in enumerate(lines, start=1):
        lower = line.lower()
        if not any(kw in lower for kw in ("encrypt", "auth", "token", "bind")):
            continue

        found_keys: List[tuple[str, int]] = []
        for pat_idx, pat in enumerate(_HEX_KEY_PATTERNS):
            for m in pat.finditer(line):
                key_hex = m.group(1).lower()
                # Prefer encryptKey/authKey over generic token=
                score = 30 if pat_idx < 2 else (20 if pat_idx == 2 else 15)
                found_keys.append((key_hex, score))

        for m in _B64_KEY_PATTERN.finditer(line):
            key_hex = _decode_b64_key(m.group(1))
            if key_hex:
                found_keys.append((key_hex, 25))

        if not found_keys:
            continue

        # Look on the current line and +/- 3 neighboring lines for MAC / model / name
        window_start = max(0, idx - 4)
        window_end = min(len(lines), idx + 3)
        window_text = "\n".join(lines[window_start:window_end])

        line_mac = _extract_mac_from_text(line)
        nearby_mac = line_mac or _extract_mac_from_text(window_text) or file_level_mac

        model_match = _MODEL_PATTERN.search(line) or _MODEL_PATTERN.search(window_text)
        name_match = _NAME_PATTERN.search(line) or _NAME_PATTERN.search(window_text)
        model = model_match.group(1) if model_match else ""
        device_name = name_match.group(1).strip() if name_match else ""

        for key_hex, base_score in found_keys:
            # Filter out trivial all-zero or single-char keys
            if len(set(key_hex)) <= 2:
                continue
            score = base_score
            if line_mac:
                score += 40
            elif nearby_mac:
                score += 20
            if "n66" in window_text.lower() or "band 9" in window_text.lower():
                score += 15
            results.append(
                ExtractedCredential(
                    auth_key=key_hex,
                    mac=nearby_mac,
                    model=model,
                    device_name=device_name,
                    source=source,
                    line_no=idx,
                    confidence=score,
                )
            )
    return results


def _iter_bytes_sources(name: str, raw: bytes, depth: int = 0) -> Iterable[tuple[str, bytes]]:
    """Recursively unpack .zip and .gz archives up to depth 4."""
    if depth > 4:
        return

    lower = name.lower()
    if lower.endswith(".zip") or raw[:4] == b"PK\x03\x04":
        try:
            with zipfile.ZipFile(io.BytesIO(raw)) as zf:
                for info in zf.infolist():
                    if info.is_dir():
                        continue
                    try:
                        child_bytes = zf.read(info.filename)
                    except Exception:
                        continue
                    child_name = f"{name}!/{info.filename}"
                    yield from _iter_bytes_sources(child_name, child_bytes, depth + 1)
            return
        except zipfile.BadZipFile:
            pass

    if lower.endswith(".gz") or raw[:2] == b"\x1f\x8b":
        try:
            decompressed = gzip.decompress(raw)
            inner_name = name[:-3] if lower.endswith(".gz") else f"{name}(gz)"
            yield from _iter_bytes_sources(inner_name, decompressed, depth + 1)
            return
        except Exception:
            pass

    yield name, raw


def extract_from_path(path: Path) -> List[ExtractedCredential]:
    """Extract Mi Fitness credentials from a .zip, .gz, .log file or directory."""
    path = Path(path).expanduser().resolve()
    if not path.exists():
        raise FileNotFoundError(f"Path not found: {path}")

    files: List[Path] = []
    if path.is_dir():
        files = [p for p in path.rglob("*") if p.is_file()]
    else:
        files = [path]

    all_creds: List[ExtractedCredential] = []
    for f in files:
        try:
            raw = f.read_bytes()
        except OSError:
            continue
        for src_name, content in _iter_bytes_sources(f.name, raw):
            # Skip obvious binary files (images, sqlite, etc.) unless text-like
            if b"\x00" in content[:4096]:
                continue
            text = content.decode("utf-8", errors="ignore")
            all_creds.extend(_scan_text_lines(text, src_name))

    # Deduplicate by (auth_key, mac), keeping highest-confidence entry
    dedup: dict[tuple[str, str], ExtractedCredential] = {}
    for c in all_creds:
        k = (c.auth_key, c.mac)
        if k not in dedup or c.confidence > dedup[k].confidence:
            dedup[k] = c

    # If the same auth_key appears both with a MAC and without a MAC, drop the MAC-less duplicate
    keys_with_mac = {c.auth_key for c in dedup.values() if c.mac}
    filtered = [
        c for c in dedup.values() if c.mac or c.auth_key not in keys_with_mac
    ]

    filtered.sort(key=lambda c: (-c.confidence, c.source, c.line_no))
    return filtered
