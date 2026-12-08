"""Polished dark-mode CustomTkinter window for ClipSync Windows with fast native-card activity log."""

from __future__ import annotations

from concurrent.futures import ThreadPoolExecutor
import os
import queue
import tkinter as tk
import tkinter.font as tkfont
from pathlib import Path
from typing import Callable

import customtkinter as ctk
from PIL import Image, ImageDraw, ImageOps, ImageTk

from . import __version__
from .config import APP_NAME, get_assets_dir
from .history import (
    LogEntry,
    RETENTION_KEY_TO_LABEL,
    RETENTION_LABEL_TO_KEY,
    RETENTION_OPTIONS,
)
from .pins import PinnedItem, pin_id_for_text
from .state import ServerStatus, StateSnapshot
from .updater import UpdateInfo

STATUS_VISUALS: dict[ServerStatus, tuple[str, str]] = {
    ServerStatus.ACTIVE: ("#86C8AB", "Activo y listo"),
    ServerStatus.SYNCING: ("#8BBBE6", "Sincronizando..."),
    ServerStatus.SEARCHING: ("#EAB985", "Buscando red..."),
    ServerStatus.PAUSED: ("#A8B2C2", "Pausado"),
    ServerStatus.ERROR: ("#E89A9F", "Error de red"),
}

PREVIEW_LIMIT = 110
EXPANDED_LIMIT = 4000
PAGE_SIZE = 20
MAX_THUMB_CACHE = 48


def _render_clipboard_pil(
    size_px: int = 16,
    color: tuple[int, int, int, int] = (226, 232, 240, 255),
) -> Image.Image:
    """Render a crisp minimalist clipboard icon (4x supersampled)."""
    s = 64
    img = Image.new("RGBA", (s, s), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    d.rounded_rectangle([12, 14, 52, 58], radius=8, outline=color, width=5)
    d.rounded_rectangle([22, 6, 42, 20], radius=5, fill=(21, 31, 50, 255), outline=color, width=5)
    d.line([(22, 32), (42, 32)], fill=color, width=4)
    d.line([(22, 43), (36, 43)], fill=color, width=4)
    return img.resize((size_px, size_px), Image.Resampling.LANCZOS)


def _render_check_pil(
    size_px: int = 16,
    color: tuple[int, int, int, int] = (34, 197, 94, 255),
) -> Image.Image:
    s = 64
    img = Image.new("RGBA", (s, s), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    d.line([(12, 34), (27, 48), (52, 18)], fill=color, width=7, joint="curve")
    return img.resize((size_px, size_px), Image.Resampling.LANCZOS)


def _render_pin_pil(size_px: int = 16, active: bool = False) -> Image.Image:
    """Render a crisp minimalist push-pin icon (amber when pinned, slate when unpinned)."""
    color = (245, 158, 11, 255) if active else (148, 163, 184, 255)
    s = 64
    img = Image.new("RGBA", (s, s), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    if active:
        d.polygon([(20, 12), (44, 12), (40, 28), (48, 36), (16, 36), (24, 28)], fill=color)
    else:
        d.polygon([(20, 12), (44, 12), (40, 28), (48, 36), (16, 36), (24, 28)], outline=color, width=5)
    d.line([(32, 36), (32, 56)], fill=color, width=5)
    return img.resize((size_px, size_px), Image.Resampling.LANCZOS)


def _format_body_preview(full_text: str, is_expanded: bool) -> tuple[str, bool]:
    """Return (display_text, is_long) without mutating the source text."""
    compact_single = " ".join(full_text.splitlines()).strip()
    is_long = len(full_text) > PREVIEW_LIMIT or ("\n" in full_text.strip())
    if is_expanded:
        if len(full_text) > EXPANDED_LIMIT:
            shown = (
                full_text[:EXPANDED_LIMIT]
                + "\n… (vista previa limitada; usa el icono de portapapeles para copiar todo)"
            )
        else:
            shown = full_text
    else:
        if len(compact_single) > PREVIEW_LIMIT:
            shown = compact_single[:PREVIEW_LIMIT].rstrip() + "…"
        elif is_long:
            shown = compact_single + "…"
        else:
            shown = full_text
    return shown, is_long


def _decode_thumbnail_pil(image_path: str, max_w: int, max_h: int) -> Image.Image | None:
    try:
        with Image.open(image_path) as opened:
            thumb = ImageOps.exif_transpose(opened).convert("RGBA")
            thumb.thumbnail((max_w, max_h), Image.Resampling.LANCZOS)
            return thumb
    except Exception:
        return None


def _format_bytes(byte_len: int) -> str:
    if byte_len >= 1024 * 1024:
        return f"{byte_len / (1024 * 1024):.1f} MB"
    if byte_len >= 1024:
        return f"{byte_len / 1024:.1f} KB"
    return f"{byte_len} B"


class ClipSyncWindow:
    """Polished dark-mode control window with expandable clipboard/event log; starts in tray."""

    def __init__(
        self,
        initial_snapshot: StateSnapshot,
        initial_autostart: bool,
        initial_entries: list[LogEntry],
        initial_retention: str,
        initial_pins: list[PinnedItem],
        on_toggle_server: Callable[[], None],
        on_toggle_autostart: Callable[[bool], None],
        on_save_pin: Callable[[str], None],
        on_copy_history_text: Callable[[str], None],
        on_copy_history_image: Callable[[str], None] | None,
        on_clear_history_texts: Callable[[], int | None],
        on_change_retention: Callable[[str], None],
        on_toggle_pinned_text: Callable[[str], None],
        on_unpin_id: Callable[[str], None],
        on_activate_shizuku_usb: Callable[[], tuple[bool, str]] | None = None,
        on_check_updates: Callable[[bool], None] | None = None,
        on_install_update: Callable[[UpdateInfo], None] | None = None,
        on_quit_app: Callable[[], None] = lambda: None,
    ) -> None:
        self._on_toggle_server = on_toggle_server
        self._on_toggle_autostart = on_toggle_autostart
        self._on_save_pin = on_save_pin
        self._on_copy_history_text = on_copy_history_text
        self._on_copy_history_image = on_copy_history_image
        self._on_clear_history_texts = on_clear_history_texts
        self._on_change_retention = on_change_retention
        self._on_toggle_pinned_text = on_toggle_pinned_text
        self._on_unpin_id = on_unpin_id
        self._on_activate_shizuku_usb = on_activate_shizuku_usb
        self._on_check_updates = on_check_updates
        self._on_install_update = on_install_update
        self._on_quit_app = on_quit_app
        self._pending_update: UpdateInfo | None = None
        self._update_banner_visible = False
        self._ui_queue: queue.Queue[Callable[[], None]] = queue.Queue()

        self._entries: list[LogEntry] = list(initial_entries)
        self._pins: list[PinnedItem] = list(initial_pins)
        self._active_tab: str = "log"  # "log" | "pins"
        self._expanded_ids: set[str] = set()
        self._visible_limit: int = PAGE_SIZE
        self._is_visible: bool = False
        self._dirty_log: bool = True
        self._dirty_pins: bool = True
        self._dirty_snapshot: StateSnapshot | None = None
        self._settings_visible = False

        # Persistent tab containers, in-place widget registries & async thumbnail cache
        self._log_container: tk.Frame | None = None
        self._pins_container: tk.Frame | None = None
        self._rendered_log_ids: list[str] = []
        self._text_widgets: dict[str, tuple[tk.Label, tk.Label | None, str]] = {}
        self._pin_buttons_by_id: dict[str, list[tk.Label]] = {}
        self._load_more_btn: tk.Label | None = None
        self._thumb_cache: dict[tuple[str, int], ImageTk.PhotoImage] = {}
        self._thumb_inflight: dict[tuple[str, int], list[tk.Label]] = {}
        self._thumb_executor = ThreadPoolExecutor(max_workers=2, thread_name_prefix="ClipSync-Thumb")
        self._clear_btn_reset_id: str | None = None
        self._resize_after_id: str | None = None
        self._last_wrap_width: int = 0

        ctk.set_appearance_mode("dark")
        ctk.set_default_color_theme("dark-blue")

        self.root = ctk.CTk()
        self.root.title(APP_NAME)
        self.root.geometry("480x640")
        self.root.minsize(440, 520)
        self.root.configure(fg_color="#0B1120")

        try:
            self._scale = max(1.0, float(ctk.ScalingTracker.get_widget_scaling(self.root)))
        except Exception:
            self._scale = 1.0

        assets_dir = get_assets_dir()
        self._header_logos: dict[ServerStatus, ctk.CTkImage] = {}
        self._taskbar_icos: dict[ServerStatus, Path] = {}
        self._last_icon_status: ServerStatus | None = None
        for st in ServerStatus:
            logo_png = assets_dir / f"logo_{st.value}.png"
            if logo_png.exists():
                try:
                    with Image.open(logo_png) as im:
                        rgba = im.convert("RGBA")
                    self._header_logos[st] = ctk.CTkImage(light_image=rgba, dark_image=rgba, size=(32, 32))
                except Exception:
                    pass
            tb_ico = assets_dir / f"taskbar_{st.value}.ico"
            if tb_ico.exists():
                self._taskbar_icos[st] = tb_ico

        ico = assets_dir / "clipsync.ico"
        if ico.exists():
            try:
                self.root.iconbitmap(str(ico))
            except Exception:
                pass

        # Pre-allocate shared native Tk fonts & icons once (zero per-card font leaks)
        s = self._scale
        self._f_card_title = tkfont.Font(root=self.root, family="Segoe UI", size=-round(11 * s), weight="bold")
        self._f_card_meta = tkfont.Font(root=self.root, family="Consolas", size=-round(10 * s))
        self._f_card_body = tkfont.Font(root=self.root, family="Segoe UI", size=-round(12 * s))
        self._f_card_hint = tkfont.Font(root=self.root, family="Segoe UI", size=-round(10 * s))
        self._f_event_time = tkfont.Font(root=self.root, family="Consolas", size=-round(11 * s))
        self._f_event_dot = tkfont.Font(root=self.root, family="Segoe UI", size=-round(9 * s))
        self._f_event_text = tkfont.Font(root=self.root, family="Segoe UI", size=-round(11 * s))
        self._f_btn_small = tkfont.Font(root=self.root, family="Segoe UI", size=-round(10 * s), weight="bold")
        self._f_empty = tkfont.Font(root=self.root, family="Segoe UI", size=-round(12 * s))

        icon_px = max(16, round(16 * s))
        self._clip_icon_tk = ImageTk.PhotoImage(_render_clipboard_pil(icon_px), master=self.root)
        self._check_icon_tk = ImageTk.PhotoImage(_render_check_pil(icon_px), master=self.root)
        self._pin_idle_icon_tk = ImageTk.PhotoImage(_render_pin_pil(icon_px, active=False), master=self.root)
        self._pin_active_icon_tk = ImageTk.PhotoImage(_render_pin_pil(icon_px, active=True), master=self.root)

        # Clicking X hides back to system tray instead of killing the server
        self.root.protocol("WM_DELETE_WINDOW", self.hide)
        self._build_layout(initial_autostart, initial_snapshot.pin, initial_retention)
        self.root.bind("<Escape>", lambda _e: self._close_settings_view() if self._settings_visible else None)
        self._apply_snapshot(initial_snapshot)
        self._refresh_tab_buttons()

        # Start minimized in tray; defer list rendering until window is actually opened
        self.root.bind("<Configure>", self._on_root_configure)
        self.root.withdraw()
        self.root.after(40, self._drain_queue)

    def _build_layout(self, initial_autostart: bool, initial_pin: str, initial_retention: str) -> None:
        pad = {"padx": 16}

        # Primary Home View container
        self._main_view = ctk.CTkFrame(self.root, fg_color="transparent")
        self._main_view.pack(fill="both", expand=True)

        # Top Header
        header = ctk.CTkFrame(self._main_view, fg_color="transparent")
        header.pack(fill="x", pady=(14, 8), **pad)

        title_col = ctk.CTkFrame(header, fg_color="transparent")
        title_col.pack(side="left")

        self._header_logo_label = ctk.CTkLabel(
            title_col,
            text="",
            image=self._header_logos.get(ServerStatus.SYNCING),
            width=32,
            height=32,
        )
        if self._header_logos:
            self._header_logo_label.pack(side="left", padx=(0, 10))

        ctk.CTkLabel(
            title_col,
            text="ClipSync",
            font=ctk.CTkFont(size=22, weight="bold"),
            text_color="#F8FAFC",
        ).pack(side="left")

        self._status_pill = ctk.CTkLabel(
            header,
            text="  ●  Iniciando",
            font=ctk.CTkFont(size=12, weight="bold"),
            fg_color="#151F32",
            text_color="#94A3B8",
            corner_radius=14,
            padx=12,
            pady=5,
        )
        self._status_pill.pack(side="right")

        # Connection Status + Action Row Card
        card = ctk.CTkFrame(
            self._main_view,
            fg_color="#151F32",
            border_color="#263248",
            border_width=1,
            corner_radius=14,
        )
        card.pack(fill="x", pady=(2, 10), **pad)

        top_info = ctk.CTkFrame(card, fg_color="transparent")
        top_info.pack(fill="x", padx=14, pady=(12, 8))

        info_col = ctk.CTkFrame(top_info, fg_color="transparent")
        info_col.pack(side="left", fill="x", expand=True)

        self._ip_label = ctk.CTkLabel(
            info_col,
            text="IP local: detectando...",
            font=ctk.CTkFont(size=13, weight="bold"),
            text_color="#F1F5F9",
            anchor="w",
        )
        self._ip_label.pack(fill="x")

        self._phone_label = ctk.CTkLabel(
            info_col,
            text="Esperando teléfono en Wi-Fi...",
            font=ctk.CTkFont(size=12),
            text_color="#94A3B8",
            anchor="w",
        )
        self._phone_label.pack(fill="x", pady=(2, 0))

        action_row = ctk.CTkFrame(card, fg_color="transparent")
        action_row.pack(fill="x", padx=14, pady=(2, 12))

        self._toggle_btn = ctk.CTkButton(
            action_row,
            text="Pausar servidor",
            height=34,
            corner_radius=9,
            font=ctk.CTkFont(size=12, weight="bold"),
            fg_color="#2563EB",
            hover_color="#1D4ED8",
            command=self._on_toggle_server,
        )
        self._toggle_btn.pack(side="left", fill="x", expand=True, padx=(0, 8))

        self._settings_btn = ctk.CTkButton(
            action_row,
            text="Ajustes",
            width=96,
            height=34,
            corner_radius=9,
            font=ctk.CTkFont(size=12, weight="bold"),
            fg_color="#1E293B",
            hover_color="#334155",
            text_color="#CBD5E1",
            command=self._open_settings_view,
        )
        self._settings_btn.pack(side="right")

        # Subtle Update Banner (hidden until a newer version is found)
        self._update_banner = ctk.CTkFrame(
            self._main_view,
            fg_color="#10253A",
            border_color="#1D4ED8",
            border_width=1,
            corner_radius=12,
        )
        banner_top = ctk.CTkFrame(self._update_banner, fg_color="transparent")
        banner_top.pack(fill="x", padx=12, pady=(8, 6))

        self._update_banner_label = ctk.CTkLabel(
            banner_top,
            text="Nueva versión disponible",
            font=ctk.CTkFont(size=12, weight="bold"),
            text_color="#E0F2FE",
            anchor="w",
        )
        self._update_banner_label.pack(side="left", fill="x", expand=True)

        self._update_dismiss_btn = ctk.CTkButton(
            banner_top,
            text="✕",
            width=26,
            height=24,
            corner_radius=6,
            fg_color="transparent",
            hover_color="#1E3A5F",
            text_color="#94A3B8",
            font=ctk.CTkFont(size=11, weight="bold"),
            command=self._dismiss_update_banner,
        )
        self._update_dismiss_btn.pack(side="right", padx=(6, 0))

        self._update_install_btn = ctk.CTkButton(
            banner_top,
            text="Actualizar",
            width=90,
            height=26,
            corner_radius=8,
            fg_color="#2563EB",
            hover_color="#1D4ED8",
            font=ctk.CTkFont(size=11, weight="bold"),
            command=self._handle_install_update,
        )
        self._update_install_btn.pack(side="right")

        self._update_progress_bar = ctk.CTkProgressBar(
            self._update_banner,
            height=6,
            corner_radius=3,
            fg_color="#0B1120",
            progress_color="#38BDF8",
        )
        self._update_progress_bar.set(0.0)

        # Compact Activity & Clipboard History Card
        self._log_card = ctk.CTkFrame(
            self._main_view,
            fg_color="#151F32",
            border_color="#263248",
            border_width=1,
            corner_radius=14,
        )
        self._log_card.pack(fill="both", expand=True, pady=(0, 10), **pad)

        # Compact Tab Bar: [ Registro ]  [ Fijados (N) ]
        tab_bar = ctk.CTkFrame(self._log_card, fg_color="#0B1120", corner_radius=9)
        tab_bar.pack(fill="x", padx=10, pady=(10, 6))

        self._tab_log_btn = ctk.CTkButton(
            tab_bar,
            text="Registro",
            height=28,
            corner_radius=7,
            font=ctk.CTkFont(size=12, weight="bold"),
            command=lambda: self._switch_tab("log"),
        )
        self._tab_log_btn.pack(side="left", fill="x", expand=True, padx=(3, 2), pady=3)

        self._tab_pins_btn = ctk.CTkButton(
            tab_bar,
            text=f"Fijados ({len(self._pins)})",
            height=28,
            corner_radius=7,
            font=ctk.CTkFont(size=12, weight="bold"),
            command=lambda: self._switch_tab("pins"),
        )
        self._tab_pins_btn.pack(side="left", fill="x", expand=True, padx=(2, 3), pady=3)

        # Log Toolbar (visible on Registro tab): retention selector + clear texts button
        self._log_toolbar = ctk.CTkFrame(self._log_card, fg_color="transparent")
        self._log_toolbar.pack(fill="x", padx=12, pady=(2, 4))

        self._clear_btn = ctk.CTkButton(
            self._log_toolbar,
            text="Limpiar registro",
            width=102,
            height=26,
            corner_radius=7,
            font=ctk.CTkFont(size=11, weight="bold"),
            fg_color="#334155",
            hover_color="#475569",
            text_color="#E2E8F0",
            command=self._handle_clear_texts,
        )
        self._clear_btn.pack(side="right")

        retention_labels = [label for _, label in RETENTION_OPTIONS]
        initial_label = RETENTION_KEY_TO_LABEL.get(initial_retention, retention_labels[0])
        self._retention_var = ctk.StringVar(value=initial_label)
        self._retention_menu = ctk.CTkOptionMenu(
            self._log_toolbar,
            values=retention_labels,
            variable=self._retention_var,
            width=136,
            height=26,
            corner_radius=7,
            font=ctk.CTkFont(size=11),
            dropdown_font=ctk.CTkFont(size=11),
            fg_color="#0B1120",
            button_color="#1E293B",
            button_hover_color="#334155",
            text_color="#CBD5E1",
            command=self._handle_retention_change,
        )
        self._retention_menu.pack(side="left")

        # Subtle subtitle (adapts per tab)
        self._tab_hint_label = ctk.CTkLabel(
            self._log_card,
            text="Clic en un texto largo para expandirlo · Fija mensajes con el icono de chincheta",
            font=ctk.CTkFont(size=10),
            text_color="#64748B",
            anchor="w",
        )
        self._tab_hint_label.pack(fill="x", padx=12, pady=(0, 6))

        # Scrollable log container
        self._scroll_frame = ctk.CTkScrollableFrame(
            self._log_card,
            fg_color="#0F172A",
            corner_radius=10,
            scrollbar_button_color="#334155",
            scrollbar_button_hover_color="#475569",
        )
        self._scroll_frame.pack(fill="both", expand=True, padx=10, pady=(0, 10))

        # Footer hint
        footer = ctk.CTkFrame(self._main_view, fg_color="transparent")
        footer.pack(fill="x", pady=(0, 10), **pad)
        ctk.CTkLabel(
            footer,
            text="Cerrar esta ventana mantiene ClipSync activo en la bandeja.",
            font=ctk.CTkFont(size=11),
            text_color="#64748B",
        ).pack(side="left")

        # ------------------------------------------------------------------
        # Dedicated Full-Window Settings Screen (replaces main view cleanly)
        # ------------------------------------------------------------------
        self._settings_view = ctk.CTkFrame(self.root, fg_color="transparent")

        settings_header = ctk.CTkFrame(self._settings_view, fg_color="transparent")
        settings_header.pack(fill="x", pady=(14, 10), **pad)

        ctk.CTkButton(
            settings_header,
            text="← Volver",
            width=84,
            height=32,
            corner_radius=9,
            font=ctk.CTkFont(size=12, weight="bold"),
            fg_color="#1E293B",
            hover_color="#334155",
            text_color="#E2E8F0",
            command=self._close_settings_view,
        ).pack(side="left")

        ctk.CTkLabel(
            settings_header,
            text="Ajustes",
            font=ctk.CTkFont(size=20, weight="bold"),
            text_color="#F8FAFC",
        ).pack(side="left", padx=(12, 0))

        settings_scroll = ctk.CTkScrollableFrame(
            self._settings_view,
            fg_color="transparent",
            scrollbar_button_color="#334155",
            scrollbar_button_hover_color="#475569",
        )
        settings_scroll.pack(fill="both", expand=True, padx=10, pady=(0, 12))

        def _make_settings_section(title: str) -> ctk.CTkFrame:
            section = ctk.CTkFrame(
                settings_scroll,
                fg_color="#151F32",
                border_color="#263248",
                border_width=1,
                corner_radius=14,
            )
            section.pack(fill="x", padx=6, pady=(0, 10))
            ctk.CTkLabel(
                section,
                text=title,
                font=ctk.CTkFont(size=13, weight="bold"),
                text_color="#F8FAFC",
                anchor="w",
            ).pack(fill="x", padx=14, pady=(12, 8))
            return section

        # Section 1: Security & PIN
        sec_card = _make_settings_section("Seguridad y cifrado LAN")
        pin_row = ctk.CTkFrame(sec_card, fg_color="transparent")
        pin_row.pack(fill="x", padx=14, pady=(0, 6))

        ctk.CTkLabel(
            pin_row,
            text="PIN seguridad:",
            font=ctk.CTkFont(size=12),
            text_color="#CBD5E1",
        ).pack(side="left")

        self._pin_entry = ctk.CTkEntry(
            pin_row,
            width=140,
            height=32,
            placeholder_text="Sin PIN",
            fg_color="#0B1120",
            border_color="#334155",
            text_color="#F8FAFC",
        )
        self._pin_entry.pack(side="left", padx=(10, 8))
        if initial_pin:
            self._pin_entry.insert(0, initial_pin)

        self._save_pin_btn = ctk.CTkButton(
            pin_row,
            text="Guardar",
            width=90,
            height=32,
            corner_radius=8,
            fg_color="#2563EB",
            hover_color="#1D4ED8",
            font=ctk.CTkFont(size=12, weight="bold"),
            command=self._handle_save_pin,
        )
        self._save_pin_btn.pack(side="right")

        self._pin_security_hint = ctk.CTkLabel(
            sec_card,
            text="",
            font=ctk.CTkFont(size=11),
            anchor="w",
            justify="left",
            wraplength=390,
        )
        self._pin_security_hint.pack(fill="x", padx=14, pady=(0, 12))
        self._refresh_pin_security_hint(initial_pin)

        # Section 2: System
        sys_card = _make_settings_section("Sistema")
        self._autostart_var = ctk.BooleanVar(value=initial_autostart)
        self._autostart_switch = ctk.CTkSwitch(
            sys_card,
            text="Iniciar automáticamente con Windows",
            variable=self._autostart_var,
            font=ctk.CTkFont(size=12),
            text_color="#E2E8F0",
            progress_color="#22C55E",
            command=self._handle_autostart_change,
        )
        self._autostart_switch.pack(fill="x", padx=14, pady=(0, 12))

        # Section 3: Shizuku USB
        shizuku_card = _make_settings_section("Shizuku por cable USB")
        shizuku_row = ctk.CTkFrame(shizuku_card, fg_color="transparent")
        shizuku_row.pack(fill="x", padx=14, pady=(0, 6))

        self._shizuku_pill = ctk.CTkLabel(
            shizuku_row,
            text=" ● Sin activar ",
            font=ctk.CTkFont(size=11, weight="bold"),
            fg_color="#1E293B",
            text_color="#94A3B8",
            corner_radius=8,
            height=24,
        )
        self._shizuku_pill.pack(side="left")

        self._shizuku_usb_btn = ctk.CTkButton(
            shizuku_row,
            text="Activar por cable",
            height=30,
            corner_radius=8,
            fg_color="#0F766E",
            hover_color="#115E59",
            font=ctk.CTkFont(size=12, weight="bold"),
            command=self._handle_activate_shizuku_usb,
        )
        self._shizuku_usb_btn.pack(side="right")

        self._shizuku_status_label = ctk.CTkLabel(
            shizuku_card,
            text="Conecta tu Android por USB con Depuración USB y pulsa el botón.",
            font=ctk.CTkFont(size=11),
            text_color="#94A3B8",
            anchor="w",
            justify="left",
            wraplength=390,
        )
        self._shizuku_status_label.pack(fill="x", padx=14, pady=(0, 12))

        # Section 4: Updates
        upd_card = _make_settings_section("Actualizaciones")
        update_row = ctk.CTkFrame(upd_card, fg_color="transparent")
        update_row.pack(fill="x", padx=14, pady=(0, 6))

        ctk.CTkLabel(
            update_row,
            text=f"Versión instalada: v{__version__}",
            font=ctk.CTkFont(size=12),
            text_color="#CBD5E1",
        ).pack(side="left")

        self._check_update_btn = ctk.CTkButton(
            update_row,
            text="Buscar actualizaciones",
            height=30,
            corner_radius=8,
            fg_color="#1D4ED8",
            hover_color="#1E40AF",
            font=ctk.CTkFont(size=11, weight="bold"),
            command=self._handle_check_updates,
        )
        self._check_update_btn.pack(side="right")

        self._update_settings_status = ctk.CTkLabel(
            upd_card,
            text="Comprueba nuevas versiones desde GitHub Releases.",
            font=ctk.CTkFont(size=11),
            text_color="#94A3B8",
            anchor="w",
            justify="left",
            wraplength=390,
        )
        self._update_settings_status.pack(fill="x", padx=14, pady=(0, 12))

    def _open_settings_view(self) -> None:
        if self._settings_visible:
            return
        self._settings_visible = True
        self._main_view.pack_forget()
        self._settings_view.pack(fill="both", expand=True)

    def _close_settings_view(self) -> None:
        if not self._settings_visible:
            return
        self._settings_visible = False
        self._settings_view.pack_forget()
        self._main_view.pack(fill="both", expand=True)

    def _toggle_settings_panel(self) -> None:
        if self._settings_visible:
            self._close_settings_view()
        else:
            self._open_settings_view()

    def _handle_autostart_change(self) -> None:
        self._on_toggle_autostart(bool(self._autostart_var.get()))

    def _refresh_pin_security_hint(self, pin: str) -> None:
        if pin.strip():
            self._pin_security_hint.configure(
                text="Tráfico Wi-Fi cifrado (AES-256) · PIN protegido con DPAPI",
                text_color="#34D399",
            )
        else:
            self._pin_security_hint.configure(
                text="Aviso: sin PIN el tráfico viaja sin cifrar (úsalo solo en Wi-Fi de casa)",
                text_color="#FBBF24",
            )

    def _handle_save_pin(self) -> None:
        new_pin = self._pin_entry.get().strip()
        self._on_save_pin(new_pin)
        self._refresh_pin_security_hint(new_pin)
        self._save_pin_btn.configure(text="Guardado ✓", fg_color="#16A34A")
        self.root.after(1300, lambda: self._save_pin_btn.configure(text="Guardar", fg_color="#2563EB"))

    def _handle_check_updates(self) -> None:
        if self._on_check_updates is None:
            return
        self._check_update_btn.configure(state="disabled", text="Buscando...")
        self._update_settings_status.configure(text="Consultando GitHub Releases...", text_color="#38BDF8")
        self._on_check_updates(True)

    def _handle_install_update(self) -> None:
        if self._on_install_update is None or self._pending_update is None:
            return
        self._update_install_btn.configure(state="disabled", text="Descargando...")
        self._update_dismiss_btn.configure(state="disabled")
        self._check_update_btn.configure(state="disabled")
        self._update_progress_bar.set(0.0)
        self._update_progress_bar.pack(fill="x", padx=12, pady=(0, 8))
        self._on_install_update(self._pending_update)

    def _dismiss_update_banner(self) -> None:
        self._update_banner_visible = False
        self._update_banner.pack_forget()

    def show_update_available(self, info: UpdateInfo) -> None:
        """Thread-safe: display the subtle update banner for a newer GitHub Release."""
        def _apply() -> None:
            self._pending_update = info
            self._update_banner_label.configure(text=f"Nueva versión {info.tag} disponible")
            self._update_install_btn.configure(state="normal", text="Actualizar")
            self._update_dismiss_btn.configure(state="normal")
            self._update_progress_bar.pack_forget()
            self._check_update_btn.configure(state="normal", text="Buscar actualizaciones")
            self._update_settings_status.configure(
                text=f"Disponible {info.tag}. Pulsa Actualizar en el aviso superior.",
                text_color="#4ADE80",
            )
            if not self._update_banner_visible:
                self._update_banner_visible = True
                self._update_banner.pack(fill="x", pady=(0, 8), padx=16, before=self._log_card)

        self._ui_queue.put(_apply)

    def set_update_status(self, text: str, progress: float | None = None, busy: bool = False, is_error: bool = False) -> None:
        """Thread-safe: update download progress or check status message."""
        def _apply() -> None:
            color = "#F87171" if is_error else ("#38BDF8" if busy else "#94A3B8")
            self._update_settings_status.configure(text=text, text_color=color)
            if busy:
                self._check_update_btn.configure(state="disabled")
                if progress is not None:
                    self._update_banner_label.configure(text=text)
                    self._update_progress_bar.set(max(0.0, min(1.0, progress)))
            else:
                self._check_update_btn.configure(state="normal", text="Buscar actualizaciones")
                self._update_install_btn.configure(state="normal", text="Actualizar")
                self._update_dismiss_btn.configure(state="normal")
                self._update_progress_bar.pack_forget()
                if is_error and self._pending_update is not None:
                    self._update_banner_label.configure(text=f"Error al actualizar: {text}")

        self._ui_queue.put(_apply)

    def _handle_activate_shizuku_usb(self) -> None:
        if self._on_activate_shizuku_usb is None:
            return
        from datetime import datetime
        import threading

        self._shizuku_usb_btn.configure(state="disabled", text="Activando...")
        self._shizuku_pill.configure(
            text=" ● Conectando... ",
            fg_color="#1E3A5F",
            text_color="#38BDF8",
        )
        self._shizuku_status_label.configure(
            text="Buscando teléfono por USB y ejecutando Shizuku...",
            text_color="#38BDF8",
        )

        def _worker() -> None:
            ok, msg = self._on_activate_shizuku_usb()
            now_label = datetime.now().strftime("%H:%M")

            def _finish() -> None:
                try:
                    if ok:
                        self._shizuku_usb_btn.configure(
                            state="normal",
                            text="Reactivar USB",
                            fg_color="#15803D",
                            hover_color="#166534",
                        )
                        self._shizuku_pill.configure(
                            text=f" ● Activado por cable ({now_label}) ",
                            fg_color="#143628",
                            text_color="#22C55E",
                        )
                    else:
                        self._shizuku_usb_btn.configure(
                            state="normal",
                            text="Activar por cable",
                            fg_color="#0F766E",
                            hover_color="#115E59",
                        )
                        self._shizuku_pill.configure(
                            text=" ● Error USB ",
                            fg_color="#3F1D2B",
                            text_color="#FCA5A5",
                        )
                    self._shizuku_status_label.configure(
                        text=msg,
                        text_color="#22C55E" if ok else "#FCA5A5",
                    )
                except Exception:
                    pass

            self.enqueue(_finish)

        threading.Thread(target=_worker, name="ClipSync-ShizukuUSB", daemon=True).start()

    def _handle_clear_texts(self) -> None:
        self._expanded_ids.clear()
        self._visible_limit = PAGE_SIZE
        removed = self._on_clear_history_texts()
        self._scroll_to_top()
        if self._clear_btn_reset_id is not None:
            try:
                self.root.after_cancel(self._clear_btn_reset_id)
            except Exception:
                pass
            self._clear_btn_reset_id = None
        if removed is None or removed > 0:
            self._clear_btn.configure(text="Limpiado ✓", fg_color="#16A34A", hover_color="#15803D")
        else:
            self._clear_btn.configure(text="Ya vacío", fg_color="#1E293B", hover_color="#334155")
        self._clear_btn_reset_id = self.root.after(
            1300,
            lambda: self._clear_btn.configure(
                text="Limpiar registro",
                fg_color="#334155",
                hover_color="#475569",
            ),
        )

    def _handle_retention_change(self, selected_label: str) -> None:
        key = RETENTION_LABEL_TO_KEY.get(selected_label, "daily")
        self._on_change_retention(key)

    def _is_window_visible(self) -> bool:
        if self._is_visible:
            return True
        try:
            return self.root.state() != "withdrawn"
        except Exception:
            return False

    def enqueue(self, fn: Callable[[], None]) -> None:
        self._ui_queue.put(fn)

    def _drain_queue(self) -> None:
        try:
            while True:
                fn = self._ui_queue.get_nowait()
                fn()
        except queue.Empty:
            pass
        delay = 35 if self._is_window_visible() else 150
        self.root.after(delay, self._drain_queue)

    def update_state(self, snapshot: StateSnapshot) -> None:
        def _apply() -> None:
            if not self._is_window_visible():
                self._dirty_snapshot = snapshot
                return
            self._dirty_snapshot = None
            self._apply_snapshot(snapshot)

        self.enqueue(_apply)

    def update_history(self, entries: list[LogEntry]) -> None:
        def _apply() -> None:
            new_entries = list(entries)
            self._entries = new_entries
            self._prune_thumb_cache()
            if not self._is_window_visible() or self._active_tab != "log":
                self._dirty_log = True
                return
            if self._try_prepend_single_entry():
                return
            self._dirty_log = True
            self._render_current_tab()

        self.enqueue(_apply)

    def update_pins(self, pins: list[PinnedItem]) -> None:
        def _apply() -> None:
            self._pins = list(pins)
            self._dirty_pins = True
            if not self._is_window_visible():
                return
            self._tab_pins_btn.configure(text=f"Fijados ({len(self._pins)})")
            if self._active_tab == "pins":
                self._render_current_tab()
            else:
                self._sync_pin_buttons_in_place()

        self.enqueue(_apply)

    def _switch_tab(self, tab: str) -> None:
        if self._active_tab == tab:
            return
        self._active_tab = tab
        self._refresh_tab_buttons()
        self._scroll_to_top()
        self._show_active_tab_container()

    def _refresh_tab_buttons(self) -> None:
        self._tab_pins_btn.configure(text=f"Fijados ({len(self._pins)})")
        if self._active_tab == "log":
            self._tab_log_btn.configure(fg_color="#1E3A5F", hover_color="#244875", text_color="#F8FAFC")
            self._tab_pins_btn.configure(fg_color="transparent", hover_color="#1E293B", text_color="#94A3B8")
            self._log_toolbar.pack(fill="x", padx=12, pady=(2, 4), before=self._tab_hint_label)
            self._tab_hint_label.configure(
                text="Clic en un texto largo para expandirlo · Fija mensajes para sincronizarlos"
            )
        else:
            self._tab_log_btn.configure(fg_color="transparent", hover_color="#1E293B", text_color="#94A3B8")
            self._tab_pins_btn.configure(fg_color="#3B2F14", hover_color="#4B3D1F", text_color="#FCD34D")
            self._log_toolbar.pack_forget()
            self._tab_hint_label.configure(
                text="Sincronizados entre tu PC y teléfono · No se borran con la limpieza automática"
            )

    def _apply_snapshot(self, snap: StateSnapshot) -> None:
        color, label = STATUS_VISUALS[snap.status]
        self._status_pill.configure(text=f"  ●  {label}", text_color=color)

        if snap.status != self._last_icon_status:
            self._last_icon_status = snap.status
            logo_img = self._header_logos.get(snap.status)
            if logo_img is not None:
                self._header_logo_label.configure(image=logo_img)
            tb_ico = self._taskbar_icos.get(snap.status)
            if tb_ico is not None:
                try:
                    self.root.iconbitmap(str(tb_ico))
                except Exception:
                    pass

        if snap.local_ip:
            self._ip_label.configure(text=f"{snap.local_ip}:{snap.http_port}  ·  {snap.hostname}")
        else:
            self._ip_label.configure(text="Sin conexión Wi-Fi / red local")

        if snap.connected_devices:
            joined = ", ".join(snap.connected_devices)
            self._phone_label.configure(
                text=f"Conectado: {joined}",
                text_color="#86C8AB",
            )
        else:
            self._phone_label.configure(
                text="Esperando teléfono en la misma red Wi-Fi",
                text_color="#94A3B8",
            )

        if snap.server_running:
            self._toggle_btn.configure(
                text="Pausar servidor",
                fg_color="#334155",
                hover_color="#475569",
            )
        else:
            self._toggle_btn.configure(
                text="Activar servidor",
                fg_color="#16A34A",
                hover_color="#15803D",
            )

    def _scroll_to_top(self) -> None:
        try:
            self._scroll_frame._parent_canvas.yview_moveto(0.0)
        except Exception:
            pass

    def _body_wraplength(self) -> int:
        try:
            w = self._scroll_frame.winfo_width()
            if w > 180:
                return max(240, w - round(36 * self._scale))
        except Exception:
            pass
        return round(375 * self._scale)

    def _make_flat_button(
        self,
        parent: tk.Misc,
        *,
        text: str = "",
        image: ImageTk.PhotoImage | None = None,
        bg: str = "#1E293B",
        hover_bg: str = "#334155",
        fg: str = "#CBD5E1",
        padx: int = 6,
        pady: int = 4,
        on_click: Callable[[], None] | None = None,
    ) -> tk.Label:
        btn = tk.Label(
            parent,
            text=text,
            image=image if image is not None else "",
            bg=bg,
            fg=fg,
            font=self._f_btn_small,
            padx=padx,
            pady=pady,
            cursor="hand2",
            bd=0,
            highlightthickness=0,
        )
        btn._base_bg = bg  # type: ignore[attr-defined]
        btn._hover_bg = hover_bg  # type: ignore[attr-defined]
        btn.bind("<Enter>", lambda _e, b=btn: b.configure(bg=b._hover_bg))  # type: ignore[attr-defined]
        btn.bind("<Leave>", lambda _e, b=btn: b.configure(bg=b._base_bg))  # type: ignore[attr-defined]
        if on_click is not None:
            btn.bind("<Button-1>", lambda _e, fn=on_click: fn())
        return btn

    def _prune_thumb_cache(self) -> None:
        active_paths = {e.image_path for e in self._entries if e.image_path}
        stale = [k for k in self._thumb_cache if k[0] not in active_paths]
        for k in stale:
            self._thumb_cache.pop(k, None)
        while len(self._thumb_cache) > MAX_THUMB_CACHE:
            oldest_key = next(iter(self._thumb_cache))
            self._thumb_cache.pop(oldest_key, None)

    def _on_root_configure(self, event: tk.Event) -> None:
        if event.widget is not self.root or not self._is_window_visible():
            return
        if self._resize_after_id is not None:
            try:
                self.root.after_cancel(self._resize_after_id)
            except Exception:
                pass
        self._resize_after_id = self.root.after(140, self._apply_resize_wraplength)

    def _apply_resize_wraplength(self) -> None:
        self._resize_after_id = None
        new_wrap = self._body_wraplength()
        if abs(new_wrap - self._last_wrap_width) < 8:
            return
        self._last_wrap_width = new_wrap
        for body_lbl, _, _ in list(self._text_widgets.values()):
            if body_lbl.winfo_exists():
                body_lbl.configure(wraplength=new_wrap)

    def _show_active_tab_container(self) -> None:
        if self._active_tab == "pins":
            if self._log_container is not None and self._log_container.winfo_exists():
                self._log_container.pack_forget()
            if self._dirty_pins or self._pins_container is None or not self._pins_container.winfo_exists():
                self._rebuild_pins_container()
            if self._pins_container is not None and self._pins_container.winfo_exists():
                self._pins_container.pack(fill="x")
        else:
            if self._pins_container is not None and self._pins_container.winfo_exists():
                self._pins_container.pack_forget()
            if self._dirty_log or self._log_container is None or not self._log_container.winfo_exists():
                self._rebuild_log_container()
            if self._log_container is not None and self._log_container.winfo_exists():
                self._log_container.pack(fill="x")

    def _render_current_tab(self) -> None:
        if self._active_tab == "pins":
            self._dirty_pins = True
        else:
            self._dirty_log = True
        self._show_active_tab_container()

    def _try_prepend_single_entry(self) -> bool:
        """Fast path: when 1 new entry arrives on top of an already-rendered log, insert only that card."""
        if self._dirty_log or self._log_container is None or not self._log_container.winfo_exists():
            return False
        if not self._entries or not self._rendered_log_ids:
            return False
        new_head = self._entries[0]
        if new_head.id == self._rendered_log_ids[0]:
            return False
        # Check if the tail matches the previously rendered head
        tail_ids = [e.id for e in self._entries[1 : 1 + len(self._rendered_log_ids)]]
        expected_len = min(len(self._rendered_log_ids), len(tail_ids))
        if expected_len == 0 or tail_ids[:expected_len] != self._rendered_log_ids[:expected_len]:
            return False

        children = self._log_container.winfo_children()
        first_child = children[0] if children else None
        pinned_ids = {p.id for p in self._pins}
        self._render_single_entry(self._log_container, new_head, pinned_ids, before=first_child)
        self._rendered_log_ids.insert(0, new_head.id)

        # Keep rendered count bounded to _visible_limit
        if len(self._rendered_log_ids) > self._visible_limit:
            dropped_id = self._rendered_log_ids.pop()
            self._text_widgets.pop(dropped_id, None)
            all_children = self._log_container.winfo_children()
            card_children = [c for c in all_children if c is not self._load_more_btn]
            if len(card_children) > self._visible_limit:
                try:
                    card_children[-1].destroy()
                except Exception:
                    pass
        # Update load-more button count if needed
        if self._load_more_btn is not None and self._load_more_btn.winfo_exists():
            try:
                self._load_more_btn.destroy()
            except Exception:
                pass
            self._load_more_btn = None
        self._maybe_pack_load_more(self._log_container)
        return True

    def _rebuild_log_container(self) -> None:
        self._dirty_log = False
        old = self._log_container
        self._log_container = None
        self._load_more_btn = None
        self._pin_buttons_by_id.clear()
        for key in [k for k in self._text_widgets if not k.startswith("pin_")]:
            self._text_widgets.pop(key, None)

        container = tk.Frame(self._scroll_frame, bg="#0F172A")
        self._rendered_log_ids = []
        if not self._entries:
            tk.Label(
                container,
                text="Aún no hay actividad registrada.",
                font=self._f_empty,
                bg="#0F172A",
                fg="#64748B",
                pady=round(20 * self._scale),
            ).pack(fill="x")
        else:
            pinned_ids = {p.id for p in self._pins}
            visible_entries = self._entries[: self._visible_limit]
            for entry in visible_entries:
                self._render_single_entry(container, entry, pinned_ids)
                self._rendered_log_ids.append(entry.id)
            self._maybe_pack_load_more(container)

        if old is not None and old.winfo_exists():
            old.destroy()
        self._log_container = container
        self._last_wrap_width = self._body_wraplength()

    def _rebuild_pins_container(self) -> None:
        self._dirty_pins = False
        old = self._pins_container
        self._pins_container = None
        for key in [k for k in self._text_widgets if k.startswith("pin_")]:
            self._text_widgets.pop(key, None)

        container = tk.Frame(self._scroll_frame, bg="#0F172A")
        if not self._pins:
            tk.Label(
                container,
                text="No hay mensajes fijados todavía.\nPulsa el icono de fijar en cualquier texto del Registro.",
                font=self._f_empty,
                bg="#0F172A",
                fg="#64748B",
                justify="center",
                pady=round(24 * self._scale),
            ).pack(fill="x")
        else:
            for pin in self._pins:
                self._build_pinned_row(container, pin)

        if old is not None and old.winfo_exists():
            old.destroy()
        self._pins_container = container
        self._last_wrap_width = self._body_wraplength()

    def _render_single_entry(
        self,
        parent: tk.Misc,
        entry: LogEntry,
        pinned_ids: set[str],
        before: tk.Misc | None = None,
    ) -> None:
        if entry.is_image_entry and entry.image_path:
            self._build_image_row(parent, entry, before=before)
        elif entry.is_text_entry and entry.text is not None:
            self._build_text_row(
                parent,
                entry,
                is_pinned=(pin_id_for_text(entry.text) in pinned_ids),
                before=before,
            )
        else:
            self._build_event_row(parent, entry, before=before)

    def _maybe_pack_load_more(self, parent: tk.Misc) -> None:
        remaining = len(self._entries) - self._visible_limit
        if remaining <= 0:
            self._load_more_btn = None
            return
        next_batch = min(PAGE_SIZE, remaining)
        btn = self._make_flat_button(
            parent,
            text=f"Mostrar {next_batch} más ({remaining} restantes)",
            bg="#1E293B",
            hover_bg="#334155",
            fg="#CBD5E1",
            padx=round(12 * self._scale),
            pady=round(7 * self._scale),
            on_click=self._load_more_history,
        )
        btn.pack(fill="x", padx=3, pady=(6, 4))
        self._load_more_btn = btn

    def _load_more_history(self) -> None:
        if self._log_container is None or not self._log_container.winfo_exists():
            return
        if self._load_more_btn is not None:
            try:
                self._load_more_btn.destroy()
            except Exception:
                pass
            self._load_more_btn = None
        start = self._visible_limit
        end = min(len(self._entries), start + PAGE_SIZE)
        self._visible_limit = end
        pinned_ids = {p.id for p in self._pins}
        for entry in self._entries[start:end]:
            self._render_single_entry(self._log_container, entry, pinned_ids)
            self._rendered_log_ids.append(entry.id)
        self._maybe_pack_load_more(self._log_container)

    def _sync_pin_buttons_in_place(self) -> None:
        pinned_ids = {p.id for p in self._pins}
        for pid, buttons in self._pin_buttons_by_id.items():
            is_pinned = pid in pinned_ids
            icon = self._pin_active_icon_tk if is_pinned else self._pin_idle_icon_tk
            base_bg = "#3B2F14" if is_pinned else "#1E293B"
            hover_bg = "#4B3D1F" if is_pinned else "#334155"
            for btn in buttons:
                if btn.winfo_exists():
                    btn._base_bg = base_bg  # type: ignore[attr-defined]
                    btn._hover_bg = hover_bg  # type: ignore[attr-defined]
                    btn.configure(image=icon, bg=base_bg)

    def _build_event_row(self, parent: tk.Misc, entry: LogEntry, before: tk.Misc | None = None) -> None:
        row = tk.Frame(parent, bg="#0F172A")
        pack_kw: dict[str, object] = {"fill": "x", "padx": 4, "pady": 2}
        if before is not None:
            pack_kw["before"] = before
        row.pack(**pack_kw)

        dot_color = "#EF4444" if entry.kind == "error" else "#64748B"
        txt_color = "#FCA5A5" if entry.kind == "error" else "#94A3B8"

        tk.Label(
            row,
            text=entry.time_label,
            font=self._f_event_time,
            bg="#0F172A",
            fg="#64748B",
            anchor="w",
        ).pack(side="left", padx=(2, 6))

        tk.Label(
            row,
            text="●",
            font=self._f_event_dot,
            bg="#0F172A",
            fg=dot_color,
        ).pack(side="left", padx=(0, 5))

        tk.Label(
            row,
            text=entry.summary,
            font=self._f_event_text,
            bg="#0F172A",
            fg=txt_color,
            anchor="w",
            justify="left",
            wraplength=max(200, self._body_wraplength() - round(78 * self._scale)),
        ).pack(side="left", fill="x", expand=True, padx=(0, 4))

    def _build_text_row(
        self,
        parent: tk.Misc,
        entry: LogEntry,
        is_pinned: bool = False,
        before: tk.Misc | None = None,
    ) -> None:
        assert entry.text is not None
        is_sent = entry.kind == "sent"
        accent = "#38BDF8" if is_sent else "#22C55E"
        arrow = "↑" if is_sent else "↓"
        is_expanded = entry.id in self._expanded_ids
        s = self._scale

        card = tk.Frame(
            parent,
            bg="#151F32",
            highlightbackground="#263248",
            highlightcolor="#263248",
            highlightthickness=1,
            bd=0,
        )
        pack_kw: dict[str, object] = {"fill": "x", "padx": 3, "pady": 4}
        if before is not None:
            pack_kw["before"] = before
        card.pack(**pack_kw)

        top = tk.Frame(card, bg="#151F32")
        top.pack(fill="x", padx=round(10 * s), pady=(round(7 * s), round(2 * s)))

        tk.Label(
            top,
            text=f"{arrow} {entry.summary}",
            font=self._f_card_title,
            bg="#151F32",
            fg=accent,
            anchor="w",
        ).pack(side="left")

        tk.Label(
            top,
            text=f"  {entry.time_label} · {_format_bytes(entry.byte_len)}",
            font=self._f_card_meta,
            bg="#151F32",
            fg="#64748B",
            anchor="w",
        ).pack(side="left")

        copy_btn = self._make_flat_button(
            top,
            image=self._clip_icon_tk,
            bg="#1E293B",
            hover_bg="#334155",
            padx=round(6 * s),
            pady=round(4 * s),
        )
        copy_btn.bind(
            "<Button-1>",
            lambda _e, b=copy_btn, t=entry.text: self._copy_entry_text(b, t),
        )
        copy_btn.pack(side="right")

        pid = pin_id_for_text(entry.text)
        pin_btn = self._make_flat_button(
            top,
            image=self._pin_active_icon_tk if is_pinned else self._pin_idle_icon_tk,
            bg="#3B2F14" if is_pinned else "#1E293B",
            hover_bg="#4B3D1F" if is_pinned else "#334155",
            padx=round(6 * s),
            pady=round(4 * s),
            on_click=lambda t=entry.text: self._on_toggle_pinned_text(t),
        )
        pin_btn.pack(side="right", padx=(0, 4))
        self._pin_buttons_by_id.setdefault(pid, []).append(pin_btn)

        shown, is_long = _format_body_preview(entry.text, is_expanded)
        body_lbl = tk.Label(
            card,
            text=shown,
            font=self._f_card_body,
            bg="#151F32",
            fg="#E2E8F0",
            justify="left",
            anchor="w",
            wraplength=self._body_wraplength(),
            cursor="hand2" if is_long else "",
        )
        body_lbl.pack(
            fill="x",
            padx=round(10 * s),
            pady=(round(2 * s), round(4 * s) if is_long else round(8 * s)),
        )

        hint_lbl: tk.Label | None = None
        if is_long:
            hint_lbl = tk.Label(
                card,
                text="Clic para contraer ▴" if is_expanded else "Clic para ver completo ▾",
                font=self._f_card_hint,
                bg="#151F32",
                fg="#64748B" if is_expanded else "#38BDF8",
                anchor="w",
                cursor="hand2",
            )
            hint_lbl.pack(fill="x", padx=round(10 * s), pady=(0, round(7 * s)))
            body_lbl.bind("<Button-1>", lambda _e, eid=entry.id: self._toggle_expand(eid))
            hint_lbl.bind("<Button-1>", lambda _e, eid=entry.id: self._toggle_expand(eid))
            self._text_widgets[entry.id] = (body_lbl, hint_lbl, entry.text)

    def _build_pinned_row(self, parent: tk.Misc, pin: PinnedItem) -> None:
        expand_key = f"pin_{pin.id}"
        is_expanded = expand_key in self._expanded_ids
        s = self._scale

        card = tk.Frame(
            parent,
            bg="#151F32",
            highlightbackground="#4B3D1F",
            highlightcolor="#4B3D1F",
            highlightthickness=1,
            bd=0,
        )
        card.pack(fill="x", padx=3, pady=4)

        top = tk.Frame(card, bg="#151F32")
        top.pack(fill="x", padx=round(10 * s), pady=(round(7 * s), round(2 * s)))

        tk.Label(
            top,
            text="Fijado",
            font=self._f_card_title,
            bg="#151F32",
            fg="#F59E0B",
            anchor="w",
        ).pack(side="left")

        tk.Label(
            top,
            text=f"  {pin.time_label} · {_format_bytes(pin.byte_len)}",
            font=self._f_card_meta,
            bg="#151F32",
            fg="#64748B",
            anchor="w",
        ).pack(side="left")

        copy_btn = self._make_flat_button(
            top,
            image=self._clip_icon_tk,
            bg="#1E293B",
            hover_bg="#334155",
            padx=round(6 * s),
            pady=round(4 * s),
        )
        copy_btn.bind(
            "<Button-1>",
            lambda _e, b=copy_btn, t=pin.text: self._copy_entry_text(b, t),
        )
        copy_btn.pack(side="right")

        unpin_btn = self._make_flat_button(
            top,
            image=self._pin_active_icon_tk,
            bg="#3B2F14",
            hover_bg="#5C4418",
            padx=round(6 * s),
            pady=round(4 * s),
            on_click=lambda pid=pin.id: self._on_unpin_id(pid),
        )
        unpin_btn.pack(side="right", padx=(0, 4))

        shown, is_long = _format_body_preview(pin.text, is_expanded)
        body_lbl = tk.Label(
            card,
            text=shown,
            font=self._f_card_body,
            bg="#151F32",
            fg="#E2E8F0",
            justify="left",
            anchor="w",
            wraplength=self._body_wraplength(),
            cursor="hand2" if is_long else "",
        )
        body_lbl.pack(
            fill="x",
            padx=round(10 * s),
            pady=(round(2 * s), round(4 * s) if is_long else round(8 * s)),
        )

        if is_long:
            hint_lbl = tk.Label(
                card,
                text="Clic para contraer ▴" if is_expanded else "Clic para ver completo ▾",
                font=self._f_card_hint,
                bg="#151F32",
                fg="#64748B" if is_expanded else "#38BDF8",
                anchor="w",
                cursor="hand2",
            )
            hint_lbl.pack(fill="x", padx=round(10 * s), pady=(0, round(7 * s)))
            body_lbl.bind("<Button-1>", lambda _e, eid=expand_key: self._toggle_expand(eid))
            hint_lbl.bind("<Button-1>", lambda _e, eid=expand_key: self._toggle_expand(eid))
            self._text_widgets[expand_key] = (body_lbl, hint_lbl, pin.text)

    def _toggle_expand(self, entry_id: str) -> None:
        if entry_id in self._expanded_ids:
            self._expanded_ids.remove(entry_id)
            is_expanded = False
        else:
            self._expanded_ids.add(entry_id)
            is_expanded = True

        pair = self._text_widgets.get(entry_id)
        if pair is not None:
            body_lbl, hint_lbl, full_text = pair
            if body_lbl.winfo_exists():
                shown, _ = _format_body_preview(full_text, is_expanded)
                body_lbl.configure(text=shown)
                if hint_lbl is not None and hint_lbl.winfo_exists():
                    hint_lbl.configure(
                        text="Clic para contraer ▴" if is_expanded else "Clic para ver completo ▾",
                        fg="#64748B" if is_expanded else "#38BDF8",
                    )
                return
        self._render_current_tab()

    def _build_image_row(self, parent: tk.Misc, entry: LogEntry, before: tk.Misc | None = None) -> None:
        assert entry.image_path is not None
        is_sent = entry.kind == "sent"
        accent = "#38BDF8" if is_sent else "#22C55E"
        arrow = "↑" if is_sent else "↓"
        img_path = entry.image_path
        s = self._scale

        card = tk.Frame(
            parent,
            bg="#151F32",
            highlightbackground="#263248",
            highlightcolor="#263248",
            highlightthickness=1,
            bd=0,
        )
        pack_kw: dict[str, object] = {"fill": "x", "padx": 3, "pady": 4}
        if before is not None:
            pack_kw["before"] = before
        card.pack(**pack_kw)

        top = tk.Frame(card, bg="#151F32")
        top.pack(fill="x", padx=round(10 * s), pady=(round(7 * s), round(4 * s)))

        tk.Label(
            top,
            text=f"{arrow} {entry.summary}",
            font=self._f_card_title,
            bg="#151F32",
            fg=accent,
            anchor="w",
        ).pack(side="left")

        dims = f"{entry.image_width}×{entry.image_height} · " if entry.image_width > 0 else ""
        tk.Label(
            top,
            text=f"  {entry.time_label} · {dims}{_format_bytes(entry.byte_len)}",
            font=self._f_card_meta,
            bg="#151F32",
            fg="#64748B",
            anchor="w",
        ).pack(side="left")

        copy_btn = self._make_flat_button(
            top,
            image=self._clip_icon_tk,
            bg="#1E293B",
            hover_bg="#334155",
            padx=round(6 * s),
            pady=round(4 * s),
        )
        copy_btn.bind(
            "<Button-1>",
            lambda _e, b=copy_btn, p=img_path: self._copy_entry_image(b, p),
        )
        copy_btn.pack(side="right")

        open_btn = self._make_flat_button(
            top,
            text="Abrir",
            bg="#1E293B",
            hover_bg="#334155",
            fg="#CBD5E1",
            padx=round(8 * s),
            pady=round(4 * s),
            on_click=lambda p=img_path: self._open_image_file(p),
        )
        open_btn.pack(side="right", padx=(0, 4))

        try:
            st = os.stat(img_path)
            cache_key = (img_path, st.st_mtime_ns)
        except OSError:
            return

        cached = self._thumb_cache.get(cache_key)
        thumb_lbl = tk.Label(
            card,
            text="" if cached is not None else "Cargando vista previa...",
            image=cached if cached is not None else "",
            font=self._f_event_text,
            bg="#151F32",
            fg="#64748B",
            cursor="hand2",
            anchor="w",
        )
        thumb_lbl.pack(fill="x", padx=round(10 * s), pady=(round(2 * s), round(8 * s)))
        thumb_lbl.bind("<Button-1>", lambda _e, p=img_path: self._open_image_file(p))

        if cached is None:
            self._request_thumbnail_async(cache_key, thumb_lbl)

    def _request_thumbnail_async(self, cache_key: tuple[str, int], target_lbl: tk.Label) -> None:
        waiting = self._thumb_inflight.get(cache_key)
        if waiting is not None:
            waiting.append(target_lbl)
            return
        self._thumb_inflight[cache_key] = [target_lbl]
        max_w = round(340 * self._scale)
        max_h = round(170 * self._scale)
        img_path = cache_key[0]

        def _worker() -> None:
            pil_thumb = _decode_thumbnail_pil(img_path, max_w, max_h)
            self.enqueue(lambda: self._on_thumbnail_ready(cache_key, pil_thumb))

        try:
            self._thumb_executor.submit(_worker)
        except Exception:
            self._thumb_inflight.pop(cache_key, None)

    def _on_thumbnail_ready(self, cache_key: tuple[str, int], pil_thumb: Image.Image | None) -> None:
        waiting = self._thumb_inflight.pop(cache_key, [])
        if pil_thumb is None:
            for lbl in waiting:
                if lbl.winfo_exists():
                    lbl.configure(text="Vista previa no disponible (usa Abrir o Copiar)")
            return

        try:
            tk_img = ImageTk.PhotoImage(pil_thumb, master=self.root)
        except Exception:
            return

        self._thumb_cache[cache_key] = tk_img
        while len(self._thumb_cache) > MAX_THUMB_CACHE:
            oldest_key = next(iter(self._thumb_cache))
            if oldest_key == cache_key:
                break
            self._thumb_cache.pop(oldest_key, None)

        for lbl in waiting:
            if lbl.winfo_exists():
                lbl.configure(image=tk_img, text="")

    def _copy_entry_text(self, button: tk.Label, text: str) -> None:
        self._on_copy_history_text(text)
        self._flash_copy_button(button)

    def _copy_entry_image(self, button: tk.Label, image_path: str) -> None:
        if self._on_copy_history_image is not None:
            self._on_copy_history_image(image_path)
        self._flash_copy_button(button)

    def _flash_copy_button(self, button: tk.Label) -> None:
        try:
            button._base_bg = "#14532D"  # type: ignore[attr-defined]
            button._hover_bg = "#166534"  # type: ignore[attr-defined]
            button.configure(image=self._check_icon_tk, bg="#14532D")

            def _restore(b: tk.Label = button) -> None:
                if b.winfo_exists():
                    b._base_bg = "#1E293B"  # type: ignore[attr-defined]
                    b._hover_bg = "#334155"  # type: ignore[attr-defined]
                    b.configure(image=self._clip_icon_tk, bg="#1E293B")

            self.root.after(1200, _restore)
        except Exception:
            pass

    def _open_image_file(self, image_path: str) -> None:
        try:
            if Path(image_path).exists():
                os.startfile(image_path)
        except Exception:
            pass

    def show(self) -> None:
        def _do_show() -> None:
            self._is_visible = True
            if self._dirty_snapshot is not None:
                snap = self._dirty_snapshot
                self._dirty_snapshot = None
                self._apply_snapshot(snap)
            self._refresh_tab_buttons()
            self._show_active_tab_container()
            self.root.deiconify()
            self.root.lift()
            self.root.focus_force()

        self.enqueue(_do_show)

    def hide(self) -> None:
        self._is_visible = False
        self.root.withdraw()

    def close_forever(self) -> None:
        self._thumb_executor.shutdown(wait=False, cancel_futures=True)
        self.enqueue(self.root.quit)

    def run(self) -> None:
        try:
            self.root.mainloop()
        finally:
            self._thumb_executor.shutdown(wait=False, cancel_futures=True)
            try:
                self.root.destroy()
            except Exception:
                pass
