"""Labelled-grid geometry and JPEG overlay tests."""

import io

import pytest
from PIL import Image, ImageFont

from android_camera_mcp.imaging import cell_to_crop, grid_caption, overlay_grid, parse_grid


@pytest.mark.parametrize(
    ("spec", "aspect", "expected"),
    [
        (True, None, (8, 6)),
        ("auto", None, (8, 6)),
        ("AUTO", 2.0, (8, 4)),
        ("auto", 4 / 3, (8, 6)),
        ("auto", 16.0, (8, 1)),
        ("8x6", None, (8, 6)),
        ("12X9", None, (12, 9)),
        ("26x40", None, (26, 40)),
    ],
)
def test_parse_grid(spec, aspect, expected):
    assert parse_grid(spec, aspect) == expected


@pytest.mark.parametrize(
    ("spec", "aspect"),
    [
        (False, None),
        (None, None),
        ("true", None),
        ("8*6", None),
        ("1x6", None),
        ("27x6", None),
        ("8x1", None),
        ("8x41", None),
        ("auto", 0),
        ("auto", -1),
        ("auto", float("inf")),
        ("auto", float("nan")),
    ],
)
def test_parse_grid_rejects_bad_input(spec, aspect):
    with pytest.raises(ValueError):
        parse_grid(spec, aspect)


def test_cell_to_crop_single_range_and_reversed_case():
    assert cell_to_crop("C4", 8, 6) == pytest.approx((0.25, 0.5, 0.125, 1 / 6))
    expected = (0.25, 0.5, 0.375, 0.5)
    assert cell_to_crop("C4:E6", 8, 6) == pytest.approx(expected)
    assert cell_to_crop(" e6 : c4 ", 8, 6) == pytest.approx(expected)


def test_cell_to_crop_maps_inside_base_crop():
    assert cell_to_crop("B2", 4, 4, (0.1, 0.2, 0.4, 0.6)) == pytest.approx(
        (0.2, 0.35, 0.1, 0.15)
    )


@pytest.mark.parametrize("cell", ["A0", "I1", "A7", "C4:I6", "Z1:A1", "A", "A1:"])
def test_cell_to_crop_rejects_outside_or_malformed_cells(cell):
    with pytest.raises(ValueError):
        cell_to_crop(cell, 8, 6)


def test_grid_caption():
    assert grid_caption(8, 6) == "grid=8x6 (columns A-H, rows 1-6)"


def test_overlay_grid_is_valid_same_size_jpeg_with_changed_grid_pixels():
    original = io.BytesIO()
    Image.new("RGB", (400, 300), (110, 110, 110)).save(original, format="JPEG")
    overlaid = overlay_grid(original.getvalue(), 8, 6)

    with Image.open(io.BytesIO(original.getvalue())) as source, Image.open(io.BytesIO(overlaid)) as result:
        assert result.format == "JPEG"
        assert result.size == source.size == (400, 300)
        assert result.getpixel((50, 25)) != source.getpixel((50, 25))
        assert result.getpixel((75, 50)) != source.getpixel((75, 50))


def test_overlay_grid_falls_back_when_pillow_cannot_size_default_font(monkeypatch):
    original = io.BytesIO()
    Image.new("RGB", (400, 300), (110, 110, 110)).save(original, format="JPEG")
    default_font = ImageFont.load_default

    def old_pillow_font(size=None):
        if size is not None:
            raise TypeError("size not supported")
        return default_font()

    monkeypatch.setattr(ImageFont, "load_default", old_pillow_font)
    with Image.open(io.BytesIO(overlay_grid(original.getvalue(), 8, 6))) as result:
        assert result.size == (400, 300)
