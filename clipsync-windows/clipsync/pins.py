"""Thread-safe persistent pinned texts store with timestamp-based bidirectional sync merge."""

from __future__ import annotations

import json
import threading
import time
from dataclasses import dataclass, asdict
from datetime import datetime
from pathlib import Path
from typing import Callable

from .config import get_config_dir
from .state import compute_text_hash

TOMBSTONE_TTL_MS = 90 * 24 * 3600 * 1000  # Keep deletion markers 90 days for offline sync


def pin_id_for_text(text: str) -> str:
    return compute_text_hash(text)[:16]


@dataclass
class PinnedItem:
    id: str
    text: str
    created_at: int  # Unix epoch milliseconds
    updated_at: int  # Unix epoch milliseconds
    deleted: bool = False

    @property
    def byte_len(self) -> int:
        return len(self.text.encode("utf-8"))

    @property
    def time_label(self) -> str:
        return datetime.fromtimestamp(self.updated_at / 1000.0).strftime("%H:%M:%S")

    def to_wire(self) -> dict:
        return {
            "id": self.id,
            "text": "" if self.deleted else self.text,
            "created_at": self.created_at,
            "updated_at": self.updated_at,
            "deleted": self.deleted,
        }


class PinnedStore:
    """Persists pinned texts independently of history retention and merges remote changes cleanly."""

    def __init__(self, storage_path: Path | None = None) -> None:
        self._lock = threading.RLock()
        self._path = storage_path or (get_config_dir() / "pins.json")
        self._records: dict[str, PinnedItem] = {}
        self._listeners: list[Callable[[list[PinnedItem]], None]] = []
        self._load()
        self._prune_old_tombstones_locked()

    def subscribe(self, callback: Callable[[list[PinnedItem]], None]) -> None:
        with self._lock:
            self._listeners.append(callback)

    def active_items(self) -> list[PinnedItem]:
        with self._lock:
            active = [item for item in self._records.values() if not item.deleted]
            active.sort(key=lambda x: x.updated_at, reverse=True)
            return active

    def active_ids(self) -> set[str]:
        with self._lock:
            return {item.id for item in self._records.values() if not item.deleted}

    def is_pinned(self, text: str) -> bool:
        pid = pin_id_for_text(text)
        with self._lock:
            rec = self._records.get(pid)
            return rec is not None and not rec.deleted

    def all_wire_records(self) -> list[dict]:
        with self._lock:
            self._prune_old_tombstones_locked()
            return [item.to_wire() for item in self._records.values()]

    def pin(self, text: str) -> PinnedItem:
        pid = pin_id_for_text(text)
        now_ms = int(time.time() * 1000)
        with self._lock:
            existing = self._records.get(pid)
            created = existing.created_at if existing else now_ms
            item = PinnedItem(
                id=pid,
                text=text,
                created_at=created,
                updated_at=max(now_ms, (existing.updated_at + 1) if existing else now_ms),
                deleted=False,
            )
            self._records[pid] = item
            self._save_locked()
        self._notify()
        return item

    def unpin_by_id(self, pin_id: str) -> bool:
        now_ms = int(time.time() * 1000)
        with self._lock:
            existing = self._records.get(pin_id)
            if existing is None or existing.deleted:
                return False
            self._records[pin_id] = PinnedItem(
                id=pin_id,
                text="",
                created_at=existing.created_at,
                updated_at=max(now_ms, existing.updated_at + 1),
                deleted=True,
            )
            self._save_locked()
        self._notify()
        return True

    def toggle(self, text: str) -> bool:
        """Toggle pin state for text. Returns True if now pinned, False if unpinned."""
        pid = pin_id_for_text(text)
        with self._lock:
            existing = self._records.get(pid)
            currently_pinned = existing is not None and not existing.deleted
        if currently_pinned:
            self.unpin_by_id(pid)
            return False
        self.pin(text)
        return True

    def merge_remote(self, remote_items: list[dict]) -> tuple[bool, bool]:
        """
        Merge remote pin records by latest updated_at timestamp.
        Returns (local_changed, remote_needs_update).
        """
        local_changed = False
        seen_remote_ids: set[str] = set()
        remote_needs_update = False

        with self._lock:
            for raw in remote_items:
                if not isinstance(raw, dict):
                    continue
                pid = str(raw.get("id", "")).strip()
                if not pid:
                    continue
                seen_remote_ids.add(pid)
                deleted = bool(raw.get("deleted", False))
                text = str(raw.get("text", ""))
                if not deleted and not text:
                    continue
                updated_at = int(raw.get("updated_at", 0))
                created_at = int(raw.get("created_at", updated_at))

                local = self._records.get(pid)
                if local is None or updated_at > local.updated_at:
                    self._records[pid] = PinnedItem(
                        id=pid,
                        text="" if deleted else text,
                        created_at=created_at,
                        updated_at=updated_at,
                        deleted=deleted,
                    )
                    local_changed = True
                elif local.updated_at > updated_at:
                    remote_needs_update = True

            # Check if we have local records that remote didn't know about
            for pid in self._records:
                if pid not in seen_remote_ids:
                    remote_needs_update = True
                    break

            if local_changed:
                self._prune_old_tombstones_locked()
                self._save_locked()

        if local_changed:
            self._notify()
        return local_changed, remote_needs_update

    def _prune_old_tombstones_locked(self) -> None:
        cutoff = int(time.time() * 1000) - TOMBSTONE_TTL_MS
        expired = [
            pid for pid, item in self._records.items()
            if item.deleted and item.updated_at < cutoff
        ]
        for pid in expired:
            del self._records[pid]

    def _load(self) -> None:
        if not self._path.exists():
            return
        try:
            raw = json.loads(self._path.read_text(encoding="utf-8"))
            items = raw.get("items", []) if isinstance(raw, dict) else []
            for obj in items:
                pid = str(obj.get("id", "")).strip()
                if not pid:
                    continue
                deleted = bool(obj.get("deleted", False))
                text = str(obj.get("text", ""))
                if not deleted and not text:
                    continue
                self._records[pid] = PinnedItem(
                    id=pid,
                    text="" if deleted else text,
                    created_at=int(obj.get("created_at", 0)),
                    updated_at=int(obj.get("updated_at", 0)),
                    deleted=deleted,
                )
        except Exception:
            self._records = {}

    def _save_locked(self) -> None:
        try:
            self._path.parent.mkdir(parents=True, exist_ok=True)
            payload = {"items": [asdict(item) for item in self._records.values()]}
            self._path.write_text(json.dumps(payload, indent=2, ensure_ascii=False), encoding="utf-8")
        except Exception:
            pass

    def _notify(self) -> None:
        snap = self.active_items()
        with self._lock:
            listeners = list(self._listeners)
        for cb in listeners:
            try:
                cb(snap)
            except Exception:
                pass
