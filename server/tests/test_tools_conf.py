"""tools.conf: the shared tool selection read by `android-camera-mcp mcp`."""

import pytest

from android_camera_mcp.mcp_server.tools import (
    ALL_TOOLS, PRESETS, read_tools_conf, resolve_tool_selection, select_tools,
)


def test_base_preset_and_additions():
    assert select_tools("base") == set(PRESETS["base"])
    assert len(PRESETS["base"]) == 9
    assert select_tools("base,camera_wait") == set(PRESETS["base"]) | {"camera_wait"}
    assert select_tools("base,-camera_probe") == set(PRESETS["base"]) - {"camera_probe"}
    # Only a preset named first replaces the start; later it just adds.
    assert select_tools("core,base") == select_tools("core") | set(PRESETS["base"])
    with pytest.raises(ValueError):
        select_tools("base,-base")


def test_read_tools_conf(tmp_path):
    p = tmp_path / "tools.conf"
    assert read_tools_conf(p) is None
    p.write_text("# only comments\n\n")
    assert read_tools_conf(p) is None
    p.write_text("# choice\nbase   # everyday\ncamera_wait,\n-camera_probe\n")
    assert read_tools_conf(p) == "base,camera_wait,-camera_probe"


def test_lookup_order(tmp_path):
    p = tmp_path / "tools.conf"
    p.write_text("base\n")
    tools, src = resolve_tool_selection("core", "all", p)
    assert tools == select_tools("core") and src == "--toolsets"
    tools, src = resolve_tool_selection(None, "bench", p)
    assert tools == select_tools("bench") and src == "ANDROID_CAMERA_MCP_TOOLSETS"
    tools, src = resolve_tool_selection(None, None, p)
    assert tools == set(PRESETS["base"]) and src == str(p)
    tools, src = resolve_tool_selection(None, "", tmp_path / "missing.conf")
    assert tools == set(ALL_TOOLS) and "default" in src


def test_bad_conf_names_the_file(tmp_path):
    p = tmp_path / "tools.conf"
    p.write_text("base,camera_teleport\n")
    with pytest.raises(ValueError) as exc:
        resolve_tool_selection(None, None, p)
    assert str(p) in str(exc.value) and "camera_teleport" in str(exc.value)
