"""Android Camera MCP CLI entry point.

Two processes:

  android-camera-mcp gateway [--host 0.0.0.0] [--port 8765] [--api-port 8766]
      Long-running daemon. Accepts the phone's TCP connection and serves a
      local control API on 127.0.0.1:8766.

  android-camera-mcp tools [--list | --set SPEC]   # choose the tools agents load
  android-camera-mcp mcp [--api-host 127.0.0.1] [--api-port 8766] [--archive [DIR]] [--toolsets core,bench,camera_cutout,-camera_set_flash,...]
      MCP server over stdio, started by the MCP client (Claude Desktop,
      Cursor, Kiro, Antigravity...). Forwards tool calls to the gateway daemon.
      "mcp" is the default when no subcommand is given.

Keeping them separate means restarting or opening several MCP clients never
drops the phone connection or fights over the device port.
"""

from __future__ import annotations

import argparse
import asyncio
import logging
import os
import sys
from pathlib import Path

from . import __version__
from .mcp_server.saving import DEFAULT_ARCHIVE_DIR, archive_from_env_or_arg


def setup_logging(verbose: bool = False, log_file: str | None = None) -> None:
    # stderr only: stdout carries the MCP stdio protocol.
    fmt = logging.Formatter(
        "%(asctime)s.%(msecs)03d [%(levelname)s] %(name)s: %(message)s", datefmt="%H:%M:%S"
    )
    handlers: list[logging.Handler] = [logging.StreamHandler(sys.stderr)]
    if log_file:
        # MCP clients often hide the server's stderr; a file keeps the trace.
        from logging.handlers import RotatingFileHandler

        Path(log_file).expanduser().resolve().parent.mkdir(parents=True, exist_ok=True)
        handlers.append(
            RotatingFileHandler(
                Path(log_file).expanduser(), maxBytes=2 * 1024 * 1024, backupCount=3, encoding="utf-8"
            )
        )
    for h in handlers:
        h.setFormatter(fmt)
    logging.basicConfig(level=logging.DEBUG if verbose else logging.INFO, handlers=handlers)
    # The MCP SDK and asyncio are noisy at DEBUG.
    for noisy in ("mcp", "asyncio"):
        logging.getLogger(noisy).setLevel(logging.INFO if verbose else logging.WARNING)


async def run_gateway(
    host: str,
    port: int,
    api_host: str,
    api_port: int,
    min_capture_interval: float = 1.5,
    max_queue: int = 4,
    mdns: bool = True,
) -> None:
    from .gateway.api import ApiServer
    from .gateway.mdns import MdnsAdvertiser
    from .gateway.server import GatewayServer

    gateway = GatewayServer(
        host=host,
        port=port,
        min_capture_interval_s=min_capture_interval,
        max_queue_per_device=max_queue,
    )
    api = ApiServer(gateway, host=api_host, port=api_port)
    advertiser = MdnsAdvertiser(port=port) if mdns else None
    await gateway.start()
    try:
        await api.start()
        if advertiser:
            advertiser.start()
        logging.getLogger("main").info("Gateway running - press Ctrl+C to stop")
        await asyncio.Event().wait()
    finally:
        if advertiser:
            advertiser.stop()
        await api.stop()
        await gateway.stop()


def run_mcp(api_host: str, api_port: int, archive: str | None = None, toolsets: str | None = None) -> None:
    from .mcp_server.gateway_client import GatewayClient
    from .mcp_server.tools import DEFAULT_TOOLS_CONF, create_mcp_server, resolve_tool_selection

    conf = os.environ.get("ANDROID_CAMERA_MCP_TOOLS_CONF") or DEFAULT_TOOLS_CONF
    try:
        tools, source = resolve_tool_selection(toolsets, os.environ.get("ANDROID_CAMERA_MCP_TOOLSETS"), conf)
    except ValueError as exc:
        raise SystemExit(f"tool selection: {exc}") from None
    logging.getLogger("mcp_server").info("Tools (%d) from %s", len(tools), source)
    mcp = create_mcp_server(
        GatewayClient(host=api_host, port=api_port),
        archive=archive_from_env_or_arg(archive),
        toolsets=tools,
    )
    asyncio.run(mcp.run_stdio_async())


def build_parser() -> argparse.ArgumentParser:
    default_api_host = os.environ.get("ANDROID_CAMERA_API_HOST", "127.0.0.1")
    default_api_port = int(os.environ.get("ANDROID_CAMERA_API_PORT", "8766"))

    parser = argparse.ArgumentParser(prog="android-camera-mcp", description="Android Camera MCP")
    parser.add_argument("-V", "--version", action="version", version=f"%(prog)s {__version__}")
    sub = parser.add_subparsers(dest="command")

    gw = sub.add_parser("gateway", help="Run the phone gateway daemon")
    gw.add_argument("--host", default="0.0.0.0", help="Device listener bind host")
    gw.add_argument("--port", type=int, default=8765, help="Device listener TCP port")
    gw.add_argument("--api-host", default=default_api_host, help="Local API bind host")
    gw.add_argument("--api-port", type=int, default=default_api_port, help="Local API TCP port")
    gw.add_argument(
        "--min-capture-interval",
        type=float,
        default=1.5,
        help="Seconds between captures per device; early captures wait (default 1.5)",
    )
    gw.add_argument(
        "--max-queue",
        type=int,
        default=4,
        help="Commands allowed to wait per device before RATE_LIMITED (default 4)",
    )
    gw.add_argument("--log-file", default=None, help="Also write logs to this file (rotated)")
    gw.add_argument(
        "--no-mdns",
        action="store_true",
        help="Disable mDNS / DNS-SD advertisement (_android-camera-mcp._tcp)",
    )
    gw.add_argument("-v", "--verbose", action="store_true", help="Debug logging")

    sub.add_parser(
        "tools", add_help=False,
        help="Choose which tools agents load: checklist saved to ~/.android-camera-mcp/tools.conf "
             "(also --list, --set SPEC)",
    )
    mc = sub.add_parser("mcp", help="Run the MCP stdio server (default)")
    mc.add_argument("--api-host", default=default_api_host, help="Gateway API host")
    mc.add_argument("--api-port", type=int, default=default_api_port, help="Gateway API port")
    mc.add_argument(
        "--archive", nargs="?", const=str(DEFAULT_ARCHIVE_DIR), default=None,
        metavar="DIR", help="Archive returned JPEGs (default: ~/.android-camera-mcp/captures)",
    )
    mc.add_argument(
        "--toolsets", default=None,
        help="Comma-separated toolsets (core,bench,views,ai,target,clips,all), presets (base) "
             "and/or tool names (camera_probe); a leading '-' drops one (-camera_stream_start). "
             "Starts from core (the original 15 tools) or the preset named first. Without this "
             "option: ANDROID_CAMERA_MCP_TOOLSETS, else ~/.android-camera-mcp/tools.conf "
             "(edit it with 'android-camera-mcp tools'), else all tools. Fewer tools = less agent context.",
    )
    mc.add_argument("--log-file", default=None, help="Also write logs to this file (rotated)")
    mc.add_argument("-v", "--verbose", action="store_true", help="Debug logging")
    return parser


def main(argv: list[str] | None = None) -> None:
    if argv is None:
        argv = sys.argv[1:]
    if argv and argv[0] == "tools":
        from .tools_picker import main as tools_main

        raise SystemExit(tools_main(argv[1:]))
    if not argv or argv[0] not in ("gateway", "mcp", "-h", "--help", "-V", "--version"):
        argv = ["mcp", *argv]
    args = build_parser().parse_args(argv)
    setup_logging(args.verbose, args.log_file)

    try:
        if args.command == "gateway":
            asyncio.run(
                run_gateway(
                    args.host,
                    args.port,
                    args.api_host,
                    args.api_port,
                    args.min_capture_interval,
                    args.max_queue,
                    mdns=not args.no_mdns,
                )
            )
        else:
            run_mcp(args.api_host, args.api_port, args.archive, args.toolsets)
    except KeyboardInterrupt:
        pass
