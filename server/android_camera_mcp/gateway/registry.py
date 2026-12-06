"""In-memory device registry for connected Android camera agents.

A device_id maps to exactly one live connection. When a phone reconnects
while the server still holds its old socket, the new connection replaces the
old one, and cleanup of the old socket must not remove the new entry.
"""

from __future__ import annotations

import asyncio
import statistics
import time
from collections import deque
from dataclasses import dataclass, field
from typing import Any, Dict, List, Optional

from .connection import DeviceConnection


@dataclass
class DeviceInfo:
    device_id: str
    device_name: str
    app_version: str
    platform: str
    capabilities: Dict[str, Any]
    protocol_version: int
    connected_at: float
    last_seen: float
    state: str = "idle"
    camera_id: Optional[str] = None
    stream_id: Optional[str] = None
    # Battery / thermal snapshot from the latest heartbeat.
    health: Dict[str, Any] = field(default_factory=dict)
    connection: Optional[DeviceConnection] = field(default=None, repr=False)
    # host_ms - phone_ms for recent heartbeats (includes one-way network latency).
    clock_samples: deque = field(default_factory=lambda: deque(maxlen=12), repr=False)

    def touch(self) -> None:
        self.last_seen = time.time()

    @property
    def clock_offset_ms(self) -> Optional[int]:
        """Median of host minus phone wall clock, or None before the first heartbeat."""
        if not self.clock_samples:
            return None
        return int(round(statistics.median(self.clock_samples)))

    def to_public(self) -> Dict[str, Any]:
        return {
            "device_id": self.device_id,
            "device_name": self.device_name,
            "app_version": self.app_version,
            "platform": self.platform,
            "capabilities": self.capabilities,
            "protocol_version": self.protocol_version,
            "state": self.state,
            "camera_id": self.camera_id,
            "stream_id": self.stream_id,
            "health": self.health,
            "clock_offset_ms": self.clock_offset_ms,
            "connected_at": self.connected_at,
            "last_seen": self.last_seen,
        }


class DeviceRegistry:
    """asyncio-safe registry of connected devices."""

    def __init__(self) -> None:
        self._devices: Dict[str, DeviceInfo] = {}
        self._lock = asyncio.Lock()

    async def register(self, info: DeviceInfo) -> Optional[DeviceConnection]:
        """Store ``info`` and return the replaced connection, if any.

        The caller closes the returned connection outside the lock.
        Re-registering on the same connection replaces the info only.
        """
        async with self._lock:
            old = self._devices.get(info.device_id)
            self._devices[info.device_id] = info
        if old and old.connection is not None and old.connection is not info.connection:
            return old.connection
        return None

    async def unregister_if_current(
        self, device_id: str, connection: DeviceConnection
    ) -> bool:
        """Remove the device only if ``connection`` is still its live connection."""
        async with self._lock:
            dev = self._devices.get(device_id)
            if dev and dev.connection is connection:
                del self._devices[device_id]
                return True
            return False

    async def get(self, device_id: str) -> Optional[DeviceInfo]:
        async with self._lock:
            return self._devices.get(device_id)

    async def list_devices(self) -> List[DeviceInfo]:
        async with self._lock:
            return list(self._devices.values())

    async def _current(
        self, device_id: str, connection: Optional[DeviceConnection]
    ) -> Optional[DeviceInfo]:
        dev = self._devices.get(device_id)
        if not dev:
            return None
        if connection is not None and dev.connection is not connection:
            return None
        return dev

    async def update_state(
        self,
        device_id: str,
        connection: Optional[DeviceConnection] = None,
        state: Optional[str] = None,
        camera_id: Optional[str] = None,
        stream_id: Optional[str] = None,
        capabilities: Optional[Dict[str, Any]] = None,
        health: Optional[Dict[str, Any]] = None,
        clear_stream: bool = False,
    ) -> None:
        async with self._lock:
            dev = await self._current(device_id, connection)
            if not dev:
                return
            if state is not None:
                dev.state = state
            if camera_id is not None:
                dev.camera_id = camera_id
            if stream_id is not None:
                dev.stream_id = stream_id
            if clear_stream:
                dev.stream_id = None
            if capabilities is not None:
                dev.capabilities = capabilities
            if health is not None:
                dev.health = health
            dev.touch()

    async def note_clock(
        self,
        device_id: str,
        phone_ms: float,
        host_ms: float,
        connection: Optional[DeviceConnection] = None,
    ) -> None:
        """Record one heartbeat's phone timestamp against the host receive time."""
        async with self._lock:
            dev = await self._current(device_id, connection)
            if dev:
                dev.clock_samples.append(host_ms - phone_ms)

    async def touch(
        self, device_id: str, connection: Optional[DeviceConnection] = None
    ) -> None:
        async with self._lock:
            dev = await self._current(device_id, connection)
            if dev:
                dev.touch()
