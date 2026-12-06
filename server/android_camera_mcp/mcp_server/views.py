"""Persistent named camera views, stored separately for each device."""

from __future__ import annotations

import hashlib
import json
import logging
import os
import re
import tempfile
from pathlib import Path
from typing import Any

logger = logging.getLogger("mcp_camera")
_NAME = re.compile(r"[a-z0-9][a-z0-9_-]{0,39}\Z")
_SAFE_DEVICE = re.compile(r"[A-Za-z0-9_-]+\Z")


def normalize_name(name: str) -> str:
    """Return a canonical view name or raise ValueError."""
    if not isinstance(name, str):
        raise ValueError("view name must be 1–40 letters, digits, underscores or hyphens")
    normalized = name.lower()
    if not _NAME.fullmatch(normalized):
        raise ValueError("view name must start with a letter or digit and contain only a-z, 0-9, _ or - (max 40)")
    return normalized


class ViewStore:
    """Store each device's named views in one atomically replaced JSON file."""

    def __init__(self, root: Path):
        self.root = Path(root).expanduser()

    def _path(self, device_id: str) -> Path:
        if len(device_id) <= 100 and _SAFE_DEVICE.fullmatch(device_id):
            safe = device_id
        else:
            prefix = re.sub(r"[^A-Za-z0-9_-]", "_", device_id)[:60] or "device"
            digest = hashlib.sha256(device_id.encode("utf-8")).hexdigest()[:12]
            safe = f"{prefix}-{digest}"
        return self.root / f"{safe}.json"

    def _read(self, device_id: str) -> dict[str, dict[str, Any]]:
        path = self._path(device_id)
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
            if not isinstance(data, dict) or not all(isinstance(value, dict) for value in data.values()):
                raise ValueError("expected a mapping of views")
            return data
        except FileNotFoundError:
            return {}
        except (OSError, UnicodeError, ValueError) as exc:
            logger.warning("Could not read camera views from %s: %s", path, exc)
            return {}

    def _write(self, device_id: str, views: dict[str, dict[str, Any]]) -> None:
        self.root.mkdir(parents=True, exist_ok=True)
        path = self._path(device_id)
        temp_path: Path | None = None
        try:
            with tempfile.NamedTemporaryFile("w", encoding="utf-8", dir=self.root, prefix=f".{path.stem}-", suffix=".tmp", delete=False) as stream:
                temp_path = Path(stream.name)
                json.dump(views, stream, indent=2, ensure_ascii=False)
                stream.write("\n")
                stream.flush()
                os.fsync(stream.fileno())
            os.replace(temp_path, path)
        finally:
            if temp_path is not None:
                temp_path.unlink(missing_ok=True)

    def list(self, device_id: str) -> list[dict[str, Any]]:
        """Return views in name order."""
        views = self._read(device_id)
        return [views[name] for name in sorted(views)]

    def get(self, device_id: str, name: str) -> dict[str, Any] | None:
        """Return a view by canonical name, if present."""
        return self._read(device_id).get(normalize_name(name))

    def save(self, device_id: str, view: dict[str, Any]) -> None:
        """Insert or replace a view."""
        name = normalize_name(view["name"])
        views = self._read(device_id)
        views[name] = {**view, "name": name}
        self._write(device_id, views)

    def delete(self, device_id: str, name: str) -> bool:
        """Delete a view and report whether it existed."""
        name = normalize_name(name)
        views = self._read(device_id)
        if name not in views:
            return False
        del views[name]
        self._write(device_id, views)
        return True
