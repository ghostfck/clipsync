"""Configuration persistence, LAN IP detection, resource paths, and Windows autostart."""

from __future__ import annotations

import json
import os
import socket
import sys
from dataclasses import dataclass
from pathlib import Path

from .crypto import dpapi_protect_str, dpapi_unprotect_str, generate_default_pin

try:
    import winreg
except ImportError:  # pragma: no cover - non-Windows fallback
    winreg = None  # type: ignore[assignment]

APP_NAME = "ClipSync"
DEFAULT_HTTP_PORT = 45455
DEFAULT_UDP_PORT = 45454
DEFAULT_HELLO_UDP_PORT = 45456
DISCOVERY_MAGIC = b"CLIPSYNC_DISCOVER"
MAX_TEXT_BYTES = 409600  # 400 KB UTF-8 safe single-clip limit
MAX_SINGLE_UTF16_UNITS = 409600  # ~800 KB in Android Binder UTF-16
CHUNK_TARGET_BYTES = 380000  # ~371 KB UTF-8 per auto-split part
CHUNK_TARGET_UTF16_UNITS = 380000  # ~742 KB Binder UTF-16 per auto-split part
MAX_MULTIPART_TOTAL_BYTES = 5 * 1024 * 1024  # 5 MB max auto-split send (~14 parts)
MAX_IMAGE_BYTES = 25 * 1024 * 1024  # 25 MB max per image
MAX_HISTORY_IMAGE_BYTES = 250 * 1024 * 1024  # 250 MB total image history cap
ANTI_LOOP_WINDOW_SECONDS = 2.0
RUN_REG_PATH = r"Software\Microsoft\Windows\CurrentVersion\Run"


@dataclass
class AppConfig:
    http_port: int = DEFAULT_HTTP_PORT
    udp_port: int = DEFAULT_UDP_PORT
    pin: str = ""
    auto_start: bool = False
    history_retention: str = "daily"
    last_update_check_ts: float = 0.0


def get_config_dir() -> Path:
    base = os.environ.get("APPDATA")
    if base:
        path = Path(base) / APP_NAME
    else:
        path = Path.home() / f".{APP_NAME.lower()}"
    path.mkdir(parents=True, exist_ok=True)
    return path


def get_config_path() -> Path:
    return get_config_dir() / "config.json"


def get_images_dir() -> Path:
    path = get_config_dir() / "images"
    path.mkdir(parents=True, exist_ok=True)
    return path


def load_config() -> AppConfig:
    path = get_config_path()
    cfg = AppConfig()
    migrated_plaintext_pin = False
    if path.exists():
        try:
            raw = json.loads(path.read_text(encoding="utf-8"))
            cfg.http_port = int(raw.get("http_port", DEFAULT_HTTP_PORT))
            cfg.udp_port = int(raw.get("udp_port", DEFAULT_UDP_PORT))
            if "pin_dpapi" in raw:
                token = str(raw.get("pin_dpapi", "") or "").strip()
                try:
                    cfg.pin = dpapi_unprotect_str(token).strip() if token else ""
                except Exception:
                    cfg.pin = ""
            elif "pin" in raw:
                cfg.pin = str(raw.get("pin", "")).strip()
                migrated_plaintext_pin = True
            cfg.auto_start = bool(raw.get("auto_start", False))
            cfg.history_retention = str(raw.get("history_retention", "daily")).strip() or "daily"
            cfg.last_update_check_ts = float(raw.get("last_update_check_ts", 0.0) or 0.0)
        except Exception:
            pass
    else:
        # First-run setup: generate a 6-digit PIN automatically so LAN sync is encrypted by default
        cfg.pin = generate_default_pin()
        try:
            save_config(cfg)
        except Exception:
            pass
    if migrated_plaintext_pin:
        try:
            save_config(cfg)
        except Exception:
            pass
    cfg.auto_start = is_autostart_enabled()
    return cfg


def save_config(cfg: AppConfig) -> None:
    path = get_config_path()
    clean_pin = cfg.pin.strip()
    payload = {
        "http_port": cfg.http_port,
        "udp_port": cfg.udp_port,
        "pin_dpapi": dpapi_protect_str(clean_pin) if clean_pin else "",
        "auto_start": cfg.auto_start,
        "history_retention": cfg.history_retention,
        "last_update_check_ts": cfg.last_update_check_ts,
    }
    path.write_text(json.dumps(payload, indent=2, ensure_ascii=False), encoding="utf-8")


def get_assets_dir() -> Path:
    """Resolve the bundled assets directory in both dev and PyInstaller builds."""
    if getattr(sys, "frozen", False):
        meipass = getattr(sys, "_MEIPASS", None)
        if meipass:
            candidate = Path(meipass) / "assets"
            if candidate.exists():
                return candidate
        return Path(sys.executable).resolve().parent / "assets"
    return Path(__file__).resolve().parent.parent / "assets"


def get_local_ip() -> str | None:
    """Detect the active LAN IPv4 address without sending internet traffic."""
    probes = [("192.168.1.1", 80), ("10.0.0.1", 80), ("8.8.8.8", 80)]
    for host, port in probes:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            sock.settimeout(0.2)
            sock.connect((host, port))
            ip = sock.getsockname()[0]
            if ip and not ip.startswith("127.") and not ip.startswith("169.254."):
                return ip
        except OSError:
            continue
        finally:
            sock.close()

    try:
        hostname_ip = socket.gethostbyname(socket.gethostname())
        if hostname_ip and not hostname_ip.startswith("127.") and not hostname_ip.startswith("169.254."):
            return hostname_ip
    except OSError:
        pass
    return None


def get_hostname() -> str:
    try:
        return socket.gethostname()
    except OSError:
        return "Windows-PC"


def _get_autostart_command() -> str:
    if getattr(sys, "frozen", False):
        return f'"{Path(sys.executable).resolve()}"'
    pythonw = Path(sys.executable).with_name("pythonw.exe")
    exe = pythonw if pythonw.exists() else Path(sys.executable)
    run_script = Path(__file__).resolve().parent.parent / "run.py"
    return f'"{exe}" "{run_script}"'


def is_autostart_enabled() -> bool:
    if winreg is None:
        return False
    try:
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, RUN_REG_PATH, 0, winreg.KEY_READ) as key:
            winreg.QueryValueEx(key, APP_NAME)
            return True
    except OSError:
        return False


def set_autostart(enabled: bool) -> tuple[bool, str | None]:
    if winreg is None:
        return False, "El inicio automático solo está disponible en Windows."
    try:
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, RUN_REG_PATH, 0, winreg.KEY_SET_VALUE) as key:
            if enabled:
                winreg.SetValueEx(key, APP_NAME, 0, winreg.REG_SZ, _get_autostart_command())
            else:
                try:
                    winreg.DeleteValue(key, APP_NAME)
                except FileNotFoundError:
                    pass
        return True, None
    except OSError as exc:
        return False, f"No se pudo actualizar el inicio con Windows: {exc}"
