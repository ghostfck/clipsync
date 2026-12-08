"""One-click USB ADB helper to start Shizuku on a connected Android phone."""

from __future__ import annotations

import os
import shutil
import subprocess
import sys
import time
from pathlib import Path

SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
SHIZUKU_START_SCRIPT = "/storage/emulated/0/Android/data/moe.shizuku.privileged.api/start.sh"


def find_adb_executable() -> Path | None:
    """Locate adb.exe from PATH, bundled folder, Android SDK, or common Windows locations."""
    from_path = shutil.which("adb")
    if from_path and Path(from_path).is_file():
        return Path(from_path)

    candidates: list[Path] = []
    exe_dir = Path(sys.executable).resolve().parent
    candidates.append(exe_dir / "platform-tools" / "adb.exe")
    candidates.append(exe_dir / "adb.exe")

    for env_var in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        val = os.environ.get(env_var)
        if val:
            candidates.append(Path(val) / "platform-tools" / "adb.exe")

    local_app = os.environ.get("LOCALAPPDATA")
    if local_app:
        candidates.append(Path(local_app) / "Android" / "Sdk" / "platform-tools" / "adb.exe")

    candidates.append(Path.home() / "scoop" / "shims" / "adb.exe")
    candidates.append(Path("C:/platform-tools/adb.exe"))

    for path in candidates:
        if path.is_file():
            return path
    return None


def _run_adb(adb: Path, args: list[str], timeout: float = 15.0) -> tuple[int, str, str]:
    creationflags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
    proc = subprocess.run(
        [str(adb), *args],
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=timeout,
        creationflags=creationflags,
    )
    return proc.returncode, (proc.stdout or "").strip(), (proc.stderr or "").strip()


def parse_adb_devices(output: str) -> list[tuple[str, str]]:
    """Parse ``adb devices`` output into a list of (serial, state) pairs."""
    devices: list[tuple[str, str]] = []
    for raw_line in output.splitlines():
        line = raw_line.strip()
        if not line or line.lower().startswith("list of devices") or line.startswith("*"):
            continue
        parts = line.split()
        if len(parts) >= 2:
            devices.append((parts[0], parts[1]))
    return devices


def _resolve_libshizuku_path(adb: Path, serial: str) -> str | None:
    """Fallback: find libshizuku.so inside the installed Shizuku package if start.sh is missing."""
    code, out, _ = _run_adb(adb, ["-s", serial, "shell", "pm", "path", SHIZUKU_PACKAGE])
    if code != 0 or not out:
        return None
    first_apk = ""
    for line in out.splitlines():
        line = line.strip()
        if line.startswith("package:"):
            first_apk = line[len("package:") :].strip()
            break
    if not first_apk:
        return None
    apk_dir = first_apk.rsplit("/", 1)[0]
    for abi in ("arm64", "arm", "x86_64", "x86"):
        candidate = f"{apk_dir}/lib/{abi}/libshizuku.so"
        c_code, c_out, _ = _run_adb(adb, ["-s", serial, "shell", "test", "-f", candidate, "&&", "echo", "OK"])
        if c_code == 0 and "OK" in c_out:
            return candidate
    return None


def _is_shizuku_server_running(adb: Path, serial: str) -> str | None:
    """Return the running shizuku_server PID string if alive, else None."""
    p_code, p_out, _ = _run_adb(adb, ["-s", serial, "shell", "pidof", "shizuku_server"], timeout=8.0)
    if p_code == 0 and p_out.strip():
        return p_out.strip().split()[0]
    return None


def activate_shizuku_via_usb(adb_path: Path | None = None) -> tuple[bool, str]:
    """Start Shizuku on the first authorized USB-connected Android device.

    Prioritizes the modern Shizuku v13.5+ native ``libshizuku.so`` binary (falling back to
    legacy ``start.sh`` if needed) and always verifies ``pidof shizuku_server`` before
    reporting success.

    Returns ``(ok, human_message_es)``.
    """
    adb = adb_path or find_adb_executable()
    if adb is None:
        return (
            False,
            "No se encontró ADB (adb.exe). Instala Android Platform-Tools o Android Studio en esta PC.",
        )

    try:
        code, out, err = _run_adb(adb, ["devices"], timeout=12.0)
    except subprocess.TimeoutExpired:
        return False, "ADB tardó demasiado en responder. Reintenta reconectando el cable USB."
    except Exception as exc:
        return False, f"Error ejecutando ADB: {exc}"

    if code != 0:
        detail = err or out or "error desconocido"
        return False, f"ADB falló al listar dispositivos: {detail}"

    devices = parse_adb_devices(out)
    if not devices:
        return (
            False,
            "No se detectó ningún teléfono por USB. Conecta el cable y activa 'Depuración USB'.",
        )

    authorized = [serial for serial, st in devices if st == "device"]
    if not authorized:
        if any(st == "unauthorized" for _, st in devices):
            return (
                False,
                "Teléfono sin autorizar. Acepta 'Permitir depuración USB' en la pantalla del teléfono y reintenta.",
            )
        return (
            False,
            "El teléfono aparece desconectado (offline). Desconecta y reconecta el cable USB.",
        )

    serial = authorized[0]

    try:
        pm_code, pm_out, _ = _run_adb(adb, ["-s", serial, "shell", "pm", "path", SHIZUKU_PACKAGE])
        if pm_code != 0 or "package:" not in pm_out:
            return (
                False,
                "No se encontró Shizuku instalado en tu teléfono. Instala la app Shizuku primero.",
            )

        last_output = ""

        # 1. Modern Shizuku v13.5+: execute native libshizuku.so directly (avoids stale start.sh crashes)
        lib_path = _resolve_libshizuku_path(adb, serial)
        if lib_path:
            s_code, s_out, s_err = _run_adb(
                adb,
                ["-s", serial, "shell", lib_path],
                timeout=15.0,
            )
            last_output = (s_err or s_out).strip()
            time.sleep(1.2)
            pid = _is_shizuku_server_running(adb, serial)
            if pid:
                return (
                    True,
                    f"Shizuku activado por USB correctamente (PID {pid}). Ya puedes desconectar el cable.",
                )

        # 2. Legacy fallback: official start.sh script (older Shizuku versions)
        s_code, s_out, s_err = _run_adb(
            adb,
            ["-s", serial, "shell", "sh", SHIZUKU_START_SCRIPT],
            timeout=15.0,
        )
        if s_err or s_out:
            last_output = (s_err or s_out).strip()

        time.sleep(1.2)
        pid = _is_shizuku_server_running(adb, serial)
        if pid:
            return (
                True,
                f"Shizuku activado por USB correctamente (PID {pid}). Ya puedes desconectar el cable.",
            )

        short_err = (last_output or f"código {s_code}").splitlines()[-1][:140]
        return (
            False,
            f"Shizuku no quedó en ejecución tras el arranque ({short_err}). Abre Shizuku una vez e inténtalo de nuevo.",
        )
    except subprocess.TimeoutExpired:
        return False, "Tiempo agotado al activar Shizuku. Verifica que la pantalla esté desbloqueada."
    except Exception as exc:
        return False, f"Error activando Shizuku por USB: {exc}"
