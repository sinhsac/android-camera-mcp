"""The tool picker's logic (no curses)."""

import itertools

import pytest

from android_camera_mcp import tools_picker as tp
from android_camera_mcp.mcp_server.tools import ALL_TOOLS, PRESETS, TOOLSETS, read_tools_conf, select_tools


def test_every_tool_has_a_two_line_description():
    assert set(tp.DESCRIPTIONS) == set(ALL_TOOLS)
    for tool, (l1, l2) in tp.DESCRIPTIONS.items():
        assert l1 and l2, tool
        assert len(l1) <= 66 and len(l2) <= 66, tool  # fits an 80-column terminal after the indent


@pytest.mark.parametrize("sel", [
    set(PRESETS["base"]),
    set(TOOLSETS["core"]),
    set(ALL_TOOLS),
    {"camera_list"},
    set(PRESETS["base"]) | set(TOOLSETS["bench"]),
    set(ALL_TOOLS) - set(TOOLSETS["clips"]) - {"camera_status"},
    set(TOOLSETS["core"]) - {"camera_stream_start", "camera_stream_frame", "camera_stream_stop"} | {"camera_cutout"},
])
def test_shortest_spec_round_trips(sel):
    spec = tp.shortest_spec(sel)
    assert select_tools(spec) == sel | {"camera_list"}


def test_shortest_spec_is_short_for_presets():
    assert tp.shortest_spec(PRESETS["base"]) == "base"
    assert tp.shortest_spec(TOOLSETS["core"]) == "core"
    assert tp.shortest_spec(ALL_TOOLS) == "all"
    assert tp.shortest_spec(set(PRESETS["base"]) | {"camera_wait"}) == "base,camera_wait"


def test_many_random_selections_round_trip():
    tools = list(ALL_TOOLS)
    for i, combo in enumerate(itertools.combinations(tools[:8], 3)):
        sel = set(combo) | set(tools[10 + i % 15: 12 + i % 15])
        assert select_tools(tp.shortest_spec(sel)) == sel | {"camera_list"}


def test_estimates_and_summary():
    tokens, firsts = tp.tool_estimates()
    assert set(tokens) == set(ALL_TOOLS) and all(v > 0 for v in tokens.values())
    base_total = sum(tokens[t] for t in PRESETS["base"])
    assert 4500 < base_total < 6500  # ~5.4k measured in Claude Code
    assert "9 tools" in tp.summary(set(PRESETS["base"]), tokens)
    assert tp.fmt_tokens(950) == "≈950" and tp.fmt_tokens(5400) == "≈5.4k"


def test_checklist_keeps_camera_list():
    state = tp.Checklist(set(PRESETS["base"]))
    state.cursor = state.tools.index("camera_list")
    state.toggle()
    assert "camera_list" in state.selected and "required" in state.message
    state.preset("none")
    assert state.selected == {"camera_list"}
    state.cursor = state.tools.index("camera_wait")
    state.toggle()
    assert state.selected == {"camera_list", "camera_wait"}
    state.move(-100)
    assert state.cursor == 0
    state.move(1000)
    assert state.cursor == len(state.tools) - 1


def test_save_and_load(tmp_path):
    tokens, _ = tp.tool_estimates()
    p = tmp_path / "sub" / "tools.conf"
    sel, note = tp.load_selection(p)
    assert sel == set(PRESETS["base"]) and "base" in note
    spec = tp.save_selection(p, set(PRESETS["base"]) | {"camera_wait"}, tokens)
    assert spec == "base,camera_wait" and read_tools_conf(p) == spec
    assert tp.load_selection(p)[0] == set(PRESETS["base"]) | {"camera_wait"}
    p.write_text("nonsense_tool\n")
    sel, note = tp.load_selection(p)
    assert sel == set(PRESETS["base"]) and "not valid" in note


def test_cli_set_and_list(tmp_path, capsys):
    p = tmp_path / "tools.conf"
    assert tp.main(["--conf", str(p), "--set", "base,-camera_probe"]) == 0
    assert read_tools_conf(p) == "base,-camera_probe"
    assert tp.main(["--conf", str(p), "--list"]) == 0
    out = capsys.readouterr().out
    assert "[ ] camera_probe" in out and "[x] camera_cutout" in out
    assert tp.main(["--conf", str(p), "--set", "base,camera_teleport"]) == 2
