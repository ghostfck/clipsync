"""Native Windows clipboard monitor using pywin32 AddClipboardFormatListener (zero polling)."""

from __future__ import annotations

import ctypes
import threading
import time
from typing import Callable

import win32clipboard
import win32con
import win32gui
from PIL import Image, ImageGrab

from .image_store import PreparedImage, encode_for_windows_clipboard, prepare_image_bytes, prepare_pil_image
from .state import AntiLoopGuard

WM_CLIPBOARDUPDATE = 0x031D
_USER32 = ctypes.windll.user32
CF_PNG = win32clipboard.RegisterClipboardFormat("PNG")
CF_DIBV5 = getattr(win32con, "CF_DIBV5", 17)


def read_clipboard_text(retries: int = 5, delay: float = 0.04) -> str | None:
    """Safely read UTF-8 plain text from the Windows clipboard."""
    last_error: Exception | None = None
    for _ in range(retries):
        try:
            win32clipboard.OpenClipboard()
            try:
                if not win32clipboard.IsClipboardFormatAvailable(win32con.CF_UNICODETEXT):
                    return None
                data = win32clipboard.GetClipboardData(win32con.CF_UNICODETEXT)
                return str(data) if data is not None else None
            finally:
                win32clipboard.CloseClipboard()
        except Exception as exc:
            last_error = exc
            time.sleep(delay)
    if last_error:
        raise RuntimeError(f"No se pudo leer el portapapeles de Windows: {last_error}") from last_error
    return None


def read_clipboard_image(retries: int = 5, delay: float = 0.04) -> PreparedImage | None:
    """Safely read an image from the Windows clipboard (PNG or CF_DIB/CF_DIBV5).

    Returns ``None`` if the clipboard has text (text takes priority) or no image format.
    """
    has_png = False
    has_dib = False
    raw_png: bytes | None = None

    for _ in range(retries):
        try:
            win32clipboard.OpenClipboard()
            try:
                if win32clipboard.IsClipboardFormatAvailable(win32con.CF_UNICODETEXT):
                    txt = win32clipboard.GetClipboardData(win32con.CF_UNICODETEXT)
                    if txt:
                        return None
                if win32clipboard.IsClipboardFormatAvailable(CF_PNG):
                    data = win32clipboard.GetClipboardData(CF_PNG)
                    if data:
                        raw_png = bytes(data)
                        has_png = True
                elif (
                    win32clipboard.IsClipboardFormatAvailable(win32con.CF_DIB)
                    or win32clipboard.IsClipboardFormatAvailable(CF_DIBV5)
                ):
                    has_dib = True
                break
            finally:
                win32clipboard.CloseClipboard()
        except Exception:
            time.sleep(delay)

    if has_png and raw_png:
        return prepare_image_bytes(raw_png)

    if has_dib:
        for _ in range(retries):
            try:
                grabbed = ImageGrab.grabclipboard()
                if isinstance(grabbed, Image.Image):
                    return prepare_pil_image(grabbed)
                return None
            except Exception:
                time.sleep(delay)

    return None


def write_clipboard_image(
    raw_bytes: bytes,
    guard: AntiLoopGuard | None = None,
    retries: int = 6,
    delay: float = 0.05,
) -> tuple[int, int]:
    """Safely write an image into the Windows clipboard as both CF_DIB and PNG."""
    dib_bytes, png_bytes, width, height = encode_for_windows_clipboard(raw_bytes)
    if guard is not None:
        guard.record_bytes(raw_bytes)
        guard.record_bytes(png_bytes)
        guard.record_bytes(dib_bytes)

    last_error: Exception | None = None
    for _ in range(retries):
        try:
            win32clipboard.OpenClipboard()
            try:
                win32clipboard.EmptyClipboard()
                win32clipboard.SetClipboardData(win32con.CF_DIB, dib_bytes)
                win32clipboard.SetClipboardData(CF_PNG, png_bytes)
                return width, height
            finally:
                win32clipboard.CloseClipboard()
        except Exception as exc:
            last_error = exc
            time.sleep(delay)
    raise RuntimeError(f"No se pudo escribir la imagen en el portapapeles de Windows: {last_error}")


def write_clipboard_text(text: str, retries: int = 6, delay: float = 0.05) -> None:
    """Safely write UTF-8 plain text to the Windows clipboard."""
    last_error: Exception | None = None
    for _ in range(retries):
        try:
            win32clipboard.OpenClipboard()
            try:
                win32clipboard.EmptyClipboard()
                win32clipboard.SetClipboardData(win32con.CF_UNICODETEXT, text)
                return
            finally:
                win32clipboard.CloseClipboard()
        except Exception as exc:
            last_error = exc
            time.sleep(delay)
    raise RuntimeError(f"No se pudo escribir en el portapapeles de Windows: {last_error}")


class WindowsClipboardWatcher:
    """Event-driven clipboard watcher backed by a hidden Win32 message-only window."""

    _class_counter = 0
    _class_lock = threading.Lock()

    def __init__(
        self,
        guard: AntiLoopGuard,
        on_local_copy: Callable[[str], None],
        on_local_image: Callable[[PreparedImage], None] | None = None,
        on_error: Callable[[str], None] | None = None,
    ) -> None:
        self._guard = guard
        self._on_local_copy = on_local_copy
        self._on_local_image = on_local_image
        self._on_error = on_error
        self._thread: threading.Thread | None = None
        self._hwnd: int | None = None
        self._ready = threading.Event()
        self._running = False
        self._write_lock = threading.Lock()

    def start(self) -> None:
        if self._thread and self._thread.is_alive():
            return
        self._ready.clear()
        self._running = True
        self._thread = threading.Thread(target=self._run_loop, name="ClipSync-Clipboard", daemon=True)
        self._thread.start()
        self._ready.wait(timeout=3.0)

    def stop(self) -> None:
        self._running = False
        hwnd = self._hwnd
        if hwnd:
            try:
                win32gui.PostMessage(hwnd, win32con.WM_CLOSE, 0, 0)
            except Exception:
                pass
        if self._thread and self._thread.is_alive():
            self._thread.join(timeout=2.0)
        self._thread = None
        self._hwnd = None

    def inject_remote_text(self, text: str) -> None:
        """Write text received from Android into the Windows clipboard without re-broadcasting."""
        with self._write_lock:
            self._guard.record(text)
            try:
                write_clipboard_text(text)
            except Exception as exc:
                if self._on_error:
                    self._on_error(str(exc))
                raise

    def inject_remote_image(self, raw_bytes: bytes) -> tuple[int, int]:
        """Write an image received from Android into the Windows clipboard without re-broadcasting."""
        with self._write_lock:
            try:
                return write_clipboard_image(raw_bytes, guard=self._guard)
            except Exception as exc:
                if self._on_error:
                    self._on_error(str(exc))
                raise

    def _run_loop(self) -> None:
        with self._class_lock:
            WindowsClipboardWatcher._class_counter += 1
            class_name = f"ClipSyncClipboardListener_{WindowsClipboardWatcher._class_counter}"

        wc = win32gui.WNDCLASS()
        wc.lpfnWndProc = self._wnd_proc
        wc.lpszClassName = class_name
        wc.hInstance = win32gui.GetModuleHandle(None)

        try:
            class_atom = win32gui.RegisterClass(wc)
            hwnd = win32gui.CreateWindow(
                class_atom,
                class_name,
                0,
                0,
                0,
                0,
                0,
                win32con.HWND_MESSAGE,
                0,
                wc.hInstance,
                None,
            )
            self._hwnd = hwnd
            if not _USER32.AddClipboardFormatListener(hwnd):
                raise RuntimeError("Windows rechazó el registro del monitor de portapapeles.")
            self._ready.set()
            win32gui.PumpMessages()
        except Exception as exc:
            self._ready.set()
            if self._on_error:
                self._on_error(f"Error en el monitor del portapapeles: {exc}")
        finally:
            if self._hwnd:
                try:
                    _USER32.RemoveClipboardFormatListener(self._hwnd)
                except Exception:
                    pass
                self._hwnd = None
            try:
                win32gui.UnregisterClass(class_name, wc.hInstance)
            except Exception:
                pass

    def _wnd_proc(self, hwnd: int, msg: int, wparam: int, lparam: int) -> int:
        if msg == WM_CLIPBOARDUPDATE and self._running:
            self._handle_clipboard_update()
            return 0
        if msg == win32con.WM_CLOSE:
            win32gui.DestroyWindow(hwnd)
            return 0
        if msg == win32con.WM_DESTROY:
            win32gui.PostQuitMessage(0)
            return 0
        return win32gui.DefWindowProc(hwnd, msg, wparam, lparam)

    def _handle_clipboard_update(self) -> None:
        try:
            text = read_clipboard_text()
        except Exception as exc:
            if self._on_error:
                self._on_error(str(exc))
            return

        if text:
            if self._guard.should_ignore(text):
                return
            self._guard.record(text)
            try:
                self._on_local_copy(text)
            except Exception as exc:
                if self._on_error:
                    self._on_error(f"No se pudo enviar el texto copiado: {exc}")
            return

        if self._on_local_image is None:
            return

        try:
            prepared = read_clipboard_image()
        except ValueError as exc:
            if self._on_error:
                self._on_error(str(exc))
            return
        except Exception:
            return

        if prepared is None:
            return
        if self._guard.should_ignore_bytes(prepared.raw_bytes):
            return

        self._guard.record_bytes(prepared.raw_bytes)
        try:
            self._on_local_image(prepared)
        except Exception as exc:
            if self._on_error:
                self._on_error(f"No se pudo enviar la imagen copiada: {exc}")
