"""In-memory capture cache limits without sockets or real time delays."""

import pytest

from android_camera_mcp.gateway.capture_cache import CaptureCache


def test_ttl_is_measured_from_capture_and_unknown_id_is_empty():
    now = [10.0]
    cache = CaptureCache(ttl_s=5, clock=lambda: now[0])
    capture_id = cache.put("phone", b"jpeg", {"width": 4000})
    assert cache.get("missing") is None
    now[0] = 14.0
    assert cache.get(capture_id) == (b"jpeg", {"width": 4000})
    now[0] = 15.0
    assert cache.get(capture_id) is None
    assert cache.info() == {"total_bytes": 0, "captures": []}


def test_lru_limit_is_per_device():
    cache = CaptureCache(max_per_device=2, max_total_bytes=100)
    a = cache.put("one", b"a", {})
    b = cache.put("one", b"b", {})
    other = cache.put("two", b"other", {})
    assert cache.get(a) is not None
    c = cache.put("one", b"c", {})
    assert cache.get(b) is None
    assert cache.get(a) is not None
    assert cache.get(c) is not None
    assert cache.get(other) is not None


def test_total_byte_limit_evicts_global_lru():
    cache = CaptureCache(max_per_device=3, max_total_bytes=6)
    a = cache.put("one", b"aaa", {})
    b = cache.put("two", b"bbb", {})
    assert cache.get(a) is not None
    c = cache.put("three", b"ccc", {})
    assert cache.get(b) is None
    assert cache.get(a) is not None
    assert cache.get(c) is not None
    assert cache.info()["total_bytes"] == 6
    with pytest.raises(ValueError, match="byte limit"):
        cache.put("one", b"1234567", {})
