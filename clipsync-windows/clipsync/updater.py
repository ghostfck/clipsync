"""In-app GitHub Releases updater for ClipSync Windows with SHA-256 verification."""

from __future__ import annotations

import ctypes
import hashlib
import json
import os
import re
import tempfile
import urllib.error
import urllib.request
from dataclasses import dataclass
from pathlib import Path
from typing import Callable

from . import __version__

GITHUB_REPO = "ghostfck/clipsync"
LATEST_RELEASE_URL = f"https://api.github.com/repos/{GITHUB_REPO}/releases/latest"
ALLOWED_DOWNLOAD_PREFIX = f"https://github.com/{GITHUB_REPO}/releases/download/"
WINDOWS_ASSET_NAME = "ClipSyncSetup.exe"
CHECKSUMS_ASSET_NAME = "SHA256SUMS.txt"
UPDATE_CHECK_INTERVAL_SECONDS = 24 * 60 * 60
USER_AGENT = f"ClipSync-Windows/{__version__}"


class UpdateError(RuntimeError):
    """Raised when checking, downloading, or verifying an update fails."""


@dataclass(frozen=True)
class UpdateInfo:
    tag: str
    version: str
    asset_name: str
    download_url: str
    checksums_url: str | None
    release_url: str
    notes: str = ""
    expected_sha256: str | None = None


def parse_version(version: str) -> tuple[int, ...]:
    """Parse a version/tag like 'v2.1', '2.0.0', or 'v2.1.3-beta' into a numeric tuple."""
    clean = version.strip().lstrip("vV")
    nums = [int(part) for part in re.findall(r"\d+", clean.split("-", 1)[0])]
    if not nums:
        return (0,)
    while len(nums) > 1 and nums[-1] == 0:
        nums.pop()
    return tuple(nums)


def is_newer_version(remote_version: str, current_version: str) -> bool:
    """Return True if remote_version is strictly newer than current_version."""
    return parse_version(remote_version) > parse_version(current_version)


def parse_sha256sums(content: str) -> dict[str, str]:
    """Parse sha256sum output lines ('<hex>  <filename>') into {filename: lowercase_hex}."""
    result: dict[str, str] = {}
    for raw_line in content.splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        parts = line.split(None, 1)
        if len(parts) != 2:
            continue
        digest, name = parts[0].strip().lower(), parts[1].strip().lstrip("*").strip()
        if len(digest) == 64 and all(c in "0123456789abcdef" for c in digest):
            result[Path(name).name] = digest
    return result


def compute_sha256(file_path: Path) -> str:
    hasher = hashlib.sha256()
    with file_path.open("rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            hasher.update(chunk)
    return hasher.hexdigest().lower()


def _http_get_bytes(url: str, timeout: float = 6.0) -> bytes:
    req = urllib.request.Request(
        url,
        headers={
            "User-Agent": USER_AGENT,
            "Accept": "application/vnd.github+json",
        },
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return resp.read()
    except urllib.error.HTTPError as exc:
        raise UpdateError(f"GitHub respondió HTTP {exc.code}.") from exc
    except Exception as exc:
        raise UpdateError(f"Sin conexión con GitHub: {exc}") from exc


def check_for_update(
    current_version: str = __version__,
    timeout: float = 4.0,
) -> UpdateInfo | None:
    """Query GitHub Releases and return UpdateInfo if a newer Windows installer exists."""
    raw = _http_get_bytes(LATEST_RELEASE_URL, timeout=timeout)
    try:
        data = json.loads(raw.decode("utf-8"))
    except Exception as exc:
        raise UpdateError("Respuesta inválida de GitHub Releases.") from exc

    tag = str(data.get("tag_name", "")).strip()
    if not tag:
        return None
    version = tag.lstrip("vV")
    if not is_newer_version(version, current_version):
        return None

    assets = data.get("assets") or []
    download_url = ""
    checksums_url: str | None = None
    expected_sha256: str | None = None
    for asset in assets:
        name = str(asset.get("name", ""))
        url = str(asset.get("browser_download_url", ""))
        if name == WINDOWS_ASSET_NAME and url:
            download_url = url
            raw_digest = str(asset.get("digest", "") or "").strip().lower()
            if raw_digest.startswith("sha256:"):
                hex_part = raw_digest.split(":", 1)[1].strip()
                if len(hex_part) == 64 and all(c in "0123456789abcdef" for c in hex_part):
                    expected_sha256 = hex_part
        elif name == CHECKSUMS_ASSET_NAME and url:
            checksums_url = url

    if not download_url:
        return None

    notes = str(data.get("body", "") or "").strip()
    if not expected_sha256 and notes:
        expected_sha256 = parse_sha256sums(notes).get(WINDOWS_ASSET_NAME)

    return UpdateInfo(
        tag=tag,
        version=version,
        asset_name=WINDOWS_ASSET_NAME,
        download_url=download_url,
        checksums_url=checksums_url,
        release_url=str(data.get("html_url", f"https://github.com/{GITHUB_REPO}/releases")),
        notes=notes,
        expected_sha256=expected_sha256,
    )


def download_and_verify_update(
    info: UpdateInfo,
    on_progress: Callable[[int, int], None] | None = None,
    timeout: float = 20.0,
) -> Path:
    """Download ClipSyncSetup.exe to temp dir and verify SHA-256 (from GitHub digest, release body, or SHA256SUMS.txt)."""
    if not info.download_url.startswith(ALLOWED_DOWNLOAD_PREFIX):
        raise UpdateError("URL de descarga no autorizada.")
    expected = (info.expected_sha256 or "").strip().lower() or None
    if expected is None and (not info.checksums_url or not info.checksums_url.startswith(ALLOWED_DOWNLOAD_PREFIX)):
        raise UpdateError("El release no incluye firma SHA-256 para verificar integridad.")

    target_dir = Path(tempfile.gettempdir()) / "ClipSyncUpdate"
    target_dir.mkdir(parents=True, exist_ok=True)
    safe_tag = re.sub(r"[^a-zA-Z0-9._-]", "_", info.tag)
    target_path = target_dir / f"ClipSyncSetup-{safe_tag}.exe"
    tmp_path = target_path.with_suffix(".exe.part")

    req = urllib.request.Request(info.download_url, headers={"User-Agent": USER_AGENT})
    downloaded = 0
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            total = int(resp.headers.get("Content-Length") or 0)
            with tmp_path.open("wb") as out:
                while True:
                    chunk = resp.read(65536)
                    if not chunk:
                        break
                    out.write(chunk)
                    downloaded += len(chunk)
                    if on_progress is not None:
                        on_progress(downloaded, total)
    except Exception as exc:
        tmp_path.unlink(missing_ok=True)
        raise UpdateError(f"Error descargando actualización: {exc}") from exc

    if expected is None:
        assert info.checksums_url is not None
        try:
            sums_raw = _http_get_bytes(info.checksums_url, timeout=8.0).decode("utf-8", errors="replace")
            sums = parse_sha256sums(sums_raw)
        except Exception as exc:
            tmp_path.unlink(missing_ok=True)
            raise UpdateError(f"No se pudo verificar SHA256SUMS.txt: {exc}") from exc
        expected = sums.get(info.asset_name)

    if not expected:
        tmp_path.unlink(missing_ok=True)
        raise UpdateError("No se encontró la firma SHA-256 del instalador.")
    actual = compute_sha256(tmp_path)
    if actual != expected:
        tmp_path.unlink(missing_ok=True)
        raise UpdateError("El archivo descargado está dañado (SHA-256 no coincide).")

    if target_path.exists():
        target_path.unlink(missing_ok=True)
    tmp_path.replace(target_path)
    return target_path


def launch_installer(installer_path: Path) -> None:
    """Launch the elevated Inno Setup installer cleanly via ShellExecuteW (supports UAC)."""
    if not installer_path.exists():
        raise UpdateError("Instalador no encontrado tras la descarga.")
    args = "/CLOSEAPPLICATIONS /RESTARTAPPLICATIONS"
    if os.name == "nt":
        rc = ctypes.windll.shell32.ShellExecuteW(
            None,
            "runas",
            str(installer_path),
            args,
            str(installer_path.parent),
            1,
        )
        if rc <= 32:
            raise UpdateError(f"No se pudo iniciar el instalador (código {rc}).")
    else:  # pragma: no cover
        raise UpdateError("Solo compatible con Windows.")
