"""macOS Bluetooth Classic SPP (RFCOMM ch5) transport via native IOBluetooth bridge + BLE scanner."""

from __future__ import annotations

import asyncio
import shutil
import subprocess
from pathlib import Path
from typing import List, Optional, Tuple


def _project_root() -> Path:
    # src/miband9/transport.py -> project root
    return Path(__file__).resolve().parents[2]


def get_bridge_binary(auto_build: bool = True) -> Path:
    root = _project_root()
    swift_src = root / "native" / "rfcomm_bridge.swift"
    bin_path = root / "native" / "rfcomm_bridge"

    needs_build = not bin_path.exists() or (
        swift_src.exists() and swift_src.stat().st_mtime > bin_path.stat().st_mtime
    )
    if needs_build:
        if not auto_build:
            raise FileNotFoundError(f"RFCOMM bridge binary missing: {bin_path}")
        if not swift_src.exists():
            raise FileNotFoundError(f"RFCOMM bridge source missing: {swift_src}")
        swiftc = shutil.which("swiftc")
        if not swiftc:
            raise RuntimeError(
                "swiftc not found. Install Xcode Command Line Tools (`xcode-select --install`)."
            )
        proc = subprocess.run(
            [
                swiftc,
                "-O",
                str(swift_src),
                "-framework",
                "IOBluetooth",
                "-framework",
                "Foundation",
                "-o",
                str(bin_path),
            ],
            capture_output=True,
            text=True,
        )
        if proc.returncode != 0:
            raise RuntimeError(f"Failed to compile rfcomm_bridge.swift:\n{proc.stderr}")
    return bin_path


class MacRFCOMMTransport:
    """Async byte-stream transport over macOS IOBluetooth RFCOMM (SPP channel 5)."""

    def __init__(self, mac: str, channel: int = 5) -> None:
        self.mac = mac
        self.channel = channel
        self._proc: Optional[asyncio.subprocess.Process] = None

    async def connect(self, timeout: float = 15.0) -> None:
        bin_path = get_bridge_binary(auto_build=True)
        self._proc = await asyncio.create_subprocess_exec(
            str(bin_path),
            self.mac,
            str(self.channel),
            stdin=asyncio.subprocess.PIPE,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
        )
        assert self._proc.stderr is not None

        async def _wait_ready() -> None:
            assert self._proc is not None and self._proc.stderr is not None
            while True:
                line_bytes = await self._proc.stderr.readline()
                if not line_bytes:
                    rc = await self._proc.wait()
                    raise ConnectionError(f"RFCOMM bridge exited early (code={rc})")
                line = line_bytes.decode("utf-8", errors="replace").strip()
                if line == "READY":
                    return
                if line.startswith("ERROR:"):
                    raise ConnectionError(line)

        try:
            await asyncio.wait_for(_wait_ready(), timeout=timeout)
        except asyncio.TimeoutError as exc:
            await self.close()
            raise TimeoutError(
                f"Timed out connecting RFCOMM ch{self.channel} to {self.mac}. "
                "Ensure Bluetooth is ON and Mi Band 9 is nearby."
            ) from exc

    async def send(self, data: bytes) -> None:
        if not self._proc or not self._proc.stdin:
            raise ConnectionError("RFCOMM transport is not connected")
        self._proc.stdin.write(data)
        await self._proc.stdin.drain()

    async def recv(self, max_bytes: int = 4096, timeout: float = 1.0) -> bytes:
        if not self._proc or not self._proc.stdout:
            raise ConnectionError("RFCOMM transport is not connected")
        try:
            data = await asyncio.wait_for(self._proc.stdout.read(max_bytes), timeout=timeout)
            return data
        except asyncio.TimeoutError:
            return b""

    async def close(self) -> None:
        if not self._proc:
            return
        try:
            if self._proc.stdin and not self._proc.stdin.is_closing():
                self._proc.stdin.close()
            self._proc.terminate()
            try:
                await asyncio.wait_for(self._proc.wait(), timeout=2.0)
            except asyncio.TimeoutError:
                self._proc.kill()
                await self._proc.wait()
        finally:
            self._proc = None


async def scan_ble_xiaomi(timeout: float = 6.0) -> List[Tuple[str, str, int]]:
    """Scan nearby BLE devices, prioritizing Xiaomi / Mi Band advertisements."""
    from bleak import BleakScanner

    discovered = await BleakScanner.discover(timeout=timeout, return_adv=True)
    rows: List[Tuple[str, str, int]] = []
    for _, (dev, adv) in discovered.items():
        name = dev.name or adv.local_name or ""
        svc_uuids = [u.lower() for u in (adv.service_uuids or [])]
        is_xiaomi = (
            "band" in name.lower()
            or "xiaomi" in name.lower()
            or "mi " in name.lower()
            or any("fe95" in u or "fdab" in u for u in svc_uuids)
        )
        if is_xiaomi:
            rows.append((dev.address, name or "(Xiaomi BLE device)", adv.rssi))
    rows.sort(key=lambda r: -r[2])
    return rows
