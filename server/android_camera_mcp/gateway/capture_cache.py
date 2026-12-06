"""Bounded in-memory cache for full-resolution captures."""

from __future__ import annotations

import secrets
import threading
import time
from collections import OrderedDict
from dataclasses import dataclass
from typing import Callable


@dataclass
class _Entry:
    device_id: str
    jpeg: bytes
    meta: dict
    created_at: float


class CaptureCache:
    """Keep recent JPEGs by insertion TTL and evict least recently used entries."""

    def __init__(
        self,
        ttl_s: float = 300,
        max_per_device: int = 3,
        max_total_bytes: int = 80 * 1024 * 1024,
        clock: Callable[[], float] = time.monotonic,
    ) -> None:
        if ttl_s <= 0 or max_per_device < 1 or max_total_bytes < 1:
            raise ValueError("cache limits must be positive")
        self.ttl_s = ttl_s
        self.max_per_device = max_per_device
        self.max_total_bytes = max_total_bytes
        self._clock = clock
        self._entries: OrderedDict[str, _Entry] = OrderedDict()
        self._total_bytes = 0
        self._lock = threading.RLock()

    def _remove(self, capture_id: str) -> None:
        self._total_bytes -= len(self._entries.pop(capture_id).jpeg)

    def _expire(self, now: float) -> None:
        for capture_id, entry in list(self._entries.items()):
            if now - entry.created_at >= self.ttl_s:
                self._remove(capture_id)

    def put(self, device_id: str, jpeg: bytes, meta: dict) -> str:
        """Store a JPEG and return its opaque capture id."""
        if not isinstance(jpeg, bytes):
            raise TypeError("jpeg must be bytes")
        if len(jpeg) > self.max_total_bytes:
            raise ValueError("JPEG exceeds capture cache byte limit")
        with self._lock:
            self._expire(self._clock())
            capture_id = f"cap-{secrets.token_hex(4)}"
            while capture_id in self._entries:
                capture_id = f"cap-{secrets.token_hex(4)}"
            self._entries[capture_id] = _Entry(
                device_id=device_id,
                jpeg=jpeg,
                meta=dict(meta),
                created_at=self._clock(),
            )
            self._total_bytes += len(jpeg)
            while sum(entry.device_id == device_id for entry in self._entries.values()) > self.max_per_device:
                oldest = next(key for key, entry in self._entries.items() if entry.device_id == device_id)
                self._remove(oldest)
            while self._total_bytes > self.max_total_bytes:
                self._remove(next(iter(self._entries)))
            return capture_id

    def get(self, capture_id: str) -> tuple[bytes, dict] | None:
        """Return a cached JPEG and metadata, refreshing its LRU position."""
        with self._lock:
            self._expire(self._clock())
            entry = self._entries.get(capture_id)
            if entry is None:
                return None
            self._entries.move_to_end(capture_id)
            return entry.jpeg, dict(entry.meta)

    def info(self) -> dict:
        """List live captures and current memory use, oldest first."""
        with self._lock:
            now = self._clock()
            self._expire(now)
            return {
                "total_bytes": self._total_bytes,
                "captures": [
                    {
                        "capture_id": capture_id,
                        "device_id": entry.device_id,
                        "bytes": len(entry.jpeg),
                        "age_s": max(0.0, now - entry.created_at),
                        "expires_in_s": max(0.0, self.ttl_s - (now - entry.created_at)),
                        "meta": dict(entry.meta),
                    }
                    for capture_id, entry in self._entries.items()
                ],
            }
