package com.androidcameramcp.agent.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.androidcameramcp.agent.AgentPrefs
import com.androidcameramcp.agent.R
import com.androidcameramcp.agent.databinding.FragmentSettingsBinding
import com.androidcameramcp.agent.discovery.GatewayDiscovery
import com.androidcameramcp.agent.history.ActionHistory
import com.androidcameramcp.agent.history.ActionHistoryStore
import com.androidcameramcp.agent.log.TraceLog
import com.androidcameramcp.agent.service.CameraAgentService
import com.androidcameramcp.agent.vision.ml.MlCapabilityProbe
import com.androidcameramcp.agent.vision.ml.MlEngine
import com.androidcameramcp.agent.vision.ml.ModelCatalog
import com.androidcameramcp.agent.vision.ml.ModelSpec
import com.androidcameramcp.agent.vision.ml.ModelStore
import com.androidcameramcp.agent.vision.ml.Tier
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Dedicated Settings tab: gateway host/port + mDNS discovery, AI capture &
 * operation history retention settings (default 200), permissions, battery
 * exemption, and full camera/lens capability summary.
 */
class SettingsFragment : Fragment() {

    private var _binding: FragmentSettingsBinding? = null
    private val binding get() = _binding!!

    private val host: AgentHost? get() = activity as? AgentHost
    private var lastStatus = CameraAgentService.Status()
    private var updatingPresets = false
    private val mlStore by lazy { ModelStore(requireContext().applicationContext) }
    /** Only for benchmarks started here; the agent service has its own engine. */
    private var mlEngine: MlEngine? = null
    private var mlTier = Tier.BASIC

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val ctx = requireContext()

        val savedHost = AgentPrefs.getHost(ctx)
        if (savedHost.isNotEmpty()) binding.editHost.setText(savedHost)
        binding.editPort.setText(AgentPrefs.getPort(ctx).toString())

        binding.btnDiscover.setOnClickListener { discoverGateway() }
        binding.btnSaveGateway.setOnClickListener { saveGateway(connectAfter = false) }
        binding.btnConnect.setOnClickListener {
            if (lastStatus.running) {
                host?.disconnect()
            } else {
                saveGateway(connectAfter = true)
            }
        }

        // History preferences
        binding.switchHistoryEnabled.isChecked = AgentPrefs.isHistoryEnabled(ctx)
        binding.switchSavePreview.isChecked = AgentPrefs.isSavePreviewImages(ctx)
        binding.switchSavePreview.isEnabled = binding.switchHistoryEnabled.isChecked

        binding.switchHistoryEnabled.setOnCheckedChangeListener { _, checked ->
            AgentPrefs.setHistoryEnabled(ctx, checked)
            binding.switchSavePreview.isEnabled = checked
        }
        binding.switchSavePreview.setOnCheckedChangeListener { _, checked ->
            AgentPrefs.setSavePreviewImages(ctx, checked)
        }

        val currentLimit = AgentPrefs.getHistoryMaxEntries(ctx)
        binding.editHistoryLimit.setText(currentLimit.toString())
        syncPresetChip(currentLimit)

        binding.chipsHistoryPreset.setOnCheckedStateChangeListener { _, checkedIds ->
            if (updatingPresets) return@setOnCheckedStateChangeListener
            val preset = when (checkedIds.firstOrNull()) {
                R.id.chipLimit50 -> 50
                R.id.chipLimit100 -> 100
                R.id.chipLimit200 -> 200
                R.id.chipLimit500 -> 500
                R.id.chipLimit1000 -> 1000
                else -> null
            } ?: return@setOnCheckedStateChangeListener
            binding.editHistoryLimit.setText(preset.toString())
            applyHistoryLimit(preset)
        }

        binding.btnApplyHistoryLimit.setOnClickListener {
            binding.layoutHistoryLimit.error = null
            val parsed = binding.editHistoryLimit.text?.toString()?.trim()?.toIntOrNull()
            if (parsed == null || parsed !in AgentPrefs.MIN_HISTORY_MAX_ENTRIES..AgentPrefs.MAX_HISTORY_MAX_ENTRIES) {
                binding.layoutHistoryLimit.error = getString(R.string.settings_history_limit_error)
                return@setOnClickListener
            }
            applyHistoryLimit(parsed)
        }

        binding.btnClearHistory.setOnClickListener { confirmClearHistory() }
        setupIdleClose()
        binding.btnGrantPermissions.setOnClickListener { host?.requestPermissions() }
        binding.btnBattery.setOnClickListener { host?.openBatterySettings() }

        observeStatus()
        observeHistoryStats()
        setupMl()
    }

    override fun onResume() {
        super.onResume()
        refreshSystemStatus()
        refreshHistoryUsage()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        mlEngine?.close()
        mlEngine = null
        _binding = null
    }

    // ---- On-device AI ----

    private fun setupMl() {
        val ctx = requireContext().applicationContext
        binding.switchBlurFaces.setOnCheckedChangeListener { button, checked ->
            if (button.isPressed) mlStore.alwaysBlurFaces = checked
        }
        viewLifecycleOwner.lifecycleScope.launch {
            val profile = withContext(Dispatchers.Default) { MlCapabilityProbe.profile(ctx) }
            val b = _binding ?: return@launch
            mlTier = profile.tier
            b.txtMlDevice.text = getString(
                R.string.settings_ml_device,
                profile.tier.label,
                profile.soc,
                profile.totalRamMb / 1024.0,
                profile.gpuRenderer,
            )
            renderMlModels()
        }
    }

    private fun renderMlModels() {
        val b = _binding ?: return
        val ctx = requireContext()
        b.layoutMlModels.removeAllViews()
        for (spec in ModelCatalog.ALL) {
            val info = android.widget.TextView(ctx).apply {
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
                text = describeModel(spec)
                setPadding(0, 0, 0, (6 * resources.displayMetrics.density).toInt())
            }
            val sw = MaterialSwitch(ctx).apply {
                text = spec.title
                isChecked = mlStore.isEnabled(spec) && mlStore.isReady(spec)
            }
            sw.setOnCheckedChangeListener { button, checked ->
                if (!button.isPressed) return@setOnCheckedChangeListener
                if (checked) {
                    enableModel(spec, sw, info)
                } else {
                    mlStore.setEnabled(spec, false)
                    info.text = describeModel(spec)
                    syncBlurSwitch()
                }
            }
            b.layoutMlModels.addView(sw)
            b.layoutMlModels.addView(info)
        }
        syncBlurSwitch()
    }

    private fun enableModel(spec: ModelSpec, sw: MaterialSwitch, info: android.widget.TextView) {
        sw.isEnabled = false
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                if (!mlStore.isReady(spec)) {
                    info.text = getString(R.string.settings_ml_working, "Downloading ${spec.sizeBytes / 1_000_000} MB")
                    mlStore.download(spec)
                }
                mlStore.setEnabled(spec, true)
                info.text = getString(R.string.settings_ml_working, "Measuring GPU / NPU / CPU speed")
                val engine = mlEngine ?: MlEngine(requireContext().applicationContext, mlStore).also { mlEngine = it }
                engine.benchmark(spec)
            } catch (e: Exception) {
                TraceLog.w("Settings", "Enabling model ${spec.id} failed", e)
                if (!mlStore.isReady(spec)) mlStore.setEnabled(spec, false)
                context?.let { Toast.makeText(it, "${spec.title}: ${e.message}", Toast.LENGTH_LONG).show() }
            } finally {
                if (_binding != null) {
                    sw.isEnabled = true
                    sw.isChecked = mlStore.isEnabled(spec) && mlStore.isReady(spec)
                    info.text = describeModel(spec)
                    syncBlurSwitch()
                }
            }
        }
    }

    private fun describeModel(spec: ModelSpec): String {
        val parts = mutableListOf<String>()
        parts += if (mlStore.isReady(spec)) "downloaded" else "not downloaded"
        if (spec.recommendedFrom.ordinal <= mlTier.ordinal) parts += "recommended for this phone"
        mlStore.benchmark(spec)?.let { parts += "${it.optString("backend")} ${it.optDouble("p50_ms")} ms" }
        return getString(R.string.settings_ml_model_state, spec.sizeBytes / 1_000_000.0, parts.joinToString(" · ")) +
            "\n" + spec.description
    }

    private fun syncBlurSwitch() {
        val b = _binding ?: return
        val facesOn = mlStore.isEnabled(ModelCatalog.FACES) && mlStore.isReady(ModelCatalog.FACES)
        b.switchBlurFaces.isEnabled = facesOn
        b.switchBlurFaces.isChecked = facesOn && mlStore.alwaysBlurFaces
    }

    private fun observeStatus() {
        val h = host ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                h.statusFlow.collect { renderStatus(it) }
            }
        }
    }

    private fun observeHistoryStats() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                ActionHistory.version.collect { refreshHistoryUsage() }
            }
        }
    }

    private fun renderStatus(status: CameraAgentService.Status) {
        val b = _binding ?: return
        lastStatus = status
        val running = status.running
        b.editHost.isEnabled = !running
        b.editPort.isEnabled = !running
        b.btnDiscover.isEnabled = !running
        b.btnSaveGateway.isEnabled = !running
        b.txtDisconnectHint.isVisible = running
        b.btnConnect.setText(if (running) R.string.disconnect else R.string.connect)

        b.valDevice.text = status.deviceId.ifEmpty { "—" }
        if (status.cameras.isNotEmpty()) b.txtCaps.text = status.cameras
    }

    private fun refreshSystemStatus() {
        val h = host ?: return
        val b = _binding ?: return
        val hasCam = h.hasCameraPermission()
        b.txtPermissionStatus.setText(
            if (hasCam) R.string.settings_permissions_ok else R.string.settings_permissions_missing
        )
        b.btnGrantPermissions.isVisible = !hasCam

        val batteryOk = h.isIgnoringBatteryOptimizations()
        b.txtBatteryStatus.setText(
            if (batteryOk) R.string.battery_ok else R.string.battery_optimization_help
        )
        b.btnBattery.isVisible = !batteryOk
    }

    private fun refreshHistoryUsage() {
        val ctx = context ?: return
        val maxEntries = AgentPrefs.getHistoryMaxEntries(ctx)
        viewLifecycleOwner.lifecycleScope.launch {
            val stats = withContext(Dispatchers.IO) {
                ActionHistory.database()?.stats() ?: ActionHistoryStore.Stats(0, 0, 0)
            }
            val b = _binding ?: return@launch
            b.txtHistoryUsage.text = getString(
                R.string.settings_history_usage,
                stats.totalCount.toInt(),
                maxEntries,
                stats.imageCount.toInt(),
                HistoryAdapter.formatSize(stats.totalImageBytes),
            )
            b.btnClearHistory.isEnabled = stats.totalCount > 0
        }
    }

    private fun setupIdleClose() {
        val ctx = requireContext()
        val chips = mapOf(
            30 to R.id.chipIdle30,
            60 to R.id.chipIdle60,
            300 to R.id.chipIdle300,
            0 to R.id.chipIdleNever,
        )
        val current = AgentPrefs.getCameraIdleCloseSec(ctx)
        // A value set some other way shows the nearest choice.
        val shown = if (current == 0) 0 else chips.keys.filter { it > 0 }.minBy { kotlin.math.abs(it - current) }
        binding.chipsIdleClose.check(chips.getValue(shown))
        binding.chipsIdleClose.setOnCheckedStateChangeListener { _, checkedIds ->
            val seconds = chips.entries.firstOrNull { it.value == checkedIds.firstOrNull() }?.key
                ?: return@setOnCheckedStateChangeListener
            AgentPrefs.setCameraIdleCloseSec(ctx, seconds)
        }
    }

    private fun syncPresetChip(limit: Int) {
        val b = _binding ?: return
        updatingPresets = true
        try {
            val chipId = when (limit) {
                50 -> R.id.chipLimit50
                100 -> R.id.chipLimit100
                200 -> R.id.chipLimit200
                500 -> R.id.chipLimit500
                1000 -> R.id.chipLimit1000
                else -> View.NO_ID
            }
            if (chipId != View.NO_ID) {
                b.chipsHistoryPreset.check(chipId)
            } else {
                b.chipsHistoryPreset.clearCheck()
            }
        } finally {
            updatingPresets = false
        }
    }

    private fun applyHistoryLimit(limit: Int) {
        val ctx = context ?: return
        binding.layoutHistoryLimit.error = null
        syncPresetChip(limit)
        ActionHistory.applyMaxEntries(ctx, limit) { clamped ->
            activity?.runOnUiThread {
                if (isAdded) {
                    _binding?.editHistoryLimit?.setText(clamped.toString())
                    Toast.makeText(
                        ctx,
                        getString(R.string.settings_history_limit_saved, clamped),
                        Toast.LENGTH_SHORT,
                    ).show()
                    refreshHistoryUsage()
                }
            }
        }
    }

    private fun confirmClearHistory() {
        val ctx = context ?: return
        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.history_clear_title)
            .setMessage(R.string.history_clear_confirm)
            .setPositiveButton(R.string.history_clear) { _, _ ->
                ActionHistory.clearAll(ctx) {
                    activity?.runOnUiThread {
                        if (isAdded) {
                            Toast.makeText(ctx, R.string.history_cleared, Toast.LENGTH_SHORT).show()
                            refreshHistoryUsage()
                        }
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun saveGateway(connectAfter: Boolean) {
        val ctx = context ?: return
        val hostStr = binding.editHost.text?.toString()?.trim().orEmpty()
        binding.layoutHost.error = null
        binding.layoutPort.error = null
        if (hostStr.isEmpty()) {
            binding.layoutHost.error = getString(R.string.error_host)
            return
        }
        val port = binding.editPort.text?.toString()?.trim()?.toIntOrNull()
        if (port == null || port !in 1..65535) {
            binding.layoutPort.error = getString(R.string.error_port)
            return
        }
        AgentPrefs.setGateway(ctx, hostStr, port)
        if (connectAfter) {
            host?.connectTo(hostStr, port)
        } else {
            Toast.makeText(ctx, R.string.settings_saved, Toast.LENGTH_SHORT).show()
        }
    }

    private fun discoverGateway() {
        val ctx = context ?: return
        if (lastStatus.running) {
            Toast.makeText(ctx, R.string.disconnect_to_edit, Toast.LENGTH_SHORT).show()
            return
        }
        binding.btnDiscover.isEnabled = false
        binding.btnDiscover.text = getString(R.string.discovering)
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val found = withContext(Dispatchers.IO) {
                    GatewayDiscovery(ctx).discover(4_000L)
                }
                if (!isAdded || _binding == null) return@launch
                if (found.isEmpty()) {
                    Toast.makeText(ctx, R.string.discover_none, Toast.LENGTH_LONG).show()
                    return@launch
                }
                if (found.size == 1) {
                    val g = found[0]
                    binding.editHost.setText(g.host)
                    binding.editPort.setText(g.port.toString())
                    AgentPrefs.setGateway(ctx, g.host, g.port)
                    Toast.makeText(ctx, "${g.name} @ ${g.host}:${g.port}", Toast.LENGTH_SHORT).show()
                    return@launch
                }
                val labels = found.map { "${it.name}  ${it.host}:${it.port}" }.toTypedArray()
                MaterialAlertDialogBuilder(ctx)
                    .setTitle(R.string.discover_pick)
                    .setItems(labels) { _, which ->
                        val g = found[which]
                        _binding?.editHost?.setText(g.host)
                        _binding?.editPort?.setText(g.port.toString())
                        AgentPrefs.setGateway(ctx, g.host, g.port)
                    }
                    .show()
            } catch (e: Exception) {
                TraceLog.w(TAG, "Discover failed: ${e.message}")
                if (isAdded) Toast.makeText(ctx, R.string.discover_none, Toast.LENGTH_LONG).show()
            } finally {
                _binding?.let {
                    it.btnDiscover.isEnabled = !lastStatus.running
                    it.btnDiscover.setText(R.string.discover)
                }
            }
        }
    }

    companion object {
        private const val TAG = "SettingsTab"
    }
}
