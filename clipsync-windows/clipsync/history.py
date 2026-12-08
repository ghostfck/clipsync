"""Thread-safe persistent activity and clipboard history store with configurable retention."""

from __future__ import annotations

import json
import threading
import time
import uuid
from dataclasses import dataclass, asdict
from datetime import datetime
from pathlib import Path
from typing import Callable, Literal

from .config import MAX_HISTORY_IMAGE_BYTES, get_config_dir, get_images_dir

EntryKind = Literal["sent", "received", "system", "error"]

RETENTION_OPTIONS: list[tuple[str, str]] = [
    ("daily", "Diario (24 h)"),
    ("weekly", "Semanal (7 días)"),
    ("monthly", "Mensual (30 días)"),
    ("on_close", "Al cerrar"),
    ("never", "Nunca"),
]

RETENTION_SECONDS: dict[str, float | None] = {
    "daily": 86_400.0,
    "weekly": 7 * 86_400.0,
    "monthly": 30 * 86_400.0,
    "on_close": None,
    "never": None,
}

RETENTION_LABEL_TO_KEY: dict[str, str] = {label: key for key, label in RETENTION_OPTIONS}
RETENTION_KEY_TO_LABEL: dict[str, str] = {key: label for key, label in RETENTION_OPTIONS}

MAX_ENTRIES = 100
MAX_SYSTEM_EVENTS = 15
MAX_HISTORY_TEXT_BYTES = 20 * 1024 * 1024  # 20 MB cap so large clips never bloat disk/RAM


@dataclass
class LogEntry:
    id: str
    timestamp: float
    kind: EntryKind
    summary: str
    text: str | None = None
    byte_len: int = 0
    image_id: str | None = None
    image_path: str | None = None
    image_width: int = 0
    image_height: int = 0
    mime_type: str | None = None

    @property
    def is_text_entry(self) -> bool:
        return self.kind in ("sent", "received") and bool(self.text)

    @property
    def is_image_entry(self) -> bool:
        return self.kind in ("sent", "received") and bool(self.image_path)

    @property
    def is_media_entry(self) -> bool:
        return self.is_text_entry or self.is_image_entry

    @property
    def time_label(self) -> str:
        return datetime.fromtimestamp(self.timestamp).strftime("%H:%M:%S")


class HistoryStore:
    """Stores connection events and sent/received clipboard texts & images with auto-pruning."""

    def __init__(
        self,
        retention: str = "daily",
        storage_path: Path | None = None,
        images_dir: Path | None = None,
    ) -> None:
        self._lock = threading.RLock()
        self._path = storage_path or (get_config_dir() / "history.json")
        self._images_dir = images_dir or (
            self._path.parent / "images" if storage_path is not None else get_images_dir()
        )
        self._images_dir.mkdir(parents=True, exist_ok=True)
        self._retention = retention if retention in RETENTION_KEY_TO_LABEL else "daily"
        self._entries: list[LogEntry] = []
        self._listeners: list[Callable[[list[LogEntry]], None]] = []
        self._load()
        self.prune_expired()
        self._sweep_orphan_images_locked()

    @property
    def images_dir(self) -> Path:
        return self._images_dir

    @property
    def retention(self) -> str:
        with self._lock:
            return self._retention

    def subscribe(self, callback: Callable[[list[LogEntry]], None]) -> None:
        with self._lock:
            self._listeners.append(callback)

    def entries(self) -> list[LogEntry]:
        with self._lock:
            return list(self._entries)

    def add_event(self, summary: str, is_error: bool = False) -> LogEntry:
        kind: EntryKind = "error" if is_error else "system"
        now = time.time()
        with self._lock:
            # Collapse identical consecutive system/error events to avoid log spam
            if self._entries:
                head = self._entries[0]
                if not head.is_media_entry and head.kind == kind and head.summary == summary:
                    head.timestamp = now
                    self._save_locked()
                    updated = head
                    notify = True
                else:
                    updated = None
                    notify = False
            else:
                updated = None
                notify = False
        if notify and updated is not None:
            self._notify()
            return updated

        entry = LogEntry(
            id=uuid.uuid4().hex[:10],
            timestamp=now,
            kind=kind,
            summary=summary,
            text=None,
            byte_len=0,
        )
        return self._insert(entry)

    def add_text(self, kind: Literal["sent", "received"], text: str, peer_label: str = "Android") -> LogEntry:
        byte_len = len(text.encode("utf-8"))
        summary = f"Enviado a {peer_label}" if kind == "sent" else f"Recibido desde {peer_label}"
        entry = LogEntry(
            id=uuid.uuid4().hex[:10],
            timestamp=time.time(),
            kind=kind,
            summary=summary,
            text=text,
            byte_len=byte_len,
        )
        return self._insert(entry)

    def add_image(
        self,
        kind: Literal["sent", "received"],
        image_id: str,
        image_path: Path | str,
        byte_len: int,
        width: int,
        height: int,
        mime_type: str,
        peer_label: str = "Android",
    ) -> LogEntry:
        summary = f"Imagen enviada a {peer_label}" if kind == "sent" else f"Imagen desde {peer_label}"
        entry = LogEntry(
            id=uuid.uuid4().hex[:10],
            timestamp=time.time(),
            kind=kind,
            summary=summary,
            text=None,
            byte_len=byte_len,
            image_id=image_id,
            image_path=str(image_path),
            image_width=width,
            image_height=height,
            mime_type=mime_type,
        )
        return self._insert(entry)

    def get_image_entry(self, image_id: str) -> LogEntry | None:
        with self._lock:
            for e in self._entries:
                if e.is_image_entry and e.image_id == image_id:
                    return e
        return None

    def _delete_image_files(self, entries: list[LogEntry]) -> None:
        for e in entries:
            if e.image_path:
                try:
                    p = Path(e.image_path)
                    if p.exists():
                        p.unlink()
                except Exception:
                    pass

    def _sweep_orphan_images_locked(self) -> None:
        try:
            referenced = {Path(e.image_path).resolve() for e in self._entries if e.image_path}
            if not self._images_dir.exists():
                return
            for file in self._images_dir.iterdir():
                if file.is_file() and file.resolve() not in referenced:
                    try:
                        file.unlink()
                    except Exception:
                        pass
        except Exception:
            pass

    def clear_all(self) -> int:
        """Delete ALL history entries (texts, images, and connection/system events) plus image files."""
        with self._lock:
            removed_entries = list(self._entries)
            if not removed_entries:
                return 0
            self._entries = []
            self._delete_image_files(removed_entries)
            self._save_locked()
        self._notify()
        return len(removed_entries)

    def clear_texts(self) -> int:
        """Backwards-compatible alias that clears the full activity log including connection events."""
        return self.clear_all()

    def set_retention(self, retention: str) -> None:
        if retention not in RETENTION_KEY_TO_LABEL:
            return
        with self._lock:
            self._retention = retention
        if self.prune_expired() == 0:
            with self._lock:
                self._save_locked()

    def prune_expired(self, now: float | None = None) -> int:
        """Remove ALL entries (texts, images, and connection/system events) older than retention window."""
        current = now if now is not None else time.time()
        with self._lock:
            max_age = RETENTION_SECONDS.get(self._retention)
            if max_age is None:
                return 0
            kept: list[LogEntry] = []
            expired: list[LogEntry] = []
            for e in self._entries:
                if (current - e.timestamp) <= max_age:
                    kept.append(e)
                else:
                    expired.append(e)
            if expired:
                self._entries = kept
                self._delete_image_files(expired)
                self._save_locked()
        if expired:
            self._notify()
        return len(expired)

    def on_app_close(self) -> None:
        """If retention is 'on_close', purge all entries (including connection events) on shutdown."""
        with self._lock:
            if self._retention == "on_close":
                removed = list(self._entries)
                self._entries = []
                self._delete_image_files(removed)
            self._save_locked()

    def _insert(self, entry: LogEntry) -> LogEntry:
        with self._lock:
            self._entries.insert(0, entry)
            # Keep total entries, system events, text bytes, and image bytes bounded
            sys_count = 0
            text_bytes = 0
            image_bytes = 0
            kept_text_entries = 0
            kept_image_entries = 0
            trimmed: list[LogEntry] = []
            evicted: list[LogEntry] = []
            for item in self._entries:
                if len(trimmed) >= MAX_ENTRIES:
                    evicted.append(item)
                    continue
                if not item.is_media_entry:
                    sys_count += 1
                    if sys_count > MAX_SYSTEM_EVENTS:
                        evicted.append(item)
                        continue
                elif item.is_text_entry:
                    if kept_text_entries > 0 and (text_bytes + item.byte_len) > MAX_HISTORY_TEXT_BYTES:
                        evicted.append(item)
                        continue
                    text_bytes += item.byte_len
                    kept_text_entries += 1
                elif item.is_image_entry:
                    if kept_image_entries > 0 and (image_bytes + item.byte_len) > MAX_HISTORY_IMAGE_BYTES:
                        evicted.append(item)
                        continue
                    image_bytes += item.byte_len
                    kept_image_entries += 1
                trimmed.append(item)
            self._entries = trimmed
            if evicted:
                self._delete_image_files(evicted)
            self._save_locked()
        self._notify()
        return entry

    def _load(self) -> None:
        if not self._path.exists():
            return
        try:
            raw = json.loads(self._path.read_text(encoding="utf-8"))
            items = raw.get("entries", []) if isinstance(raw, dict) else []
            loaded: list[LogEntry] = []
            for item in items:
                kind = item.get("kind", "system")
                if kind not in ("sent", "received", "system", "error"):
                    continue
                img_path = item.get("image_path")
                if img_path and not Path(img_path).exists():
                    continue
                loaded.append(
                    LogEntry(
                        id=str(item.get("id") or uuid.uuid4().hex[:10]),
                        timestamp=float(item.get("timestamp", time.time())),
                        kind=kind,
                        summary=str(item.get("summary", "")),
                        text=item.get("text"),
                        byte_len=int(item.get("byte_len", 0)),
                        image_id=item.get("image_id"),
                        image_path=img_path,
                        image_width=int(item.get("image_width", 0)),
                        image_height=int(item.get("image_height", 0)),
                        mime_type=item.get("mime_type"),
                    )
                )
            self._entries = loaded[:MAX_ENTRIES]
        except Exception:
            self._entries = []

    def _save_locked(self) -> None:
        try:
            self._path.parent.mkdir(parents=True, exist_ok=True)
            entries_to_write = [] if self._retention == "on_close" else self._entries
            payload = {
                "retention": self._retention,
                "entries": [asdict(e) for e in entries_to_write],
            }
            self._path.write_text(
                json.dumps(payload, ensure_ascii=False, separators=(",", ":")),
                encoding="utf-8",
            )
        except Exception:
            pass

    def _notify(self) -> None:
        snap = self.entries()
        with self._lock:
            listeners = list(self._listeners)
        for cb in listeners:
            try:
                cb(snap)
            except Exception:
                pass
