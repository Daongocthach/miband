"""CLI entrypoint for miband9-tool."""

from __future__ import annotations

import asyncio
from pathlib import Path
from typing import Optional

import click
from rich.console import Console
from rich.progress import BarColumn, Progress, TextColumn, TimeElapsedColumn
from rich.table import Table

from .client import MiBand9Client
from .config import (
    BandConfig,
    get_config_path,
    load_config,
    normalize_auth_key,
    normalize_mac,
    save_config,
)
from .key_extractor import extract_from_path
from .rpk import inspect_rpk
from .transport import scan_ble_xiaomi

console = Console()


def _resolve_credentials(mac: Optional[str], auth_key: Optional[str]) -> BandConfig:
    cfg = load_config()
    if mac:
        cfg.mac = normalize_mac(mac)
    if auth_key:
        cfg.auth_key = normalize_auth_key(auth_key)
    try:
        cfg.validate()
    except ValueError as exc:
        raise click.ClickException(
            f"{exc}\nHãy chạy `miband9 extract-key <file.zip> --save` hoặc `miband9 config --mac ... --auth-key ...` trước."
        ) from exc
    return cfg


@click.group()
def main() -> None:
    """Bộ công cụ macOS để tách key từ log Mi Fitness và cài/quản lý app .rpk lên Mi Band 9."""


@main.command("extract-key")
@click.argument("path", type=click.Path(exists=True, path_type=Path))
@click.option("--save", is_flag=True, help="Tự động lưu key & MAC tốt nhất vào ~/.miband9/config.json")
@click.option("--show-full", is_flag=True, help="Hiển thị đầy đủ authKey (mặc định hiển thị đầy đủ để bạn kiểm tra)")
def cmd_extract_key(path: Path, save: bool, show_full: bool) -> None:
    """Đọc file .zip / .log xuất từ Mi Fitness để tách authKey (encryptKey) và MAC."""
    creds = extract_from_path(path)
    if not creds:
        raise click.ClickException(
            "Không tìm thấy encryptKey / authKey / token 32 ký tự hex nào trong file này.\n"
            "Gợi ý: Đảm bảo bạn đã ghép đôi Mi Band 9 trong Mi Fitness và xuất đúng file log (.zip hoặc XiaomiFit.main.log)."
        )

    table = Table(title=f"Kết quả trích xuất từ {path.name}")
    table.add_column("#", justify="right", style="cyan")
    table.add_column("MAC", style="green")
    table.add_column("authKey (32 hex)", style="yellow")
    table.add_column("Model / Tên")
    table.add_column("Nguồn", style="dim")

    for i, c in enumerate(creds, start=1):
        key_display = c.auth_key if show_full or len(creds) <= 5 else c.masked_key
        label = " / ".join(x for x in (c.model, c.device_name) if x) or "-"
        table.add_row(str(i), c.mac or "(chưa thấy MAC)", key_display, label, f"{c.source}:{c.line_no}")

    console.print(table)

    best = creds[0]
    if save:
        cfg = load_config()
        cfg.auth_key = normalize_auth_key(best.auth_key)
        if best.mac:
            cfg.mac = normalize_mac(best.mac)
        if best.device_name or best.model:
            cfg.device_name = best.device_name or best.model
        saved_path = save_config(cfg)
        console.print(f"[bold green]Đã lưu cấu hình vào:[/] {saved_path}")
        if not cfg.mac:
            console.print(
                "[yellow]Lưu ý:[/] Chưa thấy MAC trong log, hãy bổ sung bằng:\n"
                "  miband9 config --mac AA:BB:CC:DD:EE:FF"
            )


@main.command("config")
@click.option("--mac", type=str, help="Địa chỉ Bluetooth MAC của Mi Band 9 (VD: AA:BB:CC:DD:EE:FF)")
@click.option("--auth-key", type=str, help="Chuỗi authKey / encryptKey 32 ký tự hex")
@click.option("--channel", type=int, help="RFCOMM SPP channel (mặc định: 5)")
def cmd_config(mac: Optional[str], auth_key: Optional[str], channel: Optional[int]) -> None:
    """Xem hoặc cập nhật cấu hình MAC / authKey đã lưu."""
    cfg = load_config()
    changed = False
    if mac:
        cfg.mac = normalize_mac(mac)
        changed = True
    if auth_key:
        cfg.auth_key = normalize_auth_key(auth_key)
        changed = True
    if channel is not None:
        cfg.spp_channel = channel
        changed = True

    if changed:
        saved = save_config(cfg)
        console.print(f"[green]Đã cập nhật cấu hình:[/] {saved}")

    console.print(f"[bold]File cấu hình:[/] {get_config_path()}")
    console.print(f"  MAC        : [green]{cfg.mac or '(chưa đặt)'}[/]")
    console.print(f"  authKey    : [yellow]{cfg.auth_key or '(chưa đặt)'}[/]")
    console.print(f"  SPP channel: {cfg.spp_channel}")


@main.command("scan")
@click.option("--timeout", default=6.0, show_default=True, help="Thời gian quét BLE (giây)")
def cmd_scan(timeout: float) -> None:
    """Quét thiết bị Xiaomi / Mi Band xung quanh qua BLE."""
    with console.status(f"Đang quét BLE trong {timeout:.0f}s..."):
        devices = asyncio.run(scan_ble_xiaomi(timeout=timeout))
    if not devices:
        console.print("[yellow]Không thấy thiết bị Xiaomi BLE nào đang quảng bá.[/]")
        console.print("Lưu ý: Kết nối cài app trên Mi Band 9 dùng Bluetooth Classic SPP (ch5) theo địa chỉ MAC trong log Mi Fitness.")
        return
    table = Table(title="Thiết bị Xiaomi BLE tìm thấy")
    table.add_column("Address / UUID (macOS)", style="cyan")
    table.add_column("Tên", style="green")
    table.add_column("RSSI", justify="right")
    for addr, name, rssi in devices:
        table.add_row(addr, name, f"{rssi} dBm")
    console.print(table)


@main.command("inspect")
@click.argument("rpk_path", type=click.Path(exists=True, path_type=Path))
def cmd_inspect(rpk_path: Path) -> None:
    """Xem thông tin manifest.json, kích thước và MD5 của file .rpk."""
    info = inspect_rpk(rpk_path)
    console.print(f"[bold]File   :[/] {info.path.name}")
    console.print(f"[bold]Package:[/] [green]{info.package or '(không có manifest.json)'}[/]")
    console.print(f"[bold]Name   :[/] {info.name or '-'}")
    console.print(f"[bold]Version:[/] {info.version_name or '-'} (code: {info.version_code})")
    console.print(f"[bold]Size   :[/] {info.size:,} bytes ({info.size / 1024:.1f} KB)")
    console.print(f"[bold]MD5    :[/] {info.md5_hex}")


@main.command("info")
@click.option("--mac", type=str, help="Ghi đè MAC")
@click.option("--auth-key", type=str, help="Ghi đè authKey")
def cmd_info(mac: Optional[str], auth_key: Optional[str]) -> None:
    """Kết nối Mi Band 9 và kiểm tra xác thực, pin, firmware."""
    cfg = _resolve_credentials(mac, auth_key)

    async def _run() -> None:
        async with MiBand9Client(cfg.mac, cfg.auth_key, channel=cfg.spp_channel, capability=cfg.capability) as band:
            sys_info = await band.get_system_info()
            console.print("[bold green]Kết nối & xác thực Mi Band 9 thành công![/]")
            if sys_info.battery_level is not None:
                console.print(f"  Pin     : [cyan]{sys_info.battery_level}%[/]")
            if sys_info.firmware:
                console.print(f"  Firmware: {sys_info.firmware}")
            if sys_info.model:
                console.print(f"  Model   : {sys_info.model}")
            if sys_info.serial:
                console.print(f"  Serial  : {sys_info.serial}")

    try:
        asyncio.run(_run())
    except Exception as exc:
        raise click.ClickException(str(exc)) from exc


@main.command("list")
@click.option("--mac", type=str, help="Ghi đè MAC")
@click.option("--auth-key", type=str, help="Ghi đè authKey")
def cmd_list(mac: Optional[str], auth_key: Optional[str]) -> None:
    """Liệt kê các mini-app (.rpk) đang cài trên Mi Band 9."""
    cfg = _resolve_credentials(mac, auth_key)

    async def _run() -> None:
        async with MiBand9Client(cfg.mac, cfg.auth_key, channel=cfg.spp_channel, capability=cfg.capability) as band:
            apps = await band.list_apps()
            if not apps:
                console.print("[yellow]Chưa có mini-app .rpk nào được cài trên Mi Band 9.[/]")
                return
            table = Table(title=f"App đã cài trên Mi Band 9 ({len(apps)})")
            table.add_column("#", justify="right", style="cyan")
            table.add_column("Package ID", style="green")
            table.add_column("Tên hiển thị")
            table.add_column("SHA1", style="dim")
            for i, app in enumerate(apps, start=1):
                table.add_row(str(i), app.package, app.name or "-", app.sha_hex[:16] + "...")
            console.print(table)

    try:
        asyncio.run(_run())
    except Exception as exc:
        raise click.ClickException(str(exc)) from exc


@main.command("install")
@click.argument("rpk_path", type=click.Path(exists=True, path_type=Path))
@click.option("--package", "package_name", type=str, default=None, help="Package ID (tự đọc từ manifest.json nếu bỏ trống)")
@click.option("--delay", default=0.07, show_default=True, help="Độ trễ giữa các chunk (giây)")
@click.option("--mac", type=str, help="Ghi đè MAC")
@click.option("--auth-key", type=str, help="Ghi đè authKey")
def cmd_install(
    rpk_path: Path,
    package_name: Optional[str],
    delay: float,
    mac: Optional[str],
    auth_key: Optional[str],
) -> None:
    """Cài đặt file .rpk lên Mi Band 9."""
    cfg = _resolve_credentials(mac, auth_key)

    async def _run() -> None:
        async with MiBand9Client(cfg.mac, cfg.auth_key, channel=cfg.spp_channel, capability=cfg.capability) as band:
            with Progress(
                TextColumn("[bold blue]{task.description}"),
                BarColumn(),
                TextColumn("{task.completed}/{task.total} chunks"),
                TimeElapsedColumn(),
                console=console,
            ) as progress:
                task_id = progress.add_task(f"Đang nạp {rpk_path.name}", total=None)

                def on_progress(done: int, total: int) -> None:
                    progress.update(task_id, total=total, completed=done)

                res = await band.install_rpk(
                    rpk_path,
                    package_name=package_name,
                    progress_cb=on_progress,
                    chunk_delay=delay,
                )
            console.print(
                f"[bold green]Đã nạp xong![/] package=[cyan]{res['package']}[/] "
                f"({res['size']:,} bytes, {res['chunks']} chunks). "
                "Đợi vài giây rồi chạy `miband9 list` để kiểm tra trên đồng hồ."
            )

    try:
        asyncio.run(_run())
    except Exception as exc:
        raise click.ClickException(str(exc)) from exc


@main.command("uninstall")
@click.argument("package_name", type=str)
@click.option("--mac", type=str, help="Ghi đè MAC")
@click.option("--auth-key", type=str, help="Ghi đè authKey")
def cmd_uninstall(package_name: str, mac: Optional[str], auth_key: Optional[str]) -> None:
    """Gỡ bỏ một mini-app (.rpk) khỏi Mi Band 9 theo Package ID."""
    cfg = _resolve_credentials(mac, auth_key)

    async def _run() -> None:
        async with MiBand9Client(cfg.mac, cfg.auth_key, channel=cfg.spp_channel, capability=cfg.capability) as band:
            await band.uninstall_app(package_name)
            console.print(f"[bold green]Đã gỡ app:[/] {package_name}")

    try:
        asyncio.run(_run())
    except Exception as exc:
        raise click.ClickException(str(exc)) from exc


@main.command("reinstall")
@click.argument("rpk_path", type=click.Path(exists=True, path_type=Path))
@click.option("--package", "package_name", type=str, default=None, help="Package ID (tự đọc từ manifest.json nếu bỏ trống)")
@click.option("--delay", default=0.07, show_default=True, help="Độ trễ giữa các chunk (giây)")
@click.option("--mac", type=str, help="Ghi đè MAC")
@click.option("--auth-key", type=str, help="Ghi đè authKey")
def cmd_reinstall(
    rpk_path: Path,
    package_name: Optional[str],
    delay: float,
    mac: Optional[str],
    auth_key: Optional[str],
) -> None:
    """Gỡ bản cũ (nếu có) rồi cài lại file .rpk mới lên Mi Band 9."""
    cfg = _resolve_credentials(mac, auth_key)
    info = inspect_rpk(rpk_path)
    pkg = (package_name or info.package).strip()
    if not pkg:
        raise click.ClickException("Không tìm thấy 'package' trong manifest.json. Hãy truyền --package.")

    async def _run() -> None:
        async with MiBand9Client(cfg.mac, cfg.auth_key, channel=cfg.spp_channel, capability=cfg.capability) as band:
            apps = await band.list_apps()
            if any(a.package == pkg for a in apps):
                console.print(f"[yellow]Đang gỡ bản cũ của {pkg}...[/]")
                await band.uninstall_app(pkg)
                await asyncio.sleep(1.0)
            with Progress(
                TextColumn("[bold blue]{task.description}"),
                BarColumn(),
                TextColumn("{task.completed}/{task.total} chunks"),
                TimeElapsedColumn(),
                console=console,
            ) as progress:
                task_id = progress.add_task(f"Đang nạp {rpk_path.name}", total=None)

                def on_progress(done: int, total: int) -> None:
                    progress.update(task_id, total=total, completed=done)

                res = await band.install_rpk(
                    rpk_path,
                    package_name=pkg,
                    progress_cb=on_progress,
                    chunk_delay=delay,
                )
            console.print(
                f"[bold green]Đã cài lại xong![/] package=[cyan]{res['package']}[/] ({res['size']:,} bytes)"
            )

    try:
        asyncio.run(_run())
    except Exception as exc:
        raise click.ClickException(str(exc)) from exc


if __name__ == "__main__":
    main()
