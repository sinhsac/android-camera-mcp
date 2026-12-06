"""Pure JPEG grid and labelled-cell coordinate helpers."""

from __future__ import annotations

import base64
import io
import math
import re

from PIL import Image, ImageDraw, ImageFont


def reference_thumb(jpeg: bytes, max_side: int = 64) -> dict:
    """Make a small grayscale reference from an upright JPEG."""
    if max_side < 1:
        raise ValueError("max_side must be positive")
    with Image.open(io.BytesIO(jpeg)) as source:
        image = source.convert("L")
    image.thumbnail((max_side, max_side), Image.Resampling.LANCZOS)
    return {
        "w": image.width,
        "h": image.height,
        "data": base64.b64encode(image.tobytes()).decode("ascii"),
    }


def match_score(reference: dict, jpeg: bytes) -> float:
    """Return the best grayscale correlation with up to a two-pixel shift."""
    width, height = reference["w"], reference["h"]
    if not isinstance(width, int) or not isinstance(height, int) or width < 1 or height < 1:
        raise ValueError("reference dimensions must be positive integers")
    original = base64.b64decode(reference["data"], validate=True)
    if len(original) != width * height:
        raise ValueError("reference pixel count does not match its dimensions")
    with Image.open(io.BytesIO(jpeg)) as source:
        current = source.convert("L").resize((width, height), Image.Resampling.LANCZOS).tobytes()

    def _flat_stats(pixels: bytes) -> tuple[float, bool]:
        mean = sum(pixels) / len(pixels)
        variance = sum((value - mean) ** 2 for value in pixels) / len(pixels)
        return mean, variance < 1.0

    reference_mean, reference_flat = _flat_stats(original)
    current_mean, current_flat = _flat_stats(current)
    if reference_flat or current_flat:
        return 1.0 if reference_flat and current_flat and abs(reference_mean - current_mean) <= 5 else 0.0

    best = -1.0
    for dy in range(-2, 3):
        for dx in range(-2, 3):
            left, top = max(0, dx), max(0, dy)
            right, bottom = min(width, width + dx), min(height, height + dy)
            count = (right - left) * (bottom - top)
            if count <= 0:
                continue
            sum_a = sum_b = sum_aa = sum_bb = sum_ab = 0.0
            for y in range(top, bottom):
                for x in range(left, right):
                    a = original[y * width + x]
                    b = current[(y - dy) * width + x - dx]
                    sum_a += a
                    sum_b += b
                    sum_aa += a * a
                    sum_bb += b * b
                    sum_ab += a * b
            var_a = max(0.0, sum_aa - sum_a * sum_a / count)
            var_b = max(0.0, sum_bb - sum_b * sum_b / count)
            if var_a < 1e-6 or var_b < 1e-6:
                score = 0.0
            else:
                score = (sum_ab - sum_a * sum_b / count) / math.sqrt(var_a * var_b)
            best = max(best, score)
    return max(-1.0, min(1.0, best))


def parse_grid(spec: str | bool, aspect: float | None = None) -> tuple[int, int]:
    """Return grid columns and rows, using image aspect for an automatic grid."""
    if spec is True or (isinstance(spec, str) and spec.strip().lower() == "auto"):
        if aspect is None:
            return 8, 6
        if not math.isfinite(aspect) or aspect <= 0:
            raise ValueError("grid aspect must be a positive finite number")
        return 8, max(1, round(8 / aspect))
    if not isinstance(spec, str):
        raise ValueError("grid must be 'auto' or COLSxROWS")
    match = re.fullmatch(r"([0-9]+)[xX]([0-9]+)", spec.strip())
    if not match:
        raise ValueError("grid must be 'auto' or COLSxROWS")
    cols, rows = map(int, match.groups())
    if not (2 <= cols <= 26 and 2 <= rows <= 40):
        raise ValueError("grid columns must be 2..26 and rows must be 2..40")
    return cols, rows


def cell_to_crop(
    cell: str, cols: int, rows: int,
    base: tuple[float, float, float, float] | None = None,
) -> tuple[float, float, float, float]:
    """Map a labelled cell or inclusive cell range into normalized crop bounds."""
    if not isinstance(cell, str) or cols <= 0 or rows <= 0:
        raise ValueError("crop_cell must be a cell such as C4 or C4:E6")
    match = re.fullmatch(r"([A-Za-z])([0-9]+)(?::([A-Za-z])([0-9]+))?", "".join(cell.split()))
    if not match:
        raise ValueError("crop_cell must be a cell such as C4 or C4:E6")
    c1, r1, c2, r2 = match.groups()
    first_col, first_row = ord(c1.upper()) - ord("A") + 1, int(r1)
    last_col = ord(c2.upper()) - ord("A") + 1 if c2 else first_col
    last_row = int(r2) if r2 else first_row
    if not all(1 <= col <= cols for col in (first_col, last_col)) or not all(
        1 <= row <= rows for row in (first_row, last_row)
    ):
        raise ValueError(f"crop_cell {cell!r} is outside the {cols}x{rows} grid")
    left, right = sorted((first_col, last_col))
    top, bottom = sorted((first_row, last_row))
    x, y = (left - 1) / cols, (top - 1) / rows
    w, h = (right - left + 1) / cols, (bottom - top + 1) / rows
    if base is not None:
        bx, by, bw, bh = base
        x, y, w, h = bx + x * bw, by + y * bh, w * bw, h * bh
    return x, y, w, h


def grid_caption(cols: int, rows: int) -> str:
    """Describe a grid using its exact dimensions and label extents."""
    return f"grid={cols}x{rows} (columns A-{chr(ord('A') + cols - 1)}, rows 1-{rows})"


def overlay_grid(jpeg: bytes, cols: int, rows: int, quality: int = 85) -> bytes:
    """Draw a visible labelled grid over a JPEG without changing its size."""
    if not (1 <= cols <= 26 and rows >= 1):
        raise ValueError("grid columns must be 1..26 and rows must be positive")
    with Image.open(io.BytesIO(jpeg)) as source:
        image = source.convert("RGBA")
    width, height = image.size
    layer = Image.new("RGBA", image.size, (0, 0, 0, 0))
    draw = ImageDraw.Draw(layer)
    cell_size = min(width / cols, height / rows)
    line_width = max(1, round(cell_size / 80))
    font_size = max(8, round(cell_size * 0.22))
    try:
        font = ImageFont.load_default(size=font_size)
    except (TypeError, ValueError, OSError):
        font = ImageFont.load_default()
    for col in range(cols + 1):
        x = min(width - 1, round(col * width / cols))
        draw.line((x, 0, x, height - 1), fill=(0, 0, 0, 190), width=line_width + 2)
        draw.line((x, 0, x, height - 1), fill=(255, 255, 255, 190), width=line_width)
    for row in range(rows + 1):
        y = min(height - 1, round(row * height / rows))
        draw.line((0, y, width - 1, y), fill=(0, 0, 0, 190), width=line_width + 2)
        draw.line((0, y, width - 1, y), fill=(255, 255, 255, 190), width=line_width)
    padding = max(2, round(font_size * 0.2))
    for row in range(rows):
        for col in range(cols):
            label = f"{chr(ord('A') + col)}{row + 1}"
            x = round(col * width / cols) + padding
            y = round(row * height / rows) + padding
            box = draw.textbbox((x, y), label, font=font)
            draw.rectangle(
                (x - padding, y - padding, box[2] + padding, box[3] + padding),
                fill=(0, 0, 0, 175),
            )
            draw.text((x, y), label, font=font, fill=(255, 255, 255, 255))
    output = io.BytesIO()
    Image.alpha_composite(image, layer).convert("RGB").save(output, format="JPEG", quality=quality)
    return output.getvalue()
