package com.androidcameramcp.agent.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.androidcameramcp.agent.R
import com.androidcameramcp.agent.agent.AgentCore
import com.androidcameramcp.agent.agent.AgentEvent
import com.androidcameramcp.agent.camera.CameraController
import com.androidcameramcp.agent.log.TraceLog
import com.androidcameramcp.agent.transport.TcpClient
import com.androidcameramcp.agent.ui.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Foreground service that owns the camera, the gateway connection and the agent.
 *
 * CameraX is bound to this service's lifecycle, not to the Activity, so the
 * phone keeps answering capture requests with the screen off, the app in the
 * background, or after a screen rotation. A partial wake lock and a Wi-Fi lock
 * keep the CPU and network awake while connected. A network callback
 * reconnects as soon as Wi-Fi is back instead of waiting for the backoff.
 *
 * Control: start with [connectIntent] (via startForegroundService) and stop
 * with [stopIntent]. The Activity binds to observe [status] and to run a local
 * test capture.
 */
class CameraAgentService : LifecycleService() {

    enum class Phase { STOPPED, STARTING, CONNECTING, CONNECTED, REGISTERED, WAITING }

    data class Status(
        val running: Boolean = false,
        val phase: Phase = Phase.STOPPED,
        val detail: String = "",
        val gateway: String = "",
        val deviceId: String = "",
        val cameras: String = "",
        val cameraError: String = "",
        /** A camera is bound; false while it is closed to save power (or not started). */
        val cameraOpen: Boolean = false,
        /** elapsedRealtime when the gateway accepted the registration, 0 if not registered. */
        val onlineSince: Long = 0L,
        val lastRxAt: Long = 0L,
        val commandsOk: Int = 0,
        val commandsFailed: Int = 0,
        val busy: String = "",
        val lastCommand: String = "",
        val stream: String = "",
        val imageVersion: Int = 0,
        val imageInfo: String = "",
    )

    inner class LocalBinder : Binder() {
        val service: CameraAgentService get() = this@CameraAgentService
    }

    private val tag = "Service"
    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var cameraExecutor: ExecutorService
    private lateinit var camera: CameraController
    private var agent: AgentCore? = null
    private var connectJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var currentNetwork: Network? = null
    private var notifiedPhase: Phase? = null

    @Volatile var lastImage: CameraController.CaptureResult? = null
        private set

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    override fun onCreate() {
        super.onCreate()
        cameraExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "camera-capture") }
        camera = CameraController(
            this,
            cameraExecutor,
            onCameraError = { err -> _status.update { it.copy(cameraError = err) } },
            onOpenChanged = { open -> _status.update { it.copy(cameraOpen = open) } },
        )
        TraceLog.i(tag, "Service created")
    }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        return binder
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_CONNECT -> {
                val host = intent.getStringExtra(EXTRA_HOST).orEmpty()
                val port = intent.getIntExtra(EXTRA_PORT, DEFAULT_PORT)
                if (startInForeground() && host.isNotEmpty()) {
                    connect(host, port)
                } else {
                    shutdown()
                }
            }
            ACTION_STOP -> shutdown()
            // Restarted by the system without our intent: nothing to resume.
            else -> shutdown()
        }
        return START_NOT_STICKY
    }

    private fun startInForeground(): Boolean = try {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(getString(R.string.notification_text)), type)
        true
    } catch (e: Exception) {
        // e.g. camera permission missing, or started from the background.
        TraceLog.e(tag, "startForeground failed", e)
        _status.update { it.copy(running = false, phase = Phase.STOPPED, detail = "Cannot start service: ${e.message}") }
        false
    }

    private fun connect(host: String, port: Int) {
        connectJob?.cancel()
        connectJob = lifecycleScope.launch {
            agent?.stop()
            agent = null
            _status.update {
                it.copy(
                    running = true,
                    phase = Phase.STARTING,
                    gateway = "$host:$port",
                    detail = "Opening camera…",
                    cameraError = "",
                    onlineSince = 0L,
                )
            }

            try {
                camera.start(this@CameraAgentService)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Keep going: the agent retries opening the camera on each command.
                TraceLog.e(tag, "Camera start failed", e)
                _status.update { it.copy(cameraError = "Camera error: ${e.message}") }
            }
            _status.update { it.copy(cameras = capabilitySummary()) }

            acquireLocks()
            registerNetworkCallback()
            val a = AgentCore(applicationContext, lifecycleScope, camera, ::onAgentEvent)
            agent = a
            _status.update { it.copy(deviceId = a.deviceId) }
            a.start(host, port)
        }
    }

    /** Called on the main thread, or on the camera frame thread for stream updates. */
    private fun onAgentEvent(e: AgentEvent) {
        when (e) {
            is AgentEvent.Connection -> {
                val phase = when (e.state) {
                    TcpClient.State.CONNECTING -> Phase.CONNECTING
                    TcpClient.State.CONNECTED -> Phase.CONNECTED
                    TcpClient.State.REGISTERED -> Phase.REGISTERED
                    TcpClient.State.DISCONNECTED -> if (agent != null) Phase.WAITING else Phase.STOPPED
                }
                _status.update {
                    it.copy(
                        phase = phase,
                        detail = e.detail.orEmpty(),
                        onlineSince = when (phase) {
                            Phase.REGISTERED -> SystemClock.elapsedRealtime()
                            Phase.CONNECTED -> it.onlineSince
                            else -> 0L
                        },
                        lastRxAt = agent?.lastRxAt ?: it.lastRxAt,
                        busy = if (phase == Phase.REGISTERED || phase == Phase.CONNECTED) it.busy else "",
                    )
                }
                updateNotification(phase)
            }
            is AgentEvent.HeartbeatAck ->
                _status.update { it.copy(lastRxAt = SystemClock.elapsedRealtime()) }
            is AgentEvent.CommandStarted ->
                _status.update { it.copy(busy = "${e.action}…", lastRxAt = SystemClock.elapsedRealtime()) }
            is AgentEvent.CommandFinished -> _status.update {
                it.copy(
                    busy = "",
                    commandsOk = it.commandsOk + if (e.ok) 1 else 0,
                    commandsFailed = it.commandsFailed + if (e.ok) 0 else 1,
                    lastCommand = "${e.action} ${if (e.ok) "OK" else e.code} · ${e.totalMs} ms · ${now()}",
                    cameras = if (e.action == "select_camera" || e.action == "capture") capabilitySummary() else it.cameras,
                )
            }
            is AgentEvent.Image -> {
                lastImage = e.result
                _status.update {
                    it.copy(
                        imageVersion = it.imageVersion + 1,
                        imageInfo = "${e.source} · ${e.result.width}x${e.result.height} · " +
                            "${e.result.jpeg.size / 1024} KB · camera ${e.result.cameraId} · ${now()}",
                    )
                }
            }
            is AgentEvent.Stream -> _status.update { it.copy(stream = e.summary.orEmpty()) }
        }
    }

    private fun now(): String = LocalTime.now().format(TIME)

    private fun shutdown() {
        TraceLog.i(tag, "Shutting down")
        connectJob?.cancel()
        connectJob = null
        agent?.stop()
        agent = null
        camera.stop()
        unregisterNetworkCallback()
        releaseLocks()
        _status.update {
            Status(
                deviceId = it.deviceId,
                cameras = it.cameras,
                gateway = it.gateway,
                imageVersion = it.imageVersion,
                imageInfo = it.imageInfo,
                commandsOk = it.commandsOk,
                commandsFailed = it.commandsFailed,
                lastCommand = it.lastCommand,
            )
        }
        notifiedPhase = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** Local test capture for the Activity. Only valid while the service runs. */
    suspend fun localCapture(): CameraController.CaptureResult {
        val a = agent ?: throw IllegalStateException("Agent is not running. Press Connect first.")
        return a.localCapture()
    }

    private fun capabilitySummary(): String {
        val cams = try {
            camera.cameras()
        } catch (e: Exception) {
            return "Camera info unavailable: ${e.message}"
        }
        if (cams.isEmpty()) return "No cameras reported"
        val live = if (camera.previewFramesAvailable) "live frames ✓" else "live frames ✗ (stills only)"
        return cams.joinToString("\n") { c ->
            val active = if (c.id == camera.activeCameraId) " ● active" else ""
            "#${c.id} ${c.facing}$active — zoom ${"%.1f".format(c.zoomMin)}–${"%.1f".format(c.zoomMax)}x, " +
                "${c.maxJpegWidth}x${c.maxJpegHeight}, ${c.controls.joinToString(", ").ifEmpty { "no controls" }}"
        } + "\n" + live
    }

    // ---- Network ----

    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val previous = currentNetwork
                currentNetwork = network
                mainHandler.post {
                    if (previous != null && previous != network) {
                        TraceLog.i(tag, "Default network changed")
                        agent?.onNetworkChanged()
                    } else {
                        agent?.onNetworkAvailable()
                    }
                }
            }

            override fun onLost(network: Network) {
                if (network != currentNetwork) return
                currentNetwork = null
                mainHandler.post {
                    TraceLog.w(tag, "Network lost")
                    agent?.onNetworkLost()
                }
            }
        }
        try {
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        } catch (e: Exception) {
            TraceLog.w(tag, "Network callback unavailable", e)
        }
    }

    private fun unregisterNetworkCallback() {
        val cb = networkCallback ?: return
        networkCallback = null
        currentNetwork = null
        try {
            getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
    }

    // ---- Locks ----

    @SuppressLint("WakelockTimeout")
    private fun acquireLocks() {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AndroidCameraMCP:agent").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
        if (wifiLock == null) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(mode, "AndroidCameraMCP:agent").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseLocks() {
        try {
            wakeLock?.takeIf { it.isHeld }?.release()
        } catch (_: Exception) {
        }
        try {
            wifiLock?.takeIf { it.isHeld }?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
        wifiLock = null
    }

    override fun onDestroy() {
        TraceLog.i(tag, "Service destroyed")
        connectJob?.cancel()
        connectJob = null
        agent?.stop()
        agent = null
        camera.stop()
        camera.release()
        unregisterNetworkCallback()
        releaseLocks()
        cameraExecutor.shutdown()
        _status.update { it.copy(running = false, phase = Phase.STOPPED) }
        super.onDestroy()
    }

    // ---- Notification ----

    private fun updateNotification(phase: Phase) {
        if (phase == notifiedPhase || !_status.value.running) return
        notifiedPhase = phase
        val text = when (phase) {
            Phase.REGISTERED -> getString(R.string.notification_online, _status.value.gateway)
            Phase.WAITING -> getString(R.string.notification_reconnecting, _status.value.gateway)
            else -> getString(R.string.notification_connecting, _status.value.gateway)
        }
        try {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, buildNotification(text))
        } catch (e: Exception) {
            TraceLog.d(tag, "Notification update failed: ${e.message}")
        }
    }

    private fun buildNotification(text: String): Notification {
        val channelId = "camera_agent"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }

        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this,
            1,
            stopIntent(this),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, channelId)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentIntent(open)
            .addAction(0, getString(R.string.disconnect), stop)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val NOTIFICATION_ID = 42
        private const val ACTION_CONNECT = "com.androidcameramcp.agent.CONNECT"
        private const val ACTION_STOP = "com.androidcameramcp.agent.STOP"
        private const val EXTRA_HOST = "host"
        private const val EXTRA_PORT = "port"
        const val DEFAULT_PORT = 8765
        private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

        fun connectIntent(context: Context, host: String, port: Int): Intent =
            Intent(context, CameraAgentService::class.java)
                .setAction(ACTION_CONNECT)
                .putExtra(EXTRA_HOST, host)
                .putExtra(EXTRA_PORT, port)

        fun stopIntent(context: Context): Intent =
            Intent(context, CameraAgentService::class.java).setAction(ACTION_STOP)
    }
}
