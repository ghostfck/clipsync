"""UDP Broadcast auto-discovery responder (port 45454)."""

from __future__ import annotations

import json
import socket
import threading
from typing import Callable

from .config import DEFAULT_HELLO_UDP_PORT, DISCOVERY_MAGIC, get_local_ip
from .state import AppState

HELLO_INTERVAL_SECONDS = 45.0


class DiscoveryServer:
    """Listens for UDP CLIPSYNC_DISCOVER packets and replies with local server info."""

    def __init__(
        self,
        state: AppState,
        udp_port: int,
        hello_port: int = DEFAULT_HELLO_UDP_PORT,
        on_error: Callable[[str], None] | None = None,
    ) -> None:
        self._state = state
        self._udp_port = udp_port
        self._hello_port = hello_port
        self._on_error = on_error
        self._stop_event = threading.Event()
        self._thread: threading.Thread | None = None
        self._beacon_thread: threading.Thread | None = None
        self._sock: socket.socket | None = None

    def start(self) -> None:
        if self._thread and self._thread.is_alive():
            return
        self._stop_event.clear()

        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        sock.settimeout(0.5)
        try:
            sock.bind(("0.0.0.0", self._udp_port))
        except OSError as exc:
            sock.close()
            msg = (
                f"No se pudo iniciar el autodescubrimiento en UDP {self._udp_port} "
                f"(puerto ocupado o bloqueado): {exc}"
            )
            if self._on_error:
                self._on_error(msg)
            raise RuntimeError(msg) from exc

        self._sock = sock
        self._thread = threading.Thread(target=self._run, name="ClipSync-UDP", daemon=True)
        self._thread.start()
        self._beacon_thread = threading.Thread(
            target=self._run_hello_beacon,
            name="ClipSync-HelloBeacon",
            daemon=True,
        )
        self._beacon_thread.start()

    def stop(self) -> None:
        self._stop_event.set()
        if self._sock is not None:
            try:
                self._sock.close()
            except OSError:
                pass
            self._sock = None
        if self._thread is not None:
            self._thread.join(timeout=1.5)
            self._thread = None
        if self._beacon_thread is not None:
            self._beacon_thread.join(timeout=1.5)
            self._beacon_thread = None

    def announce_now(self) -> None:
        """Broadcast one lightweight pc_hello UDP packet so sleeping phones wake and connect."""
        snap = self._state.snapshot()
        ip = get_local_ip() or snap.local_ip
        if not ip or ip == "127.0.0.1":
            return
        payload = json.dumps(
            {
                "service": "clipsync",
                "type": "pc_hello",
                "version": "2.2",
                "proto": 2,
                "ip": ip,
                "hostname": snap.hostname,
                "port": snap.http_port,
                "pin_required": bool(snap.pin),
            },
            ensure_ascii=False,
        ).encode("utf-8")

        targets = {"255.255.255.255"}
        parts = ip.split(".")
        if len(parts) == 4:
            targets.add(f"{parts[0]}.{parts[1]}.{parts[2]}.255")

        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
            for target_ip in targets:
                try:
                    sock.sendto(payload, (target_ip, self._hello_port))
                except OSError:
                    continue
        finally:
            sock.close()

    def _run_hello_beacon(self) -> None:
        # 3 quick startup announcements so sleeping phones on LAN wake immediately when PC boots
        for delay_sec in (0.3, 1.5, 3.0):
            if self._stop_event.wait(timeout=delay_sec):
                return
            snap = self._state.snapshot()
            if snap.connected_devices:
                break
            self.announce_now()

        # Gentle periodic beacon ONLY while no phone is connected (0 packets once connected)
        while not self._stop_event.wait(timeout=HELLO_INTERVAL_SECONDS):
            snap = self._state.snapshot()
            if snap.server_running and not snap.connected_devices:
                self.announce_now()

    def _run(self) -> None:
        sock = self._sock
        if sock is None:
            return
        while not self._stop_event.is_set():
            try:
                data, addr = sock.recvfrom(1024)
            except socket.timeout:
                continue
            except OSError:
                if not self._stop_event.is_set() and self._on_error:
                    self._on_error("Error de red en el servicio de autodescubrimiento UDP.")
                break

            if data.strip() != DISCOVERY_MAGIC:
                continue

            snap = self._state.snapshot()
            ip = get_local_ip() or snap.local_ip or "127.0.0.1"
            self._state.set_ip(ip if ip != "127.0.0.1" else None)

            payload = json.dumps(
                {
                    "service": "clipsync",
                    "version": "2.2",
                    "proto": 2,
                    "ip": ip,
                    "hostname": snap.hostname,
                    "port": snap.http_port,
                    "pin_required": bool(snap.pin),
                },
                ensure_ascii=False,
            ).encode("utf-8")

            try:
                sock.sendto(payload, addr)
            except OSError:
                continue
