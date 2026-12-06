package com.androidcameramcp.agent.transport

import android.os.SystemClock
import com.androidcameramcp.agent.log.TraceLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONException
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min
import kotlin.random.Random

/**
 * Persistent TCP client with reconnect, framing and JSON helpers.
 *
 * - All writes go through one mutex, so frames from heartbeats and replies
 *   can never interleave on the socket.
 * - A response and its JPEG payload are written under the same lock.
 * - The gateway answers every heartbeat. If nothing is received for
 *   [READ_TIMEOUT_MS] the connection is treated as dead and re-opened,
 *   instead of waiting for TCP keepalive (which can take hours).
 * - A framing error closes the socket; the reconnect starts a clean stream.
 * - Reconnect uses exponential backoff with jitter, but [kickReconnect]
 *   (called when the network comes back) skips the remaining wait.
 */
class TcpClient(
    private val scope: CoroutineScope,
    private val onControlMessage: (JSONObject) -> Unit,
    private val onConnectionState: (State, String?) -> Unit,
) {
    enum class State { DISCONNECTED, CONNECTING, CONNECTED, REGISTERED }

    private val tag = "Tcp"
    private val encoder = FrameEncoder()
    private val writeMutex = Mutex()

    /** elapsedRealtime when the current write started, 0 if no write is running. */
    private val writeStartedAt = AtomicLong(0)

    @Volatile private var socket: Socket? = null
    @Volatile private var output: OutputStream? = null
    @Volatile private var running = false
    @Volatile private var wake: CompletableDeferred<Unit>? = null
    @Volatile private var kickRequested = false
    private var loopJob: Job? = null

    @Volatile var state: State = State.DISCONNECTED
        private set

    /** elapsedRealtime of the last frame received from the gateway. */
    @Volatile var lastRxAt: Long = 0L
        private set

    val isConnected: Boolean get() = state == State.CONNECTED || state == State.REGISTERED

    fun connect(host: String, port: Int) {
        running = true
        loopJob?.cancel()
        closeQuietly(socket)
        loopJob = scope.launch(Dispatchers.IO) { runLoop(host, port) }
    }

    fun disconnect() {
        running = false
        loopJob?.cancel()
        loopJob = null
        // Close synchronously: the caller may cancel our scope right after.
        closeQuietly(socket)
        setState(State.DISCONNECTED, null)
    }

    fun markRegistered() {
        if (state == State.CONNECTED) setState(State.REGISTERED, "Registered with gateway")
    }

    /** Skip the current reconnect backoff (e.g. Wi-Fi just came back). */
    fun kickReconnect() {
        if (!running || isConnected) return
        kickRequested = true
        wake?.complete(Unit)
    }

    /** Close the current socket; the loop reconnects. */
    fun dropConnection(reason: String) {
        val s = socket ?: return
        TraceLog.w(tag, "Dropping connection: $reason")
        closeQuietly(s)
    }

    suspend fun sendJson(obj: JSONObject) {
        send(encoder.encodeJson(obj.toString().toByteArray(Charsets.UTF_8)))
    }

    /** Write a JSON header and the JPEG payload that belongs to it, back to back. */
    suspend fun sendJsonThenJpeg(obj: JSONObject, jpeg: ByteArray) {
        send(
            encoder.encodeJson(obj.toString().toByteArray(Charsets.UTF_8)),
            encoder.encodeJpeg(jpeg),
        )
    }

    /** A reply followed by a typed binary payload (PNG, MP4); see MessageKind.BLOB. */
    suspend fun sendJsonThenBlob(obj: JSONObject, blob: ByteArray) {
        send(
            encoder.encodeJson(obj.toString().toByteArray(Charsets.UTF_8)),
            encoder.encodeBlob(blob),
        )
    }

    private suspend fun send(vararg frames: ByteArray) = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            val out = output ?: throw IOException("Not connected")
            writeStartedAt.set(SystemClock.elapsedRealtime())
            try {
                for (f in frames) out.write(f)
                out.flush()
            } catch (e: IOException) {
                // Force the reader to fail and the loop to reconnect.
                closeQuietly(socket)
                throw e
            } finally {
                writeStartedAt.set(0)
            }
        }
    }

    private suspend fun runLoop(host: String, port: Int) {
        var backoffMs = INITIAL_BACKOFF_MS
        var attempt = 0
        while (running && currentCoroutineContext().isActive) {
            attempt++
            setState(State.CONNECTING, "Connecting to $host:$port (attempt $attempt)…")
            val s = Socket()
            var reason: String
            val t0 = SystemClock.elapsedRealtime()
            try {
                s.tcpNoDelay = true
                s.keepAlive = true
                s.sendBufferSize = SEND_BUFFER_BYTES
                s.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                s.soTimeout = READ_TIMEOUT_MS
                socket = s
                output = BufferedOutputStream(s.getOutputStream(), 64 * 1024)
                backoffMs = INITIAL_BACKOFF_MS
                attempt = 0
                lastRxAt = SystemClock.elapsedRealtime()
                TraceLog.i(tag, "Connected to $host:$port in ${SystemClock.elapsedRealtime() - t0} ms")
                setState(State.CONNECTED, "TCP connected")
                readLoop(s.getInputStream())
                reason = "Gateway closed the connection"
            } catch (e: CancellationException) {
                closeQuietly(s)
                throw e
            } catch (e: Exception) {
                reason = e.message ?: e.javaClass.simpleName
            } finally {
                if (socket === s) {
                    output = null
                    socket = null
                }
                closeQuietly(s)
            }
            // Stopped, or replaced by a newer connect() call.
            if (!running || !currentCoroutineContext().isActive) break

            val waitMs = if (kickRequested) 0L else backoffMs + Random.nextLong(0, backoffMs / 4 + 1)
            TraceLog.w(tag, "Disconnected: $reason. Retry in ${waitMs} ms")
            setState(State.DISCONNECTED, "$reason. Reconnecting in ${(waitMs + 500) / 1000}s")
            val w = CompletableDeferred<Unit>()
            wake = w
            val kicked = kickRequested || withTimeoutOrNull(waitMs) { w.await(); true } == true
            wake = null
            kickRequested = false
            if (kicked) {
                TraceLog.i(tag, "Network change: reconnecting now")
                backoffMs = INITIAL_BACKOFF_MS
            } else {
                backoffMs = min(backoffMs * 2, MAX_BACKOFF_MS)
            }
        }
    }

    private fun readLoop(input: InputStream) {
        val decoder = FrameDecoder()
        val buf = ByteArray(64 * 1024)
        while (running) {
            val n = try {
                input.read(buf)
            } catch (e: SocketTimeoutException) {
                // A long upload blocks our heartbeat; that is not a dead link.
                val startedAt = writeStartedAt.get()
                if (startedAt != 0L &&
                    SystemClock.elapsedRealtime() - startedAt < MAX_WRITE_STALL_MS
                ) {
                    continue
                }
                throw IOException("No data from gateway for ${READ_TIMEOUT_MS / 1000}s")
            }
            if (n < 0) return
            lastRxAt = SystemClock.elapsedRealtime()
            decoder.feed(buf, 0, n)
            while (true) {
                val (kind, content) = decoder.decodeOne() ?: break
                if (kind != MessageKind.JSON) continue // server never sends JPEG
                val json = try {
                    JSONObject(String(content, Charsets.UTF_8))
                } catch (e: JSONException) {
                    TraceLog.w(tag, "Bad JSON from gateway: ${e.message}")
                    continue
                }
                onControlMessage(json)
            }
        }
    }

    private fun setState(s: State, detail: String?) {
        state = s
        onConnectionState(s, detail)
    }

    private fun closeQuietly(s: Socket?) {
        try {
            s?.close()
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 10_000
        // Heartbeat is every 10s and the gateway acks each one.
        private const val READ_TIMEOUT_MS = 35_000
        private const val MAX_WRITE_STALL_MS = 120_000L
        private const val INITIAL_BACKOFF_MS = 1_000L
        private const val MAX_BACKOFF_MS = 30_000L
        // Large JPEGs leave the app faster with a bigger kernel buffer.
        private const val SEND_BUFFER_BYTES = 512 * 1024
    }
}
