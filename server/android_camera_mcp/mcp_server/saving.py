"""Save MCP JPEGs in the client project or an optional capture archive."""

from __future__ import annotations

import json
import logging
import os
import re
import tempfile
from datetime import datetime
from pathlib import Path

logger = logging.getLogger("mcp_camera")

DEFAULT_ARCHIVE_DIR = Path("~/.android-camera-mcp/captures")

# Allowed file extensions per payload type (first one is used by the archive).
SUFFIXES = {
    "image/jpeg": (".jpg", ".jpeg"),
    "image/png": (".png",),
    "video/mp4": (".mp4",),
}


def resolve_save_path(save_to: str, root: Path, mime_type: str = "image/jpeg") -> Path:
    """Resolve a save path within root or an explicitly allowed directory.
    The extension must match the payload type (.jpg/.jpeg, .png or .mp4)."""
    root = root.expanduser().resolve()
    requested = Path(save_to).expanduser()
    path = (requested if requested.is_absolute() else root / requested).resolve()
    suffixes = SUFFIXES.get(mime_type, SUFFIXES["image/jpeg"])
    if path.suffix.lower() not in suffixes:
        if mime_type == "image/jpeg":
            raise ValueError("save_to must end in .jpg or .jpeg")
        raise ValueError(f"save_to must end in {' or '.join(suffixes)} for {mime_type}")

    allowed = [root]
    for directory in os.environ.get("ANDROID_CAMERA_MCP_SAVE_DIRS", "").split(os.pathsep):
        if directory:
            allowed.append(Path(directory).expanduser().resolve())
    if not any(path.is_relative_to(directory) for directory in allowed):
        raise ValueError(
            "save_to must be inside the MCP working directory or ANDROID_CAMERA_MCP_SAVE_DIRS"
        )
    return path


def save_jpeg(data: bytes, path: Path, overwrite: bool = False) -> Path:
    """Atomically write a JPEG, refusing existing files by default."""
    path.parent.mkdir(parents=True, exist_ok=True)
    if not overwrite and path.exists():
        raise FileExistsError(f"file already exists: {path}")

    temp_path: Path | None = None
    try:
        with tempfile.NamedTemporaryFile(
            mode="wb", dir=path.parent, prefix=f".{path.name}.", suffix=".tmp", delete=False
        ) as temp:
            temp_path = Path(temp.name)
            temp.write(data)
        if not overwrite and path.exists():
            raise FileExistsError(f"file already exists: {path}")
        os.replace(temp_path, path)
    finally:
        if temp_path is not None:
            temp_path.unlink(missing_ok=True)
    return path


class CaptureArchive:
    """Keep dated JPEGs and a JSON Lines index of captured frames."""

    def __init__(self, root: Path):
        self.root = root.expanduser().resolve()

    def add(
        self, data: bytes, tool: str, device_id: str | None, meta: dict, suffix: str = ".jpg",
    ) -> Path | None:
        """Archive a frame (or clip); log and return None if storage fails."""
        try:
            now = datetime.now().astimezone()
            day = self.root / now.date().isoformat()
            safe_tool = re.sub(r"[^A-Za-z0-9_-]", "_", tool) or "capture"
            stem = f"{now:%H%M%S}_{now.microsecond // 1000:03d}_{safe_tool}"
            ext = suffix
            number = 1
            while True:
                suffix = "" if number == 1 else f"_{number}"
                path = day / f"{stem}{suffix}{ext}"
                try:
                    save_jpeg(data, path)
                    break
                except FileExistsError:
                    number += 1

            entry = {
                "ts": now.isoformat(timespec="milliseconds"),
                "tool": tool,
                "device_id": device_id,
                "file": path.name,
                "width": meta.get("width"),
                "height": meta.get("height"),
                "bytes": len(data),
                "request_id": meta.get("request_id"),
                "params": {k: v for k, v in (meta.get("params") or {}).items() if v is not None},
            }
            with (day / "index.jsonl").open("a", encoding="utf-8") as index:
                index.write(json.dumps(entry, ensure_ascii=False, default=str) + "\n")
            return path
        except Exception as exc:
            logger.warning("Could not archive %s image: %s", tool, exc)
            return None


def archive_from_env_or_arg(arg: str | None) -> CaptureArchive | None:
    """Configure an archive from the CLI argument or environment."""
    if arg is not None:
        return CaptureArchive(Path(arg)) if arg else None
    value = os.environ.get("ANDROID_CAMERA_MCP_ARCHIVE", "")
    if not value:
        return None
    root = DEFAULT_ARCHIVE_DIR if value.lower() in ("1", "true") else Path(value)
    return CaptureArchive(root)
