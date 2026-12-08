"""Windows system tray icon management with dynamic state icons and notifications."""

from __future__ import annotations

import threading
from pathlib import Path
from typing import Callable

import pystray
from PIL import Image, ImageDraw

from .config import APP_NAME, get_assets_dir
from .state import ServerStatus, StateSnapshot

STATUS_LABELS: dict[ServerStatus, str] = {
    ServerStatus.ACTIVE: "Activo y listo",
    ServerStatus.SYNCING: "Sincronizando texto...",
    ServerStatus.SEARCHING: "Buscando red local...",
    ServerStatus.PAUSED: "Pausado",
    ServerStatus.ERROR: "Error de red o servidor",
}

FALLBACK_COLORS: dict[ServerStatus, tuple[int, int, int, int]] = {
    ServerStatus.ACTIVE: (107, 174, 146, 255),     # Salvia  #6BAE92
    ServerStatus.SYNCING: (115, 167, 216, 255),    # Cielo   #73A7D8
    ServerStatus.SEARCHING: (223, 164, 106, 255),  # Durazno #DFA46A
    ServerStatus.PAUSED: (147, 157, 174, 255),     # Niebla  #939DAE
    ServerStatus.ERROR: (218, 127, 133, 255),      # Coral   #DA7F85
}


def _fallback_icon(status: ServerStatus) -> Image.Image:
    img = Image.new("RGBA", (64, 64), (15, 23, 42, 255))
    draw = ImageDraw.Draw(img)
    draw.ellipse([16, 16, 48, 48], fill=FALLBACK_COLORS[status])
    return img


def _load_status_icons() -> dict[ServerStatus, Image.Image]:
    assets_dir: Path = get_assets_dir()
    icons: dict[ServerStatus, Image.Image] = {}
    for status in ServerStatus:
        png = assets_dir / f"tray_{status.value}.png"
        if png.exists():
            try:
                icons[status] = Image.open(png).convert("RGBA")
                continue
            except Exception:
                pass
        icons[status] = _fallback_icon(status)
    return icons


class TrayController:
    """Manages the pystray icon in a dedicated background thread."""

    def __init__(
        self,
        on_open_window: Callable[[], None],
        on_toggle_server: Callable[[], None],
        on_exit: Callable[[], None],
    ) -> None:
        self._on_open_window = on_open_window
        self._on_toggle_server = on_toggle_server
        self._on_exit = on_exit
        self._icons = _load_status_icons()
        self._current_status = ServerStatus.PAUSED
        self._server_running = False
        self._icon: pystray.Icon | None = None
        self._thread: threading.Thread | None = None

    def start(self, initial_snapshot: StateSnapshot) -> None:
        self._current_status = initial_snapshot.status
        self._server_running = initial_snapshot.server_running

        menu = pystray.Menu(
            pystray.MenuItem("Abrir ClipSync", self._handle_open, default=True),
            pystray.MenuItem(
                lambda _: "Pausar servidor" if self._server_running else "Activar servidor",
                self._handle_toggle,
            ),
            pystray.Menu.SEPARATOR,
            pystray.MenuItem(
                lambda _: f"Estado: {STATUS_LABELS[self._current_status]}",
                None,
                enabled=False,
            ),
            pystray.Menu.SEPARATOR,
            pystray.MenuItem("Salir", self._handle_exit),
        )

        self._icon = pystray.Icon(
            name=APP_NAME,
            icon=self._icons[self._current_status],
            title=self._build_tooltip(initial_snapshot),
            menu=menu,
        )
        self._thread = threading.Thread(target=self._icon.run, name="ClipSync-Tray", daemon=True)
        self._thread.start()

    def update(self, snapshot: StateSnapshot) -> None:
        self._current_status = snapshot.status
        self._server_running = snapshot.server_running
        icon = self._icon
        if icon is None:
            return
        try:
            icon.icon = self._icons[snapshot.status]
            icon.title = self._build_tooltip(snapshot)
            icon.update_menu()
        except Exception:
            pass

    def notify_error(self, message: str) -> None:
        icon = self._icon
        if icon is None:
            return
        try:
            icon.notify(message, title=f"{APP_NAME} - Aviso")
        except Exception:
            pass

    def stop(self) -> None:
        icon = self._icon
        if icon is not None:
            try:
                icon.stop()
            except Exception:
                pass
            self._icon = None

    def _build_tooltip(self, snap: StateSnapshot) -> str:
        ip_part = f" ({snap.local_ip}:{snap.http_port})" if snap.local_ip else ""
        return f"{APP_NAME}: {STATUS_LABELS[snap.status]}{ip_part}"

    def _handle_open(self, _icon: pystray.Icon, _item: pystray.MenuItem) -> None:
        self._on_open_window()

    def _handle_toggle(self, _icon: pystray.Icon, _item: pystray.MenuItem) -> None:
        self._on_toggle_server()

    def _handle_exit(self, _icon: pystray.Icon, _item: pystray.MenuItem) -> None:
        self._on_exit()
