package com.example.perfmonitor

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import com.example.perfmonitor.databinding.ActivityMainBinding
import java.util.Locale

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

    private var tvShizukuStatus: TextView? = null
    private var btnToggleShizukuSampling: Button? = null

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
            val intervalMs = MonitorPrefs.getPollIntervalMs(this@MainActivity)
            val shizukuFps = if (ShizukuShellBridge.hasPermission()) {
                ShizukuShellBridge.latestGameFps
            } else {
                null
            }
            if (shizukuFps != null && shizukuFps > 0f) {
                localFps = shizukuFps.toInt()
            }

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
            uiHandler.postDelayed(this, intervalMs)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ShizukuShellBridge.registerListeners()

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
            val shizukuActive = ShizukuShellBridge.hasPermission() &&
                (ShizukuShellBridge.latestGameFps ?: 0f) > 0f
            if (!shizukuActive) {
                localFps = fps
                renderMetrics()
            }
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

            val serviceIntent = Intent(this, OverlayMonitorService::class.java).apply {
                putExtra(
                    OverlayMonitorService.EXTRA_PERIOD_MS,
                    MonitorPrefs.getPollIntervalMs(this@MainActivity)
                )
            }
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
        refreshShizukuStatus()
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
        refreshShizukuStatus()
        uiHandler.removeCallbacks(localPollRunnable)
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

    override fun onDestroy() {
        uiHandler.removeCallbacksAndMessages(null)
        ShizukuShellBridge.unregisterListeners()
        super.onDestroy()
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }

    private fun boxBg(fillHex: String, strokeHex: String, radiusDp: Int = 10): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.parseColor(fillHex))
            setStroke(dp(1).coerceAtLeast(1), Color.parseColor(strokeHex))
        }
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
            background = boxBg("#111827", "#23304A", 14)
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

        val toggleSpecs = listOf(
            "CPU" to MonitorPrefs.KEY_CPU,
            "GPU" to MonitorPrefs.KEY_GPU,
            "RAM" to MonitorPrefs.KEY_RAM,
            "Temp" to MonitorPrefs.KEY_TEMP,
            "FPS" to MonitorPrefs.KEY_FPS
        )

        val switchesContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        toggleSpecs.chunked(3).forEachIndexed { rowIdx, rowItems ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (rowIdx > 0) topMargin = dp(6)
                }
            }

            rowItems.forEachIndexed { colIdx, (title, prefKey) ->
                val sw = SwitchCompat(this).apply {
                    text = title
                    textSize = 12f
                    setTextColor(Color.parseColor("#F8FAFC"))
                    isChecked = MonitorPrefs.isEnabled(this@MainActivity, prefKey, true)
                    setPadding(dp(8), dp(6), dp(8), dp(6))
                    background = boxBg("#172238", "#2B3B5A", 10)
                    layoutParams = LinearLayout.LayoutParams(
                        0,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        1f
                    ).apply {
                        if (colIdx < rowItems.lastIndex) rightMargin = dp(6)
                    }
                    setOnCheckedChangeListener { _, checked ->
                        MonitorPrefs.setEnabled(this@MainActivity, prefKey, checked)
                        renderMetrics()
                    }
                }
                row.addView(sw)
            }

            switchesContainer.addView(row)
        }

        panel.addView(switchesContainer)

        val swCompact = SwitchCompat(this).apply {
            text = "Chế độ rút gọn Overlay"
            textSize = 12f
            setTextColor(Color.parseColor("#F8FAFC"))
            isChecked = MonitorPrefs.isEnabled(this@MainActivity, MonitorPrefs.KEY_COMPACT_HUD, false)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = boxBg("#172238", "#38BDF8", 10)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8)
            }
            setOnCheckedChangeListener { _, checked ->
                MonitorPrefs.setEnabled(this@MainActivity, MonitorPrefs.KEY_COMPACT_HUD, checked)
                renderMetrics()
            }
        }
        panel.addView(swCompact)

        panel.addView(buildPollIntervalSection())
        panel.addView(buildShizukuSection())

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

    private fun buildPollIntervalSection(): LinearLayout {
        val section = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = boxBg("#0E1626", "#25344F", 12)
            setPadding(dp(10), dp
