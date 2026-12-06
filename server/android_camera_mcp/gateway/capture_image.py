"""JPEG resizing and native-pixel crops for kept captures."""

from __future__ import annotations

import io
import math
from typing import Optional

from PIL import Image


def _encode(image: Image.Image, max_dimension: int, quality: int) -> tuple[bytes, int, int]:
    if max_dimension < 1:
        raise ValueError("max_dimension must be positive")
    if not 1 <= quality <= 100:
        raise ValueError("jpeg_quality must be in 1..100")
    image.thumbnail((max_dimension, max_dimension), Image.Resampling.LANCZOS)
    output = io.BytesIO()
    image.convert("RGB").save(output, format="JPEG", quality=quality)
    return output.getvalue(), image.width, image.height


def preview_jpeg(jpeg: bytes, max_dimension: int = 1600) -> tuple[bytes, int, int, int, int]:
    """Return a display JPEG and its dimensions alongside source dimensions."""
    with Image.open(io.BytesIO(jpeg)) as source:
        full_width, full_height = source.size
        image, width, height = _encode(source.copy(), max_dimension, 90)
    return image, width, height, full_width, full_height


def normalized_crop(
    crop_x: Optional[float], crop_y: Optional[float],
    crop_w: Optional[float], crop_h: Optional[float],
) -> tuple[float, float, float, float]:
    """Validate a normalized rectangle, defaulting to the full frame."""
    values = (crop_x, crop_y, crop_w, crop_h)
    if all(value is None for value in values):
        return 0.0, 0.0, 1.0, 1.0
    if any(value is None for value in values):
        raise ValueError("crop_x, crop_y, crop_w, crop_h must all be set together")
    try:
        x, y, w, h = (float(value) for value in values)
    except (TypeError, ValueError) as exc:
        raise ValueError("crop coordinates must be finite numbers") from exc
    if not all(math.isfinite(value) for value in (x, y, w, h)):
        raise ValueError("crop coordinates must be finite numbers")
    if not (0 <= x < 1 and 0 <= y < 1 and 0 < w <= 1 and 0 < h <= 1 and x + w <= 1 and y + h <= 1):
        raise ValueError("crop must be a positive rectangle inside normalized coordinates (0..1)")
    return x, y, w, h


def zoom_jpeg(
    jpeg: bytes,
    crop: tuple[float, float, float, float],
    max_dimension: int = 1600,
    jpeg_quality: int = 90,
    original: bool = False,
) -> tuple[bytes, int, int, int, int]:
    """Crop before resizing; original returns the input JPEG bytes unchanged."""
    with Image.open(io.BytesIO(jpeg)) as source:
        source_width, source_height = source.size
        if original:
            return jpeg, source_width, source_height, source_width, source_height
        x, y, w, h = crop
        left, top = round(x * source_width), round(y * source_height)
        right, bottom = round((x + w) * source_width), round((y + h) * source_height)
        if right <= left or bottom <= top:
            raise ValueError("crop is smaller than one source pixel")
        image = source.crop((left, top, right, bottom))
        output, width, height = _encode(image, max_dimension, jpeg_quality)
    return output, width, height, source_width, source_height
