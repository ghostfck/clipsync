"""ClipSync Windows entry point: tray-first LAN clipboard server + compact dark GUI."""

from __future__ import annotations

import argparse
import os
import sys
import threading
import time

import win32api
import win32event
import winerror

from clipsync.chunking import split_text_for_android
from clipsync.clipboard_win import WindowsClipboardWatcher
from clipsync.config import (
    MAX_MULTIPART_TOTAL_BYTES,
    get_hostname,
    get_local_ip,
    load_config,
    save_config,
    set_autostart,
)
from clipsync.discovery import DiscoveryServer
from clipsync.history import HistoryStore
from clipsync.image_store import PreparedImage, save_image_file
from clipsync.pins import PinnedStore
from clipsync.server import EmbeddedServer
from clipsync.shizuku_adb import activate_shizuku_via_usb
from clipsync.state import AntiLoopGuard, AppState, ServerStatus, compute_bytes_hash
from clipsync.tray import TrayController
from clipsync.ui import ClipSyncWindow
from clipsync.updater import (
    UPDATE_CHECK_INTERVAL_SECONDS,
    UpdateError,
    UpdateInfo,
    check_for_update,
    download_and_verify_update,
    launch_installer,
)


class ClipSyncApplication:
    def __init__(self, show_window_on_start: bool = False) -> None:
        self._show_on_start = show_window_on_start
        self._cfg = load_config()
        self._state = AppState(
            hostname=get_hostname(),
            http_port=self._cfg.http_port,
            udp_port=self._cfg.udp_port,
            pin=self._cfg.pin,
        )
        self._guard = AntiLoopGuard()
        self._history = HistoryStore(retention=self._cfg.history_retention)
        self._pins = PinnedStore()
        self._stop_watchdog = threading.Event()
        self._toggle_lock = threading.Lock()

        self._clipboard = WindowsClipboardWatcher(
            guard=self._guard,
            on_local_copy=self._handle_local_copy,
            on_local_image=self._handle_local_image,
            on_error=self._handle_error,
        )
        self._server = EmbeddedServer(
            state=self._state,
            guard=self._guard,
            on_remote_text=self._clipboard.inject_remote_text,
            on_error=self._handle_error,
            on_text_received=self._handle_remote_text_logged,
            pinned_store=self._pins,
            on_remote_image=self._clipboard.inject_remote_image,
            on_image_received=self._handle_remote_image_logged,
            resolve_image_path=self._resolve_image_path,
        )
        self._discovery = DiscoveryServer(
            state=self._state,
            udp_port=self._cfg.udp_port,
            on_error=self._handle_error,
        )

        self._tray = TrayController(
            on_open_window=self._open_window,
            on_toggle_server=self._toggle_server_async,
            on_exit=self._quit,
        )
        self._window = ClipSyncWindow(
            initial_snapshot=self._state.snapshot(),
            initial_autostart=self._cfg.auto_start,
            initial_entries=self._history.entries(),
            initial_retention=self._history.retention,
            initial_pins=self._pins.active_items(),
            on_toggle_server=self._toggle_server_async,
            on_toggle_autostart=self._handle_autostart,
            on_save_pin=self._handle_save_pin,
            on_copy_history_text=self._handle_copy_history_text,
            on_copy_history_image=self._handle_copy_history_image,
            on_clear_history_texts=self._handle_clear_texts,
            on_change_retention=self._handle_change_retention,
            on_toggle_pinned_text=self._handle_toggle_pinned_text,
            on_unpin_id=self._handle_unpin_id,
            on_activate_shizuku_usb=self._handle_activate_shizuku_usb,
            on_check_updates=self._handle_check_updates,
            on_install_update=self._handle_install_update,
            on_quit_app=self._quit,
        )

        self._state.subscribe(self._tray.update)
        self._state.subscribe(self._window.update_state)
        self._state.subscribe_errors(self._tray.notify_error)
        self._state.subscribe_events(self._history.add_event)
        self._history.subscribe(self._window.update_history)
        self._pins.subscribe(self._window.update_pins)

    def run(self) -> None:
        self._tray.start(self._state.snapshot())
        self._start_services()

        watchdog = threading.Thread(target=self._network_watchdog, name="ClipSync-NetWatch", daemon=True)
        watchdog.start()

        now = time.time()
        if (now - self._cfg.last_update_check_ts) >= UPDATE_CHECK_INTERVAL_SECONDS:
            self._handle_check_updates(manual=False)

        if self._show_on_start:
            self._window.show()

        try:
            self._window.run()
        finally:
            self._shutdown()

    def _start_services(self) -> None:
        with self._toggle_lock:
            self._state.set_status(ServerStatus.SEARCHING, "Iniciando servidor local...")
            ip = get_local_ip()
            try:
                self._server.start(self._cfg.http_port)
                self._discovery.start()
                self._clipboard.start()
                self._state.set_running(True, ip=ip)
                if ip is None:
                    self._state.report_error(
                        "No se detectó red Wi-Fi ni cable de red. Conéctate al mismo Wi-Fi que tu teléfono."
                    )
            except Exception as exc:
                self._stop_services_locked()
                self._state.report_error(str(exc))

    def _stop_services_locked(self) -> None:
        self._clipboard.stop()
        self._discovery.stop()
        self._server.stop()

    def _stop_services(self) -> None:
        with self._toggle_lock:
            self._stop_services_locked()
            self._state.set_running(False)

    def _toggle_server_async(self) -> None:
        def _worker() -> None:
            if self._state.snapshot().server_running:
                self._stop_services()
            else:
                self._start_services()

        threading.Thread(target=_worker, daemon=True).start()

    def _handle_local_copy(self, text: str) -> None:
        snap = self._state.snapshot()
        if not snap.server_running or not snap.connected_devices:
            return
        byte_len = len(text.encode("utf-8"))
        if byte_len > MAX_MULTIPART_TOTAL_BYTES:
            mb = byte_len / (1024 * 1024)
            limit_mb = MAX_MULTIPART_TOTAL_BYTES // (1024 * 1024)
            self._state.report_error(
                f"Texto de {mb:.1f} MB omitido: supera el límite máximo de {limit_mb} MB.",
                notify_user=True,
            )
            return

        parts = split_text_for_android(text)
        if not parts:
            return

        target = snap.connected_devices[0]
        if len(parts) == 1:
            self._server.broadcast_text(parts[0])
            self._history.add_text("sent", text, peer_label=target)
            self._state.flash_syncing(f"Texto enviado a {target} ({byte_len} bytes).")
        else:
            self._server.broadcast_parts(parts, total_bytes=byte_len)
            self._history.add_text("sent", text, peer_label=f"{target} · {len(parts)} partes")
            kb = byte_len / 1024
            self._state.flash_syncing(
                f"Texto largo enviado a {target} en {len(parts)} partes ({kb:.0f} KB)."
            )

    def _handle_local_image(self, prepared: PreparedImage) -> None:
        snap = self._state.snapshot()
        if not snap.server_running or not snap.connected_devices:
            return
        image_id, file_path = save_image_file(
            prepared.raw_bytes,
            prepared.ext,
            images_dir=self._history.images_dir,
        )
        target = snap.connected_devices[0]
        self._history.add_image(
            kind="sent",
            image_id=image_id,
            image_path=file_path,
            byte_len=len(prepared.raw_bytes),
            width=prepared.width,
            height=prepared.height,
            mime_type=prepared.mime_type,
            peer_label=target,
        )
        self._server.broadcast_image(
            image_id=image_id,
            mime_type=prepared.mime_type,
            ext=prepared.ext,
            width=prepared.width,
            height=prepared.height,
            byte_len=len(prepared.raw_bytes),
            image_hash=compute_bytes_hash(prepared.raw_bytes),
        )
        kb = len(prepared.raw_bytes) / 1024
        self._state.flash_syncing(
            f"Imagen enviada a {target} ({prepared.width}×{prepared.height} · {kb:.0f} KB)."
        )

    def _handle_remote_image_logged(self, prepared: PreparedImage, sender: str) -> str:
        image_id, file_path = save_image_file(
            prepared.raw_bytes,
            prepared.ext,
            images_dir=self._history.images_dir,
        )
        self._history.add_image(
            kind="received",
            image_id=image_id,
            image_path=file_path,
            byte_len=len(prepared.raw_bytes),
            width=prepared.width,
            height=prepared.height,
            mime_type=prepared.mime_type,
            peer_label=sender,
        )
        return image_id

    def _resolve_image_path(self, image_id: str) -> tuple[str, str] | None:
        entry = self._history.get_image_entry(image_id)
        if entry is None or not entry.image_path:
            return None
        if not os.path.exists(entry.image_path):
            return None
        return entry.image_path, entry.mime_type or "image/png"

    def _handle_remote_text_logged(self, text: str, sender: str) -> None:
        self._history.add_text("received", text, peer_label=sender)

    def _handle_copy_history_text(self, text: str) -> None:
        """Copy text from history into local Windows clipboard without re-broadcasting."""
        try:
            self._clipboard.inject_remote_text(text)
        except Exception as exc:
            self._state.report_error(str(exc), notify_user=False)

    def _handle_copy_history_image(self, image_path: str) -> None:
        """Copy an image from history back into Windows clipboard without re-broadcasting."""
        try:
            with open(image_path, "rb") as f:
                raw = f.read()
            self._clipboard.inject_remote_image(raw)
        except Exception as exc:
            self._state.report_error(f"No se pudo copiar la imagen: {exc}", notify_user=False)

    def _handle_clear_texts(self) -> int:
        return self._history.clear_all()

    def _handle_change_retention(self, retention: str) -> None:
        self._cfg.history_retention = retention
        save_config(self._cfg)
        self._history.set_retention(retention)

    def _handle_toggle_pinned_text(self, text: str) -> None:
        self._pins.toggle(text)
        self._server.broadcast_pins(self._pins.all_wire_records())

    def _handle_unpin_id(self, pin_id: str) -> None:
        if self._pins.unpin_by_id(pin_id):
            self._server.broadcast_pins(self._pins.all_wire_records())

    def _handle_activate_shizuku_usb(self) -> tuple[bool, str]:
        ok, msg = activate_shizuku_via_usb()
        if ok:
            self._state.record_event(msg)
        else:
            self._state.report_error(msg, notify_user=False)
        return ok, msg

    def _handle_check_updates(self, manual: bool) -> None:
        def _worker() -> None:
            try:
                info = check_for_update(timeout=4.5 if manual else 3.0)
                self._cfg.last_update_check_ts = time.time()
                try:
                    save_config(self._cfg)
                except Exception:
                    pass
                if info is not None:
                    self._window.show_update_available(info)
                elif manual:
                    self._window.set_update_status("Ya tienes la última versión instalada.", busy=False)
            except UpdateError as exc:
                if manual:
                    self._window.set_update_status(str(exc), busy=False, is_error=True)
            except Exception as exc:
                if manual:
                    self._window.set_update_status(f"Error comprobando actualizaciones: {exc}", busy=False, is_error=True)

        threading.Thread(target=_worker, name="ClipSync-UpdateCheck", daemon=True).start()

    def _handle_install_update(self, info: UpdateInfo) -> None:
        def _worker() -> None:
            try:
                last_pct = -1

                def _on_progress(downloaded: int, total: int) -> None:
                    nonlocal last_pct
                    if total > 0:
                        pct = int((downloaded * 100) / total)
                        if pct != last_pct:
                            last_pct = pct
                            self._window.set_update_status(
                                f"Descargando {info.tag}... {pct}%",
                                progress=downloaded / total,
                                busy=True,
                            )
                    else:
                        mb = downloaded / (1024 * 1024)
                        self._window.set_update_status(
                            f"Descargando {info.tag}... {mb:.1f} MB",
                            progress=0.5,
                            busy=True,
                        )

                self._window.set_update_status(f"Descargando {info.tag}...", progress=0.0, busy=True)
                installer = download_and_verify_update(info, on_progress=_on_progress)
                self._window.set_update_status(
                    f"Verificado (SHA-256 ✓). Iniciando instalador...",
                    progress=1.0,
                    busy=True,
                )
                launch_installer(installer)
                self._quit()
            except UpdateError as exc:
                self._window.set_update_status(str(exc), busy=False, is_error=True)
            except Exception as exc:
                self._window.set_update_status(f"No se pudo actualizar: {exc}", busy=False, is_error=True)

        threading.Thread(target=_worker, name="ClipSync-UpdateInstall", daemon=True).start()

    def _handle_error(self, message: str) -> None:
        self._state.report_error(message, notify_user=True)

    def _handle_autostart(self, enabled: bool) -> None:
        ok, err = set_autostart(enabled)
        if ok:
            self._cfg.auto_start = enabled
            save_config(self._cfg)
            msg = "Inicio automático con Windows activado." if enabled else "Inicio automático desactivado."
            self._state.record_event(msg)
        elif err:
            self._state.report_error(err)

    def _handle_save_pin(self, pin: str) -> None:
        self._cfg.pin = pin
        save_config(self._cfg)
        self._state.set_pin(pin)

    def _network_watchdog(self) -> None:
        tick = 0
        while not self._stop_watchdog.wait(timeout=8.0):
            ip = get_local_ip()
            self._state.set_ip(ip)
            tick += 1
            if tick % 15 == 0:
                self._history.prune_expired()

    def _open_window(self) -> None:
        self._window.show()

    def _quit(self) -> None:
        self._stop_watchdog.set()
        self._window.close_forever()

    def _shutdown(self) -> None:
        self._stop_watchdog.set()
        self._stop_services()
        self._history.on_app_close()
        self._tray.stop()


def _acquire_single_instance_mutex():
    mutex = win32event.CreateMutex(None, False, "Local\\ClipSyncWindowsSingleInstance")
    if win32api.GetLastError() == winerror.ERROR_ALREADY_EXISTS:
        return None
    return mutex


def _ensure_stdio_streams() -> None:
    """In PyInstaller --noconsole builds sys.stdout/stderr are None; bind them to os.devnull."""
    if sys.stdout is None:
        sys.stdout = open(os.devnull, "w", encoding="utf-8")
    if sys.stderr is None:
        sys.stderr = open(os.devnull, "w", encoding="utf-8")


def main() -> None:
    _ensure_stdio_streams()
    parser = argparse.ArgumentParser(description="ClipSync para Windows")
    parser.add_argument("--show", action="store_true", help="Mostrar la ventana al iniciar")
    args = parser.parse_args()

    mutex = _acquire_single_instance_mutex()
    if mutex is None:
        sys.exit(0)

    app = ClipSyncApplication(show_window_on_start=args.show)
    app.run()


if __name__ == "__main__":
    main()
