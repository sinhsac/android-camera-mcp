package com.androidcameramcp.agent.ui

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.androidcameramcp.agent.AgentPrefs
import com.androidcameramcp.agent.R
import com.androidcameramcp.agent.agent.DeviceHealth
import com.androidcameramcp.agent.databinding.FragmentHomeBinding
import com.androidcameramcp.agent.history.ActionHistory
import com.androidcameramcp.agent.history.ActionHistoryStore
import com.androidcameramcp.agent.log.TraceLog
import com.androidcameramcp.agent.service.CameraAgentService
import com.androidcameramcp.agent.service.CameraAgentService.Phase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Primary tab: live connection status, quick Connect/Disconnect, and a spacious
 * preview of the latest picture taken by the AI or Test capture.
 */
class HomeFragment : Fragment() {

    private var _binding: FragmentHomeBinding? = null
    private val binding get() = _binding!!

    private val host: AgentHost? get() = activity as? AgentHost
    private var shownImageVersion = -1
    private var lastStatus = CameraAgentService.Status()
    private var healthText = ""
    private var healthReadAt = 0L

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentHomeBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.btnConnect.setOnClickListener { host?.connectWithSavedConfig() }
        binding.btnDisconnect.setOnClickListener { host?.disconnect() }
        binding.btnOpenSettings.setOnClickListener { host?.openSettingsTab() }
        binding.btnOpenHistory.setOnClickListener { host?.openHistoryTab() }
        binding.btnBattery.setOnClickListener { host?.openBatterySettings() }
        binding.btnCapture.setOnClickListener { testCapture() }
        binding.previewBox.setOnClickListener { openLatestImageDetail() }

        observeStatus()
        startTicker()
    }

    override fun onResume() {
        super.onResume()
        refreshBannerAndGateway()
        loadLatestStoredPreviewIfEmpty()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private fun refreshBannerAndGateway() {
        val h = host ?: return
        val b = _binding ?: return
        b.cardBattery.isVisible = !h.isIgnoringBatteryOptimizations()
        if (lastStatus.gateway.isEmpty()) {
            val savedHost = AgentPrefs.getHost(requireContext())
            val savedPort = AgentPrefs.getPort(requireContext())
            b.valGateway.text = if (savedHost.isNotEmpty()) {
                "$savedHost:$savedPort"
            } else {
                getString(R.string.gateway_not_set)
            }
        }
    }

    private fun observeStatus() {
        val h = host ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                h.statusFlow.collect { render(it) }
            }
        }
    }

    private fun startTicker() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    renderTimes(lastStatus)
                    delay(1_000)
                }
            }
        }
    }

    private fun testCapture() {
        val s = host?.service
        if (s == null || !s.status.value.running) {
            Toast.makeText(requireContext(), R.string.connect_first, Toast.LENGTH_LONG).show()
            return
        }
        binding.btnCapture.isEnabled = false
        binding.progressCapture.isVisible = true
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                s.localCapture()
            } catch (e: Exception) {
                TraceLog.w(TAG, "Test capture failed: ${e.message}")
                context?.let {
                    Toast.makeText(it, "Capture error: ${e.message}", Toast.LENGTH_LONG).show()
                }
            } finally {
                _binding?.let {
                    it.btnCapture.isEnabled = lastStatus.running
                    it.progressCapture.isVisible = false
                }
            }
        }
    }

    private fun openLatestImageDetail() {
        val ctx = context ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            val latest = withContext(Dispatchers.IO) {
                ActionHistory.database()?.query(ActionHistoryStore.Filter.IMAGES, limit = 1)?.firstOrNull()
            }
            if (latest != null && isAdded) {
                startActivity(
                    Intent(ctx, HistoryDetailActivity::class.java)
                        .putExtra(HistoryDetailActivity.EXTRA_ENTRY_ID, latest.id)
                )
            }
        }
    }

    /** If the service hasn't taken an image in this session yet, show the last saved one from History. */
    private fun loadLatestStoredPreviewIfEmpty() {
        if (shownImageVersion >= 0 && lastStatus.imageVersion > 0) return
        val ctx = context ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                val latest = ActionHistory.database()
                    ?.query(ActionHistoryStore.Filter.IMAGES, limit = 1)
                    ?.firstOrNull() ?: return@withContext null
                val name = latest.imageFile ?: return@withContext null
                val file = ActionHistory.imageFile(ctx, name)
                if (!file.exists()) return@withContext null
                val bmp = decodeSampledFile(file.absolutePath, PREVIEW_DECODE_MAX) ?: return@withContext null
                latest to bmp
            } ?: return@launch
            val b = _binding ?: return@launch
            if (shownImageVersion > 0) return@launch
            val (entry, bmp) = result
            b.imgPreview.setImageBitmap(bmp)
            b.txtNoImage.isVisible = false
            b.txtImageInfo.text = buildString {
                append(entry.source)
                if (entry.width > 0 && entry.height > 0) append(" · ${entry.width}×${entry.height}")
                if (entry.imageBytes > 0) append(" · ${entry.imageBytes / 1024} KB")
                entry.cameraId?.let { append(" · camera $it") }
            }
            b.txtImageInfo.isVisible = true
        }
    }

    private fun render(status: CameraAgentService.Status) {
        val b = _binding ?: return
        val ctx = context ?: return
        lastStatus = status
        val (label, colorRes) = when (status.phase) {
            Phase.STOPPED -> R.string.status_stopped to R.color.status_idle
            Phase.STARTING -> R.string.status_starting to R.color.status_busy
            Phase.CONNECTING -> R.string.status_connecting to R.color.status_busy
            Phase.CONNECTED -> R.string.status_connected to R.color.status_busy
            Phase.REGISTERED -> R.string.status_online to R.color.status_online
            Phase.WAITING -> R.string.status_waiting to R.color.status_error
        }
        b.txtStatus.setText(label)
        b.statusDot.backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(ctx, colorRes))
        b.txtStatusDetail.text = status.detail
        b.txtStatusDetail.isVisible = status.detail.isNotEmpty()
        b.txtBusy.text = getString(R.string.busy_now, status.busy)
        b.txtBusy.isVisible = status.busy.isNotEmpty()
        b.txtWarning.text = status.cameraError
        b.txtWarning.isVisible = status.cameraError.isNotEmpty()

        val savedHost = AgentPrefs.getHost(ctx)
        val savedPort = AgentPrefs.getPort(ctx)
        b.valGateway.text = status.gateway.ifEmpty {
            if (savedHost.isNotEmpty()) "$savedHost:$savedPort" else getString(R.string.gateway_not_set)
        }
        b.valCommands.text = getString(R.string.commands_count, status.commandsOk, status.commandsFailed)
        b.valLastCommand.text = status.lastCommand.ifEmpty { "—" }
        b.valStream.text = status.stream.ifEmpty { getString(R.string.stream_off) }
        b.valCamera.setText(
            when {
                !status.running -> R.string.camera_off
                status.cameraOpen -> R.string.camera_open
                else -> R.string.camera_idle
            },
        )

        b.btnConnect.isEnabled = !status.running
        b.btnDisconnect.isEnabled = status.running
        b.btnCapture.isEnabled = status.running && !b.progressCapture.isVisible

        renderImage(status)
        renderTimes(status)
    }

    private fun renderTimes(status: CameraAgentService.Status) {
        val b = _binding ?: return
        val ctx = context ?: return
        val now = SystemClock.elapsedRealtime()
        b.txtUptime.text = if (status.phase == Phase.REGISTERED && status.onlineSince > 0) {
            getString(R.string.online_for, duration(now - status.onlineSince))
        } else {
            ""
        }
        b.valLastContact.text = if (status.running && status.lastRxAt > 0) {
            getString(R.string.seconds_ago, ((now - status.lastRxAt) / 1000).toInt())
        } else {
            "—"
        }
        if (now - healthReadAt > HEALTH_REFRESH_MS || healthText.isEmpty()) {
            healthReadAt = now
            healthText = try {
                DeviceHealth.summary(ctx)
            } catch (_: Throwable) {
                ""
            }
        }
        b.valPhone.text = healthText.ifEmpty { "—" }
    }

    private fun renderImage(status: CameraAgentService.Status) {
        if (status.imageVersion == shownImageVersion) return
        val image = host?.service?.lastImage ?: return
        shownImageVersion = status.imageVersion
        binding.txtImageInfo.text = status.imageInfo
        binding.txtImageInfo.isVisible = status.imageInfo.isNotEmpty()
        viewLifecycleOwner.lifecycleScope.launch {
            val bmp = withContext(Dispatchers.Default) {
                try {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(image.jpeg, 0, image.jpeg.size, bounds)
                    var sample = 1
                    while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= PREVIEW_DECODE_MAX) {
                        sample *= 2
                    }
                    BitmapFactory.decodeByteArray(
                        image.jpeg,
                        0,
                        image.jpeg.size,
                        BitmapFactory.Options().apply { inSampleSize = sample },
                    )
                } catch (e: Throwable) {
                    TraceLog.w(TAG, "Cannot show image: ${e.message}")
                    null
                }
            }
            if (bmp != null) {
                _binding?.let {
                    it.imgPreview.setImageBitmap(bmp)
                    it.txtNoImage.isVisible = false
                }
            }
        }
    }

    private fun decodeSampledFile(path: String, maxDim: Int) = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxDim) sample *= 2
        BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
    } catch (_: Throwable) {
        null
    }

    private fun duration(ms: Long): String {
        val s = ms / 1000
        return when {
            s < 60 -> "${s}s"
            s < 3600 -> "${s / 60}m ${s % 60}s"
            else -> "${s / 3600}h ${(s % 3600) / 60}m"
        }
    }

    companion object {
        private const val TAG = "HomeTab"
        private const val HEALTH_REFRESH_MS = 15_000L
        private const val PREVIEW_DECODE_MAX = 1200
    }
}
