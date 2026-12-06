"""--toolsets: every tool belongs to exactly one toolset; core keeps the original 15."""

import asyncio

import pytest

from android_camera_mcp.mcp_server.tools import TOOLSETS, build_instructions, create_mcp_server, parse_toolsets


def _names(toolsets=None):
    m = create_mcp_server(object(), toolsets=toolsets)
    return {t.name for t in asyncio.run(m.list_tools())}


def test_every_tool_is_in_exactly_one_toolset():
    all_tools = _names()
    grouped = [t for tools in TOOLSETS.values() for t in tools]
    assert len(grouped) == len(set(grouped)), "a tool is listed in two toolsets"
    assert set(grouped) == all_tools, f"unclassified: {all_tools - set(grouped)}; stale: {set(grouped) - all_tools}"


def test_core_is_the_original_fifteen():
    core = _names({"core"})
    assert len(core) == 15
    assert core == set(TOOLSETS["core"])


def test_subsets_and_instructions():
    names = _names(parse_toolsets("bench,target"))
    assert "camera_probe" in names and "camera_target_set" in names
    assert "camera_clip" not in names and "camera_view_save" not in names
    text = build_instructions({"core"})
    assert "camera_probe" not in text and "camera_target_set" not in text
    full = build_instructions()
    assert "camera_clip" in full and "camera_view_save" in full
    # Steps are numbered 1..N without gaps.
    nums = [int(line.split(".")[0]) for line in full.splitlines() if line[:1].isdigit()]
    assert nums == list(range(1, len(nums) + 1))


def test_parse_toolsets():
    assert parse_toolsets(None) == set(TOOLSETS)
    assert parse_toolsets("all") == set(TOOLSETS)
    assert parse_toolsets("bench") == {"core", "bench"}
    with pytest.raises(ValueError):
        parse_toolsets("bench,teleport")


DAILY = (
    "core,camera_cutout,camera_probe,-camera_stream_start,-camera_stream_frame,-camera_stream_stop,"
    "-camera_status,-camera_set_zoom,-camera_set_torch,-camera_set_flash,-camera_select_lens"
)


def test_select_tools_adds_and_drops_single_tools():
    from android_camera_mcp.mcp_server.tools import ALL_TOOLS, select_tools

    assert select_tools(None) == set(ALL_TOOLS)
    assert select_tools("") == set(ALL_TOOLS)
    assert select_tools("all") == set(ALL_TOOLS)
    assert select_tools("core") == set(TOOLSETS["core"])
    assert select_tools("camera_probe") == set(TOOLSETS["core"]) | {"camera_probe"}
    # Drops apply after all additions, whatever the order.
    assert "camera_burst" not in select_tools("-camera_burst,bench")
    assert select_tools("all,-clips,-target") == set(ALL_TOOLS) - set(TOOLSETS["clips"]) - set(TOOLSETS["target"])
    daily = select_tools(DAILY)
    assert daily == {
        "camera_list", "camera_info", "camera_capture", "camera_preview", "camera_analyze",
        "camera_set_focus", "camera_set_exposure", "camera_cutout", "camera_probe",
    }
    for bad in ("teleport", "-camera_list", "core,-core"):
        with pytest.raises(ValueError):
            select_tools(bad)


def test_single_tool_selection_shapes_tools_instructions_and_prompts():
    from android_camera_mcp.mcp_server.tools import select_tools

    tools = select_tools(DAILY)
    m = create_mcp_server(object(), toolsets=tools)
    assert {t.name for t in asyncio.run(m.list_tools())} == tools
    prompts = {p.name for p in asyncio.run(m.list_prompts())}
    assert prompts == {"bench_verify_led"}
    text = build_instructions(tools)
    assert "camera_probe" in text and "camera_cutout" in text and "auto exposure blows out" in text
    for absent in ("camera_stream_start", "camera_status", "camera_burst", "camera_wait", "camera_ml",
                   "camera_target_set", "camera_view_save", "camera_clip"):
        assert absent not in text, absent
    nums = [int(line.split(".")[0]) for line in text.splitlines() if line[:1].isdigit()]
    assert nums == list(range(1, len(nums) + 1))
    # All tools: all five workflows.
    every = {p.name for p in asyncio.run(create_mcp_server(object()).list_prompts())}
    assert len(every) == 5


def test_compact_schema_keeps_meaning():
    from android_camera_mcp.mcp_server.tools import compact_schema

    schema = {
        "title": "fArguments", "type": "object", "required": ["device_id"],
        "properties": {
            "device_id": {"title": "Device Id", "type": "string"},
            "title": {"anyOf": [{"type": "string"}, {"type": "null"}], "default": None, "title": "Title"},
            "max_dimension": {"default": 1600, "title": "Max Dimension", "type": "integer"},
            "box": {"anyOf": [{"items": {"type": "number"}, "type": "array"}, {"type": "null"}], "default": None},
            "either": {"anyOf": [{"type": "string"}, {"type": "integer"}]},
        },
    }
    assert compact_schema(schema) == {
        "type": "object", "required": ["device_id"],
        "properties": {
            "device_id": {"type": "string"},
            "title": {"type": "string"},
            "max_dimension": {"default": 1600, "type": "integer"},
            "box": {"items": {"type": "number"}, "type": "array"},
            "either": {"anyOf": [{"type": "string"}, {"type": "integer"}]},
        },
    }


def test_published_schemas_are_compact_and_null_still_accepted():
    m = create_mcp_server(object())
    for t in asyncio.run(m.list_tools()):
        text = str(t.inputSchema)
        assert "'title'" not in text and "'null'" not in text, t.name
    cap = m._tool_manager.get_tool("camera_capture")
    args = cap.fn_metadata.arg_model.model_validate({"device_id": "x", "camera_id": None, "crop_x": None})
    assert args.camera_id is None


@pytest.mark.parametrize("spec", [None, "core", DAILY, "bench", "core,camera_cutout", "all,-clips", "views"])
def test_instructions_only_name_loaded_tools(spec):
    import re

    from android_camera_mcp.mcp_server.tools import ALL_TOOLS, select_tools

    tools = select_tools(spec)
    named = set(re.findall(r"camera_[a-z_]+", build_instructions(tools))) & set(ALL_TOOLS)
    assert named <= tools, sorted(named - tools)


def test_published_descriptions_have_no_docstring_indentation():
    m = create_mcp_server(object())
    for t in asyncio.run(m.list_tools()):
        assert "\n        " not in (t.description or ""), t.name
