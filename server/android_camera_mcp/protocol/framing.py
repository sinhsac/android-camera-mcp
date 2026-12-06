"""Length-prefixed frame codec for the Android Camera device protocol.

Wire format:
  4-byte big-endian unsigned length + payload

Payload:
  1-byte kind (0x01 = JSON control, 0x02 = binary JPEG)
  remaining bytes = content

A framing error means the byte stream is out of sync and cannot be recovered.
The decoder raises FramingError and the caller must close the connection.
"""

from __future__ import annotations

import struct
from enum import IntEnum
from typing import Optional, Tuple


class MessageKind(IntEnum):
    JSON = 0x01
    JPEG = 0x02
    # Binary payload whose type is given by the preceding JSON reply's
    # "payload_type" (image/png, video/mp4). Only sent by phones after the
    # gateway announced "blob" in gateway_features; older gateways close the
    # connection on unknown kinds.
    BLOB = 0x03


# Conservative limit for still images (20 MiB)
MAX_FRAME_SIZE = 20 * 1024 * 1024


class FramingError(ValueError):
    """The stream is corrupt or out of sync; close the connection."""


class FrameEncoder:
    """Encode control or binary messages into wire frames."""

    @staticmethod
    def _encode(kind: MessageKind, data: bytes, max_size: int) -> bytes:
        if not isinstance(data, (bytes, bytearray)):
            raise TypeError("Payload must be bytes")
        length = 1 + len(data)
        if length > max_size:
            raise ValueError(f"Frame too large: {length} > {max_size}")
        return struct.pack(">IB", length, int(kind)) + bytes(data)

    @staticmethod
    def encode_json(data: bytes, max_size: int = MAX_FRAME_SIZE) -> bytes:
        return FrameEncoder._encode(MessageKind.JSON, data, max_size)

    @staticmethod
    def encode_jpeg(data: bytes, max_size: int = MAX_FRAME_SIZE) -> bytes:
        return FrameEncoder._encode(MessageKind.JPEG, data, max_size)

    @staticmethod
    def encode_blob(data: bytes, max_size: int = MAX_FRAME_SIZE) -> bytes:
        return FrameEncoder._encode(MessageKind.BLOB, data, max_size)


class FrameDecoder:
    """Incremental decoder that handles partial and combined TCP reads."""

    def __init__(self, max_size: int = MAX_FRAME_SIZE):
        self._buffer = bytearray()
        self._max_size = max_size

    def feed(self, data: bytes) -> None:
        if data:
            self._buffer.extend(data)

    def decode_one(self) -> Optional[Tuple[MessageKind, bytes]]:
        """Return (kind, content), or None if a full frame is not yet buffered.

        Raises FramingError on an invalid header. The buffer is left untouched
        in that case; the connection must be closed.
        """
        if len(self._buffer) < 4:
            return None

        (length,) = struct.unpack_from(">I", self._buffer, 0)
        if length == 0 or length > self._max_size:
            raise FramingError(f"Invalid frame length: {length}")

        total = 4 + length
        if len(self._buffer) < total:
            return None

        kind_byte = self._buffer[4]
        try:
            kind = MessageKind(kind_byte)
        except ValueError as e:
            raise FramingError(f"Unknown frame kind: 0x{kind_byte:02x}") from e

        content = bytes(self._buffer[5:total])
        del self._buffer[:total]
        return kind, content

    def reset(self) -> None:
        self._buffer.clear()

    @property
    def buffered(self) -> int:
        return len(self._buffer)
