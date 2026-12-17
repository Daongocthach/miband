"""High-level async client for Xiaomi Smart Band 9 (auth, info, list/install/uninstall .rpk)."""

from __future__ import annotations

import asyncio
import hashlib
import os
from dataclasses import dataclass
from pathlib import Path
from typing import Callable, List, Optional

from .protocol import (
    SESSION_CONFIG_FRAME,
    Channel,
    Frame,
    OpCode,
    PktType,
    SessionKeys,
    aes_ctr_crypt,
    build_auth_device_info,
    build_auth_step1,
    build_auth_step2,
    build_battery_cmd,
    build_data_upload_request_cmd,
    build_device_info_cmd,
    build_mass_blob,
    build_rpk_install_request_cmd,
    build_rpk_list_cmd,
    build_rpk_uninstall_cmd,
    compute_phone_hmac,
    derive_session_keys,
    encode_ack,
    encode_data_frame,
    encrypt_device_info,
    iter_mass_chunks,
    parse_frames,
    parse_pb,
    verify_watch_hmac,
)
from .rpk import inspect_rpk
from .transport import MacRFCOMMTransport


@dataclass
class InstalledApp:
    package: str
    name: str
    sha_hex: str
    sha_bytes: bytes


@dataclass
class SystemInfo:
    battery_level: Optional[int] = None
    firmware: str = ""
    serial: str = ""
    model: str = ""


class MiBand9Client:
    """Manages an authenticated SPP session with a Mi Band 9."""

    def __init__(
        self,
        mac: str,
        auth_key_hex: str,
        channel: int = 5,
        capability: int = 25171686,
    ) -> None:
        self.mac = mac
        self.auth_key = bytes.fromhex(auth_key_hex)
        self.capability = capability
        self.transport = MacRFCOMMTransport(mac=mac, channel=channel)
        self._rx_buf = b""
        self._seq = 0
        self._keys: Optional[SessionKeys] = None

    def _next_seq(self) -> int:
        s = self._seq
        self._seq = (self._seq + 1) & 0xFF
        return s

    async def _read_frames(self, timeout: float = 1.0) -> List[Frame]:
        chunk = await self.transport.recv(timeout=timeout)
        if not chunk:
            return []
        self._rx_buf += chunk
        frames, self._rx_buf = parse_frames(self._rx_buf)
        # Immediately ACK every incoming DATA frame
        for f in frames:
            if f.pkt_type == PktType.DATA:
                await self.transport.send(encode_ack(f.seq))
        return frames

    def _decrypt_payload(self, opcode: int, payload: bytes) -> bytes:
        if opcode == OpCode.ENCRYPTED and self._keys is not None:
            return aes_ctr_crypt(self._keys.dec_key, payload)
        return payload

    async def _send_pb(self, plain_pb: bytes, encrypted: bool = True) -> None:
        if encrypted:
            if self._keys is None:
                raise RuntimeError("Not authenticated")
            payload = aes_ctr_crypt(self._keys.enc_key, plain_pb)
            opcode = OpCode.ENCRYPTED
        else:
            payload = plain_pb
            opcode = OpCode.PLAIN
        frame = encode_data_frame(self._next_seq(), Channel.PB, opcode, payload)
        await self.transport.send(frame)

    async def _wait_for_pb(
        self,
        predicate: Callable[[dict], bool],
        timeout: float = 5.0,
    ) -> dict:
        deadline = asyncio.get_running_loop().time() + timeout
        while True:
            remaining = deadline - asyncio.get_running_loop().time()
            if remaining <= 0:
                raise TimeoutError("Timed out waiting for Mi Band 9 response")
            frames = await self._read_frames(timeout=min(0.5, remaining))
            for f in frames:
                parts = f.data_parts()
                if not parts:
                    continue
                ch, op, payload = parts
                if ch != Channel.PB:
                    continue
                plain = self._decrypt_payload(op, payload)
                pb = parse_pb(plain)
                if predicate(pb):
                    return pb

    async def connect(self) -> None:
        await self.transport.connect()
        # 1. SessionConfig
        await self.transport.send(SESSION_CONFIG_FRAME)
        # Drain SessionConfig response
        await self._read_frames(timeout=1.5)

        # 2. Auth Step 1 (phoneNonce -> watchNonce + watchHmac)
        phone_nonce = os.urandom(16)
        await self._send_pb(build_auth_step1(phone_nonce), encrypted=False)

        resp1 = await self._wait_for_pb(
            lambda pb: pb.get(1) == [1] and pb.get(2) == [26],
            timeout=6.0,
        )
        auth_raw = resp1.get(3, [b""])[0]
        if not isinstance(auth_raw, bytes):
            raise RuntimeError("Malformed Auth Step 1 response")
        auth_pb = parse_pb(auth_raw)
        wn_raw = auth_pb.get(31, [b""])[0]
        if not isinstance(wn_raw, bytes):
            raise RuntimeError("Missing watchNonce in Auth Step 1 response")
        wn_pb = parse_pb(wn_raw)
        watch_nonce = wn_pb.get(1, [b""])[0]
        watch_hmac = wn_pb.get(2, [b""])[0]
        if not isinstance(watch_nonce, bytes) or not isinstance(watch_hmac, bytes):
            raise RuntimeError("Invalid watchNonce fields")

        keys = derive_session_keys(self.auth_key, phone_nonce, watch_nonce)
        if not verify_watch_hmac(keys.dec_key, watch_nonce, phone_nonce, watch_hmac):
            raise PermissionError(
                "Auth key verification failed! The authKey does not match this Mi Band 9."
            )

        # 3. Auth Step 2 (phoneHmac + AES-CCM encrypted AuthDeviceInfo)
        enc_nonces = compute_phone_hmac(keys.enc_key, phone_nonce, watch_nonce)
        dev_info = build_auth_device_info(capability=self.capability)
        enc_dev_info = encrypt_device_info(keys.enc_key, keys.enc_nonce, dev_info)
        await self._send_pb(build_auth_step2(enc_nonces, enc_dev_info), encrypted=False)

        await self._wait_for_pb(
            lambda pb: pb.get(1) == [1] and pb.get(2) == [27],
            timeout=6.0,
        )
        self._keys = keys

    async def close(self) -> None:
        await self.transport.close()

    async def __aenter__(self) -> "MiBand9Client":
        await self.connect()
        return self

    async def __aexit__(self, exc_type, exc, tb) -> None:
        await self.close()

    async def get_system_info(self) -> SystemInfo:
        info = SystemInfo()
        # Battery
        await self._send_pb(build_battery_cmd(), encrypted=True)
        try:
            bat_pb = await self._wait_for_pb(lambda pb: pb.get(1) == [2], timeout=3.0)
            sys_raw = bat_pb.get(4, [b""])[0]
            if isinstance(sys_raw, bytes) and sys_raw:
                sys_pb = parse_pb(sys_raw)
                # Battery submessage is commonly field 1 or 2 inside System
                for vals in sys_pb.values():
                    for v in vals:
                        if isinstance(v, bytes):
                            sub = parse_pb(v)
                            lvl = sub.get(1, [None])[0]
                            if isinstance(lvl, int) and 0 <= lvl <= 100:
                                info.battery_level = lvl
                                break
        except TimeoutError:
            pass

        # Device info
        await self._send_pb(build_device_info_cmd(), encrypted=True)
        try:
            dev_pb = await self._wait_for_pb(lambda pb: pb.get(1) == [2], timeout=3.0)
            sys_raw = dev_pb.get(4, [b""])[0]
            if isinstance(sys_raw, bytes) and sys_raw:
                sys_pb = parse_pb(sys_raw)
                for vals in sys_pb.values():
                    for v in vals:
                        if isinstance(v, bytes):
                            sub = parse_pb(v)
                            for k, sv in sub.items():
                                if sv and isinstance(sv[0], bytes):
                                    txt = sv[0].decode("utf-8", errors="ignore").strip()
                                    if not txt or not txt.isprintable():
                                        continue
                                    if k == 1 and not info.serial:
                                        info.serial = txt
                                    elif k == 2 and not info.firmware:
                                        info.firmware = txt
                                    elif k == 3 and not info.model:
                                        info.model = txt
        except TimeoutError:
            pass
        return info

    async def list_apps(self) -> List[InstalledApp]:
        await self._send_pb(build_rpk_list_cmd(), encrypted=True)
        resp = await self._wait_for_pb(lambda pb: pb.get(1) == [20], timeout=5.0)
        apps: List[InstalledApp] = []
        rpk_raw = resp.get(22, [b""])[0]
        if not isinstance(rpk_raw, bytes) or not rpk_raw:
            return apps
        rpk_pb = parse_pb(rpk_raw)
        list_raw = rpk_pb.get(1, [b""])[0]
        if not isinstance(list_raw, bytes) or not list_raw:
            return apps
        list_pb = parse_pb(list_raw)
        for item_raw in list_pb.get(1, []):
            if not isinstance(item_raw, bytes):
                continue
            item = parse_pb(item_raw)
            pkg_b = item.get(1, [b""])[0]
            sha_b = item.get(2, [b""])[0]
            name_b = item.get(5, [b""])[0]
            pkg = pkg_b.decode("utf-8", errors="replace") if isinstance(pkg_b, bytes) else ""
            sha = sha_b if isinstance(sha_b, bytes) else b""
            name = name_b.decode("utf-8", errors="replace") if isinstance(name_b, bytes) else ""
            if pkg:
                apps.append(InstalledApp(package=pkg, name=name, sha_hex=sha.hex(), sha_bytes=sha))
        return apps

    async def uninstall_app(self, package_name: str) -> None:
        apps = await self.list_apps()
        target = next((a for a in apps if a.package == package_name), None)
        if not target:
            raise ValueError(f"App {package_name!r} is not installed on the watch.")
        await self._send_pb(build_rpk_uninstall_cmd(target.package, target.sha_bytes), encrypted=True)
        await self._wait_for_pb(lambda pb: pb.get(1) == [20], timeout=6.0)

    async def install_rpk(
        self,
        rpk_path: Path,
        package_name: Optional[str] = None,
        progress_cb: Optional[Callable[[int, int], None]] = None,
        chunk_delay: float = 0.07,
    ) -> dict:
        info = inspect_rpk(rpk_path)
        pkg = (package_name or info.package).strip()
        if not pkg:
            raise ValueError(
                "Could not read 'package' from manifest.json inside .rpk. "
                "Please specify --package explicitly."
            )

        rpk_data = info.path.read_bytes()
        rpk_md5 = hashlib.md5(rpk_data).digest()

        # Warm up RPK service (listing apps first improves install reliability on Mi Band 9)
        try:
            await self.list_apps()
        except Exception:
            pass

        # Step 1: Send install request (type=20, subtype=1)
        await self._send_pb(build_rpk_install_request_cmd(pkg, len(rpk_data)), encrypted=True)

        # Wait for rpkInstallStart{cmd=0}
        def _is_install_start(pb: dict) -> bool:
            if pb.get(1) != [20]:
                return False
            rm = pb.get(22, [None])[0]
            return isinstance(rm, bytes) and 3 in parse_pb(rm)

        resp_start = await self._wait_for_pb(_is_install_start, timeout=10.0)
        rm_pb = parse_pb(resp_start[22][0])
        start_pb = parse_pb(rm_pb[3][0])
        cmd_code = start_pb.get(1, [0])[0]
        if cmd_code != 0:
            raise RuntimeError(
                f"Mi Band 9 rejected installation (rpkInstallStart cmd={cmd_code}). "
                "Check watch storage space or package validity."
            )

        # Step 2: Immediately send DataUploadRequest (type=22, subtype=0)
        await self._send_pb(build_data_upload_request_cmd(rpk_md5, len(rpk_data)), encrypted=True)

        def _is_upload_ack(pb: dict) -> bool:
            if pb.get(1) != [22]:
                return False
            du = pb.get(24, [None])[0]
            return isinstance(du, bytes) and 2 in parse_pb(du)

        await self._wait_for_pb(_is_upload_ack, timeout=8.0)

        # Step 3: Stream Mass channel chunks (channel=2, opcode=1 Plain)
        blob = build_mass_blob(rpk_data, rpk_md5)
        chunks = iter_mass_chunks(blob, frag_size=963)
        total = len(chunks)

        for idx, chunk_payload in enumerate(chunks, start=1):
            frame = encode_data_frame(self._next_seq(), Channel.MASS, OpCode.PLAIN, chunk_payload)
            await self.transport.send(frame)
            if progress_cb:
                progress_cb(idx, total)
            await asyncio.sleep(chunk_delay)
            # Drain any incoming ACKs without blocking
            await self._read_frames(timeout=0.01)

        # Wait briefly for watch flash write & drain final packets
        await asyncio.sleep(1.5)
        await self._read_frames(timeout=0.5)

        return {
            "package": pkg,
            "name": info.name,
            "size": len(rpk_data),
            "md5": rpk_md5.hex(),
            "chunks": total,
        }
