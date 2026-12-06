package com.androidcameramcp.agent.transport

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Length-prefixed frame codec matching the server protocol.
 *
 * Frame = 4-byte big-endian length + payload
 * Payload = 1-byte kind (0x01 JSON, 0x02 JPEG, 0x03 typed blob) + content
 */
object MessageKind {
    const val JSON: Byte = 0x01
    const val JPEG: Byte = 0x02
    /** PNG / MP4 etc.; type in the reply's payload_type. Only if the gateway announced "blob". */
    const val BLOB: Byte = 0x03
}

const val MAX_FRAME_SIZE = 20 * 1024 * 1024

/** The byte stream is out of sync. The connection must be closed. */
class FramingException(message: String) : IOException(message)

class FrameEncoder {
    fun encodeJson(jsonUtf8: ByteArray): ByteArray = encode(MessageKind.JSON, jsonUtf8)

    fun encodeJpeg(jpeg: ByteArray): ByteArray = encode(MessageKind.JPEG, jpeg)

    fun encodeBlob(blob: ByteArray): ByteArray = encode(MessageKind.BLOB, blob)

    private fun encode(kind: Byte, content: ByteArray): ByteArray {
        val payloadLen = 1 + content.size
        require(payloadLen <= MAX_FRAME_SIZE) { "Frame too large: $payloadLen bytes" }
        val out = ByteBuffer.allocate(4 + payloadLen).order(ByteOrder.BIG_ENDIAN)
        out.putInt(payloadLen)
        out.put(kind)
        out.put(content)
        return out.array()
    }
}

/**
 * Incremental decoder. Handles partial and combined reads without copying the
 * whole buffer on every call.
 */
class FrameDecoder(private val maxSize: Int = MAX_FRAME_SIZE) {
    private var buf = ByteArray(64 * 1024)
    private var start = 0
    private var end = 0

    fun feed(data: ByteArray, offset: Int = 0, length: Int = data.size) {
        ensureCapacity(length)
        System.arraycopy(data, offset, buf, end, length)
        end += length
    }

    private fun ensureCapacity(extra: Int) {
        if (end + extra <= buf.size) return
        val used = end - start
        if (used + extra <= buf.size) {
            System.arraycopy(buf, start, buf, 0, used)
        } else {
            val bigger = ByteArray(maxOf(buf.size * 2, used + extra))
            System.arraycopy(buf, start, bigger, 0, used)
            buf = bigger
        }
        start = 0
        end = used
    }

    /**
     * @return Pair(kind, content), or null if a full frame is not buffered yet.
     * @throws FramingException on an invalid header.
     */
    fun decodeOne(): Pair<Byte, ByteArray>? {
        val available = end - start
        if (available < 4) return null

        val len = ByteBuffer.wrap(buf, start, 4).order(ByteOrder.BIG_ENDIAN).int
        if (len <= 0 || len > maxSize) throw FramingException("Invalid frame length: $len")
        if (available < 4 + len) return null

        val kind = buf[start + 4]
        if (kind != MessageKind.JSON && kind != MessageKind.JPEG) {
            throw FramingException("Unknown frame kind: $kind")
        }
        val content = buf.copyOfRange(start + 5, start + 4 + len)
        start += 4 + len
        if (start == end) {
            start = 0
            end = 0
        }
        return kind to content
    }

    fun reset() {
        start = 0
        end = 0
    }

    val buffered: Int get() = end - start
}
