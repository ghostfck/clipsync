"""Thread-safe application state and SHA-256 anti-loop clipboard protection."""

from __future__ import annotations

import hashlib
import threading
import time
from dataclasses import dataclass, field
from enum import Enum
from typing import Callable

from .config import ANTI_LOOP_WINDOW_SECONDS


class ServerStatus(str, Enum):
    ACTIVE = "active"        # Green: server active and ready
    SYNCING = "syncing"      # Blue: briefly sending or receiving text
    SEARCHING = "searching"  # Amber: starting / searching network
    PAUSED = "paused"        # Gray: paused or stopped by user
    ERROR = "error"          # Red: network, port, or clipboard failure


def compute_text_hash(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def compute_bytes_hash(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


class AntiLoopGuard:
    """Prevents infinite clipboard echo loops using SHA-256 + 2-second window."""

    def __init__(self, window_seconds: float = ANTI_LOOP_WINDOW_SECONDS) -> None:
        self._window = window_seconds
        self._lock = threading.Lock()
        self._seen: dict[str, float] = {}

    def _prune_locked(self, now: float) -> None:
        expired = [h for h, ts in self._seen.items() if (now - ts) > self._window]
        for h in expired:
            del self._seen[h]

    def record_hash(self, digest: str) -> str:
        now = time.monotonic()
        with self._lock:
            self._prune_locked(now)
            self._seen[digest] = now
        return digest

    def should_ignore_hash(self, digest: str) -> bool:
        now = time.monotonic()
        with self._lock:
            self._prune_locked(now)
            ts = self._seen.get(digest)
            return ts is not None and (now - ts) <= self._window

    def record(self, text: str) -> str:
        return self.record_hash(compute_text_hash(text))

    def should_ignore(self, text: str) -> bool:
        return self.should_ignore_hash(compute_text_hash(text))

    def record_bytes(self, data: bytes) -> str:
        return self.record_hash(compute_bytes_hash(data))

    def should_ignore_bytes(self, data: bytes) -> bool:
        return self.should_ignore_hash(compute_bytes_hash(data))


@dataclass
class StateSnapshot:
    status: ServerStatus
    local_ip: str | None
    hostname: str
    http_port: int
    udp_port: int
    pin: str
    connected_devices: list[str]
    last_event: str
    last_error: str | None
    server_running: bool


class AppState:
    """Centralized observable state shared across server, tray, clipboard, and UI."""

    def __init__(self, hostname: str, http_port: int, udp_port: int, pin: str = "") -> None:
        self._lock = threading.RLock()
        self._status = ServerStatus.PAUSED
        self._local_ip: str | None = None
        self._hostname = hostname
        self._http_port = http_port
        self._udp_port = udp_port
        self._pin = pin
        self._connected_devices: dict[str, str] = {}
        self._last_event = "ClipSync listo."
        self._last_error: str | None = None
        self._server_running = False
        self._listeners: list[Callable[[StateSnapshot], None]] = []
        self._error_listeners: list[Callable[[str], None]] = []
        self._event_listeners: list[Callable[[str, bool], None]] = []
        self._flash_timer: threading.Timer | None = None

    def subscribe(self, callback: Callable[[StateSnapshot], None]) -> None:
        with self._lock:
            self._listeners.append(callback)

    def subscribe_errors(self, callback: Callable[[str], None]) -> None:
        with self._lock:
            self._error_listeners.append(callback)

    def subscribe_events(self, callback: Callable[[str, bool], None]) -> None:
        with self._lock:
            self._event_listeners.append(callback)

    def snapshot(self) -> StateSnapshot:
        with self._lock:
            return StateSnapshot(
                status=self._status,
                local_ip=self._local_ip,
                hostname=self._hostname,
                http_port=self._http_port,
                udp_port=self._udp_port,
                pin=self._pin,
                connected_devices=list(self._connected_devices.values()),
                last_event=self._last_event,
                last_error=self._last_error,
                server_running=self._server_running,
            )

    def _notify(self) -> None:
        snap = self.snapshot()
        with self._lock:
            listeners = list(self._listeners)
        for cb in listeners:
            try:
                cb(snap)
            except Exception:
                pass

    def set_running(self, running: bool, ip: str | None = None) -> None:
        event_msg: str | None = None
        is_err = False
        with self._lock:
            self._server_running = running
            if ip is not None:
                self._local_ip = ip
            if running:
                self._last_error = None
                self._status = ServerStatus.ACTIVE if self._local_ip else ServerStatus.ERROR
                if self._local_ip:
                    self._last_event = f"Servidor activo en {self._local_ip}:{self._http_port}"
                else:
                    self._last_event = "Sin conexión Wi-Fi o red local detectada."
                    self._last_error = self._last_event
                    is_err = True
            else:
                self._status = ServerStatus.PAUSED
                self._connected_devices.clear()
                self._last_event = "Servidor pausado por el usuario."
            event_msg = self._last_event
        self._notify()
        if event_msg:
            self._emit_event(event_msg, is_err)

    def set_status(self, status: ServerStatus, event: str | None = None) -> None:
        with self._lock:
            self._status = status
            if event:
                self._last_event = event
            if status != ServerStatus.ERROR:
                self._last_error = None
        self._notify()

    def set_ip(self, ip: str | None) -> None:
        notify_err: str | None = None
        recovered_msg: str | None = None
        with self._lock:
            prev_ip = self._local_ip
            self._local_ip = ip
            if self._server_running:
                if ip is None and prev_ip is not None:
                    self._status = ServerStatus.ERROR
                    self._last_error = "Se perdió la conexión Wi-Fi o de red local."
                    self._last_event = self._last_error
                    notify_err = self._last_error
                elif ip is not None and self._status == ServerStatus.ERROR and self._last_error and "Wi-Fi" in self._last_error:
                    self._status = ServerStatus.ACTIVE
                    self._last_error = None
                    self._last_event = f"Red recuperada en {ip}:{self._http_port}"
                    recovered_msg = self._last_event
        self._notify()
        if notify_err:
            self._emit_event(notify_err, True)
            self._emit_error_notification(notify_err)
        elif recovered_msg:
            self._emit_event(recovered_msg, False)

    def set_pin(self, pin: str) -> None:
        with self._lock:
            self._pin = pin.strip()
            self._last_event = "PIN de seguridad activado." if self._pin else "PIN desactivado (acceso directo en LAN)."
            msg = self._last_event
        self._notify()
        self._emit_event(msg, False)

    def register_client(self, client_id: str, label: str) -> None:
        with self._lock:
            self._connected_devices[client_id] = label
            self._last_event = f"Teléfono conectado: {label}"
            msg = self._last_event
        self._notify()
        self._emit_event(msg, False)

    def unregister_client(self, client_id: str) -> None:
        msg: str | None = None
        with self._lock:
            label = self._connected_devices.pop(client_id, None)
            if label:
                self._last_event = f"Teléfono desconectado: {label}"
                msg = self._last_event
        self._notify()
        if msg:
            self._emit_event(msg, False)

    def record_event(self, message: str) -> None:
        with self._lock:
            self._last_event = message
        self._notify()
        self._emit_event(message, False)

    def flash_syncing(self, message: str, duration: float = 1.2) -> None:
        with self._lock:
            if not self._server_running:
                return
            self._status = ServerStatus.SYNCING
            self._last_event = message
            if self._flash_timer is not None:
                self._flash_timer.cancel()
            self._flash_timer = threading.Timer(duration, self._restore_after_flash)
            self._flash_timer.daemon = True
            self._flash_timer.start()
        self._notify()

    def _restore_after_flash(self) -> None:
        with self._lock:
            if self._server_running and self._status == ServerStatus.SYNCING:
                self._status = ServerStatus.ACTIVE if self._local_ip else ServerStatus.ERROR
        self._notify()

    def report_error(self, message: str, notify_user: bool = True) -> None:
        with self._lock:
            self._status = ServerStatus.ERROR
            self._last_error = message
            self._last_event = message
        self._notify()
        self._emit_event(message, True)
        if notify_user:
            self._emit_error_notification(message)

    def _emit_event(self, message: str, is_error: bool) -> None:
        with self._lock:
            callbacks = list(self._event_listeners)
        for cb in callbacks:
            try:
                cb(message, is_error)
            except Exception:
                pass

    def _emit_error_notification(self, message: str) -> None:
        with self._lock:
            callbacks = list(self._error_listeners)
        for cb in callbacks:
            try:
                cb(message)
            except Exception:
                pass
