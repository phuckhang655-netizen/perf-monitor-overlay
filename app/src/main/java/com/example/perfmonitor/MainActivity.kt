package com.example.perfmonitor

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import com.example.perfmonitor.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_RAM = "extra_ram"
        const val EXTRA_RAM_USED_GB = "extra_ram_used_gb"
        const val EXTRA_RAM_TOTAL_GB = "extra_ram_total_gb"
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var telemetryReader: HardwareTelemetryReader
    private lateinit var fpsSampler: FpsSampler
    private val uiHandler = Handler(Looper.getMainLooper())

    private var gaugeCpu: CircularPercentView? = null
    private var gaugeGpu: CircularPercentView? = null
    private var gaugeRam: CircularPercentView? = null
    private var tvExtendedMetrics: TextView? = null
    private var tvThermalDump: TextView? = null

    private var localFps = 0
    private var lastCpu = 0
    private var lastGpu: Int? = null
    private var lastRam = 0
    private var lastRamUsedGb = 0f
    private var lastRamTotalGb = 0f
    private var lastTemp: Float? = null
    private var lastSource = ""
    private var lastZones = ""

    private val telemetryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == OverlayMonitorService.ACTION_TELEMETRY_UPDATE) {
                localFps = intent.getIntExtra(OverlayMonitorService.EXTRA_FPS, localFps)
                lastCpu = intent.getIntExtra(OverlayMonitorService.EXTRA_CPU, lastCpu)
                val g = intent.getIntExtra(OverlayMonitorService.EXTRA_GPU, -1)
                lastGpu = if (g >= 0) g else null

                val r = intent.getIntExtra(EXTRA_RAM, -1)
                if (r >= 0) {
                    lastRam = r
                    lastRamUsedGb = intent.getFloatExtra(EXTRA_RAM_USED_GB, lastRamUsedGb)
                    lastRamTotalGb = intent.getFloatExtra(EXTRA_RAM_TOTAL_GB, lastRamTotalGb)
                } else {
                    val snap = telemetryReader.readSnapshot()
                    lastRam = snap.ramPercent
                    lastRamUsedGb = snap.ramUsedGb
                    lastRamTotalGb = snap.ramTotalGb
                }

                val t = intent.getFloatExtra(OverlayMonitorService.EXTRA_TEMP, -1f)
                lastTemp = if (t > 0f) t else null
                lastSource = intent.getStringExtra(OverlayMonitorService.EXTRA_SOURCE) ?: lastSource
                lastZones = telemetryReader.scanReadableThermalZones()
                renderMetrics()
            }
        }
    }

    private val localPollRunnable = object : Runnable {
        override fun run() {
            if (!OverlayMonitorService.isOverlayRunning) {
                val snap = telemetryReader.readSnapshot()
                lastCpu = snap.cpuPercent
                lastGpu = snap.gpuPercent
                lastRam = snap.ramPercent
                lastRamUsedGb = snap.ramUsedGb
                lastRamTotalGb = snap.ramTotalGb
                lastTemp = snap.cpuTempC
                lastSource = snap.sourceSummary
                lastZones = snap.readableZones
                renderMetrics()
            }
            updateUiState()
            uiHandler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        attachGaugesAndToggles()

        telemetryReader = HardwareTelemetryReader(this)
        val initialSnap = telemetryReader.readSnapshot()
        lastCpu = initialSnap.cpuPercent
        lastGpu = initialSnap.gpuPercent
        lastRam = initialSnap.ramPercent
        lastRamUsedGb = initialSnap.ramUsedGb
        lastRamTotalGb = initialSnap.ramTotalGb
        lastTemp = initialSnap.cpuTempC
        lastSource = initialSnap.sourceSummary
        lastZones = initialSnap.readableZones

        fpsSampler = FpsSampler { fps ->
            localFps = fps
            renderMetrics()
        }

        binding.btnGrantPermission.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }

        binding.btnToggleOverlay.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
                return@setOnClickListener
            }

            val serviceIntent = Intent(this, OverlayMonitorService::class.java)
            if (OverlayMonitorService.isOverlayRunning) {
                stopService(serviceIntent)
            } else {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(serviceIntent)
                } else {
                    startService(serviceIntent)
                }
            }
            uiHandler.postDelayed({ updateUiState() }, 250L)
        }

        renderMetrics()
    }

    override fun onResume() {
        super.onResume()
        val filter = IntentFilter(OverlayMonitorService.ACTION_TELEMETRY_UPDATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(telemetryReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(telemetryReceiver, filter)
        }
        fpsSampler.start()
        updateUiState()
        uiHandler.post(localPollRunnable)
    }

    override fun onPause() {
        uiHandler.removeCallbacks(localPollRunnable)
        fpsSampler.stop()
        try {
            unregisterReceiver(telemetryReceiver)
        } catch (_: Exception) {
        }
        super.onPause()
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }

    private fun attachGaugesAndToggles() {
        val targetGroup = when (val root = binding.root) {
            is ViewGroup -> {
                if (root.childCount == 1 && root.getChildAt(0) is ViewGroup) {
                    root.getChildAt(0) as ViewGroup
                } else {
                    root
                }
            }
            else -> null
        } ?: return

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setBackgroundColor(Color.parseColor("#111827"))
            val lp = ViewGroup.MarginLayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(dp(12), dp(12), dp(12), dp(8))
            }
            layoutParams = lp
        }

        val gaugesRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(8))
        }

        val cpuView = CircularPercentView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(84), dp(84)).apply {
                setMargins(dp(8), 0, dp(8), 0)
            }
        }
        val gpuView = CircularPercentView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(84), dp(84)).apply {
                setMargins(dp(8), 0, dp(8), 0)
            }
        }
        val ramView = CircularPercentView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(84), dp(84)).apply {
                setMargins(dp(8), 0, dp(8), 0)
            }
        }

        gaugesRow.addView(cpuView)
        gaugesRow.addView(gpuView)
        gaugesRow.addView(ramView)
        panel.addView(gaugesRow)

        val extView = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#E2E8F0"))
            setPadding(dp(4), dp(2), dp(4), dp(8))
        }
        panel.addView(extView)

        val scrollToggles = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
        }
        val togglesRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val toggleSpecs = listOf(
            "CPU" to MonitorPrefs.KEY_CPU,
            "GPU" to MonitorPrefs.KEY_GPU,
            "RAM" to MonitorPrefs.KEY_RAM,
            "Temp" to MonitorPrefs.KEY_TEMP,
            "FPS" to MonitorPrefs.KEY_FPS
        )

        for ((title, prefKey) in toggleSpecs) {
            val sw = SwitchCompat(this).apply {
                text = title
                textSize = 12f
                setTextColor(Color.parseColor("#F8FAFC"))
                isChecked = MonitorPrefs.isEnabled(this@MainActivity, prefKey, true)
                setPadding(dp(6), 0, dp(10), 0)
                setOnCheckedChangeListener { _, checked ->
                    MonitorPrefs.setEnabled(this@MainActivity, prefKey, checked)
                    renderMetrics()
                }
            }
            togglesRow.addView(sw)
        }

        scrollToggles.addView(togglesRow)
        panel.addView(scrollToggles)

        val dumpView = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(dp(16), dp(8), dp(16), dp(24))
        }

        targetGroup.addView(panel)
        targetGroup.addView(dumpView)

        gaugeCpu = cpuView
        gaugeGpu = gpuView
        gaugeRam = ramView
        tvExtendedMetrics = extView
        tvThermalDump = dumpView
    }

    private fun updateUiState() {
        val hasOverlayPerm = Settings.canDrawOverlays(this)
        binding.tvPermissionStatus.text = if (hasOverlayPerm) {
            "Trạng thái quyền Overlay: Đã cấp quyền"
        } else {
            "Trạng thái quyền Overlay: Chưa cấp quyền"
        }

        binding.btnToggleOverlay.text = if (OverlayMonitorService.isOverlayRunning) {
            "Tắt Overlay"
        } else {
            "Bật Overlay"
        }
    }

    private fun renderMetrics() {
        val showCpu = MonitorPrefs.isEnabled(this, MonitorPrefs.KEY_CPU, true)
        val showGpu = MonitorPrefs.isEnabled(this, MonitorPrefs.KEY_GPU, true)
        val showRam = MonitorPrefs.isEnabled(this, MonitorPrefs.KEY_RAM, true)
        val showTemp = MonitorPrefs.isEnabled(this, MonitorPrefs.KEY_TEMP, true)
        val showFps = MonitorPrefs.isEnabled(this, MonitorPrefs.KEY_FPS, true)

        gaugeCpu?.visibility = if (showCpu) View.VISIBLE else View.GONE
        gaugeGpu?.visibility = if (showGpu) View.VISIBLE else View.GONE
        gaugeRam?.visibility = if (showRam) View.VISIBLE else View.GONE

        gaugeCpu?.setData(lastCpu, "#38BDF8", "CPU")
        gaugeGpu?.setData(lastGpu ?: 0, "#A78BFA", "GPU")
        gaugeRam?.setData(lastRam, "#34D399", "RAM")

        val parts = mutableListOf<String>()
        if (showFps) {
            val fpsText = if (localFps > 0) "$localFps" else "--"
            parts.add("FPS: $fpsText")
        }
        if (showCpu) {
            parts.add("CPU: ${lastCpu}%")
        }
        if (showGpu) {
            val gpuText = if (lastGpu != null) "${lastGpu}%" else "N/A"
            parts.add("GPU: $gpuText")
        }
        if (showRam) {
            val memDetail = if (lastRamTotalGb > 0f) {
                " (${String.format("%.1f", lastRamUsedGb)}/${String.format("%.1f", lastRamTotalGb)}G)"
            } else {
                ""
            }
            parts.add("RAM: ${lastRam}%$memDetail")
        }
        if (showTemp) {
            val tempText = if (lastTemp != null) String.format("%.1f°C", lastTemp) else "N/A"
            parts.add("Temp: $tempText")
        }

        val summaryLine = if (parts.isEmpty()) {
            "Đang ẩn tất cả chỉ số"
        } else {
            parts.joinToString(" | ")
        }

        binding.tvLiveMetrics.text = summaryLine
        tvExtendedMetrics?.text = summaryLine

        if (lastSource.isNotEmpty()) {
            binding.tvSensorSource.text = "Nguồn dữ liệu: $lastSource"
        }

        if (lastZones.isNotEmpty()) {
            tvThermalDump?.text = lastZones
        }
    }
}
