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
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import com.example.perfmonitor.databinding.ActivityMainBinding
import com.example.perfmonitor.fps.SfDebugHelper
import java.util.Locale

class MainActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_RAM = "extra_ram"
        const val EXTRA_RAM_USED_GB = "extra_ram_used_gb"
        const val EXTRA_RAM_TOTAL_GB = "extra_ram_total_gb"
        private const val DEBUG_SHELL_COMMAND =
            "dumpsys SurfaceFlinger --list | grep -v 'perfmonitor' | tail -n 15"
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

    private var isShowingSfDump = false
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
        if (!OverlayMonitorService.isOverlayRunning) {
            ShizukuShellBridge.runInBackground {
                ShizukuShellBridge.stopDaemon()
            }
        }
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

        val dumpScrollView = ScrollView(this).apply {
            background = boxBg("#0B1220", "#1E293B", 10)
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            isVerticalScrollBarEnabled = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(210)
            ).apply {
                setMargins(dp(12), dp(8), dp(12), dp(20))
            }
        }

        val dumpView = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.parseColor("#CBD5E1"))
            // Not selectable on purpose: a focusable TextView that is re-written every poll makes the
            // outer ScrollView jump back to it. Long-press copies the log instead.
            isFocusable = false
            isFocusableInTouchMode = false
            setOnLongClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("perf-monitor log", text))
                android.widget.Toast.makeText(this@MainActivity, "Đã sao chép log", android.widget.Toast.LENGTH_SHORT).show()
                true
            }
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        dumpScrollView.addView(dumpView)

        targetGroup.addView(panel)
        targetGroup.addView(dumpScrollView)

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
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(10)
            }
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val tvTitle = TextView(this).apply {
            text = "Độ trễ cập nhật (8 mốc)"
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val tvCurrent = TextView(this).apply {
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
        }

        header.addView(tvTitle)
        header.addView(tvCurrent)
        section.addView(header)

        val buttons = mutableMapOf<Long, TextView>()
        fun refreshSelection(selectedMs: Long) {
            tvCurrent.text = "${selectedMs} ms"
            buttons.forEach { (ms, btn) ->
                val selected = ms == selectedMs
                btn.setTextColor(
                    if (selected) Color.parseColor("#06101D") else Color.parseColor("#CBD5E1")
                )
                btn.setTypeface(btn.typeface, if (selected) Typeface.BOLD else Typeface.NORMAL)
                btn.background = if (selected) {
                    boxBg("#38BDF8", "#7DD3FC", 8)
                } else {
                    boxBg("#162136", "#2A3B5C", 8)
                }
            }
        }

        MonitorPrefs.POLL_INTERVAL_OPTIONS_MS.chunked(4).forEachIndexed { rowIdx, chunk ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(if (rowIdx == 0) 8 else 6)
                }
            }
            chunk.forEachIndexed { colIdx, ms ->
                val btn = TextView(this).apply {
                    text = "${ms}ms"
                    textSize = 12f
                    gravity = Gravity.CENTER
                    setPadding(0, dp(7), 0, dp(7))
                    layoutParams = LinearLayout.LayoutParams(
                        0,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        1f
                    ).apply {
                        if (colIdx < chunk.lastIndex) rightMargin = dp(6)
                    }
                    setOnClickListener {
                        MonitorPrefs.setPollIntervalMs(this@MainActivity, ms)
                        refreshSelection(ms)
                        if (ShizukuShellBridge.hasPermission()) {
                            ShizukuShellBridge.runInBackground {
                                ShizukuShellBridge.deployAndStartDaemon(this@MainActivity, ms)
                            }
                            ShizukuShellBridge.startSamplingLoop(
                                selfPackageName = packageName,
                                periodMs = ms
                            ) { fps ->
                                if (fps != null && fps > 0f) {
                                    localFps = fps.toInt()
                                    renderMetrics()
                                }
                                refreshShizukuStatus()
                            }
                        }
                        uiHandler.removeCallbacks(localPollRunnable)
                        uiHandler.post(localPollRunnable)
                    }
                }
                buttons[ms] = btn
                row.addView(btn)
            }
            section.addView(row)
        }

        refreshSelection(MonitorPrefs.getPollIntervalMs(this))
        return section
    }

    private fun buildShizukuSection(): LinearLayout {
        val section = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = boxBg("#0E1626", "#25344F", 12)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(10)
            }
        }

        val tvTitle = TextView(this).apply {
            text = "Shizuku + Daemon FPS"
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
        }

        val tvStatus = TextView(this).apply {
            text = "Trạng thái Shizuku: đang kiểm tra..."
            textSize = 11f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(4), 0, dp(8))
        }
        tvShizukuStatus = tvStatus

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val btnRequestPerm = Button(this).apply {
            text = "Xin quyền Shizuku"
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.parseColor("#F8FAFC"))
            background = boxBg("#172238", "#38BDF8", 8)
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f
            ).apply {
                rightMargin = dp(6)
            }
            setOnClickListener {
                tvStatus.text = "Trạng thái Shizuku: đang kiểm tra/xin quyền..."
                tvStatus.setTextColor(Color.parseColor("#FBBF24"))
                ShizukuShellBridge.requestPermissionIfNeeded { granted, message ->
                    tvStatus.text = "Trạng thái Shizuku: $message"
                    tvStatus.setTextColor(
                        Color.parseColor(if (granted) "#34D399" else "#F87171")
                    )
                    if (granted) {
                        startShizukuFpsLoop()
                    }
                    refreshShizukuStatus()
                }
            }
        }

        val btnToggleLoop = Button(this).apply {
            text = "Bắt đầu đo FPS"
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.parseColor("#06101D"))
            background = boxBg("#38BDF8", "#7DD3FC", 8)
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f
            )
            setOnClickListener {
                if (!ShizukuShellBridge.hasPermission()) {
                    ShizukuShellBridge.requestPermissionIfNeeded { granted, message ->
                        tvStatus.text = "Trạng thái Shizuku: $message"
                        tvStatus.setTextColor(
                            Color.parseColor(if (granted) "#34D399" else "#F87171")
                        )
                        if (granted) {
                            startShizukuFpsLoop()
                        }
                        refreshShizukuStatus()
                    }
                    return@setOnClickListener
                }
                startShizukuFpsLoop()
            }
        }
        btnToggleShizukuSampling = btnToggleLoop

        val btnRunCmd = Button(this).apply {
            text = "Chạy lệnh SF"
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.parseColor("#E2E8F0"))
            background = boxBg("#172238", "#475569", 8)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8)
            }
            setOnClickListener {
                isShowingSfDump = true
                tvThermalDump?.text = "Đang chạy lệnh: $DEBUG_SHELL_COMMAND ..."
                ShizukuShellBridge.runInBackground {
                    val output = SfDebugHelper.runSafeSfCommand(
                        rawCommand = DEBUG_SHELL_COMMAND,
                        maxLines = 25,
                        maxCharsPerLine = 220
                    )
                    runOnUiThread {
                        tvThermalDump?.text = output
                    }
                }
            }
        }

        val btnDiag = Button(this).apply {
            text = "Chẩn đoán FPS (bấm rồi mở game 6 giây)"
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.parseColor("#E2E8F0"))
            background = boxBg("#172238", "#475569", 8)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8)
            }
            setOnClickListener {
                isShowingSfDump = true
                tvThermalDump?.text = "Hãy chuyển sang game NGAY. Sẽ chẩn đoán sau 6 giây, rồi quay lại app này để xem (nhấn giữ ô log để sao chép)."
                Thread {
                    Thread.sleep(6000L)
                    val report = ShizukuShellBridge.diagnoseFps()
                    runOnUiThread { tvThermalDump?.text = report }
                }.start()
            }
        }

        btnRow.addView(btnRequestPerm)
        btnRow.addView(btnToggleLoop)
        section.addView(tvTitle)
        section.addView(tvStatus)
        section.addView(btnRow)
        section.addView(btnRunCmd)
        section.addView(btnDiag)
        return section
    }

    private fun startShizukuFpsLoop() {
        val intervalMs = MonitorPrefs.getPollIntervalMs(this)
        ShizukuShellBridge.runInBackground {
            ShizukuShellBridge.deployAndStartDaemon(this@MainActivity, intervalMs)
        }
        ShizukuShellBridge.startSamplingLoop(
            selfPackageName = packageName,
            periodMs = intervalMs
        ) { fps ->
            if (fps != null && fps > 0f) {
                localFps = fps.toInt()
                renderMetrics()
            }
            refreshShizukuStatus()
        }
        refreshShizukuStatus()
    }

    private fun refreshShizukuStatus() {
        val tvStatus = tvShizukuStatus ?: return
        val ready = ShizukuShellBridge.isServiceReady()
        val granted = ShizukuShellBridge.hasPermission()
        val fps = ShizukuShellBridge.latestGameFps
        val err = ShizukuShellBridge.lastShellError
        val daemonTag = if (ShizukuShellBridge.isDaemonRunning) "Daemon" else "SF trực tiếp"

        when {
            !ready -> {
                tvStatus.text = "Trạng thái Shizuku: Dịch vụ chưa chạy (mở app Shizuku để bật)"
                tvStatus.setTextColor(Color.parseColor("#F87171"))
            }
            !granted -> {
                tvStatus.text = "Trạng thái Shizuku: Đã kết nối dịch vụ, chưa cấp quyền"
                tvStatus.setTextColor(Color.parseColor("#FBBF24"))
            }
            err != null && fps == null -> {
                tvStatus.text = "Trạng thái Shizuku: Đã cấp quyền ($err)"
                tvStatus.setTextColor(Color.parseColor("#FBBF24"))
            }
            fps != null && fps > 0f -> {
                val formatted = String.format(Locale.US, "%.1f", fps)
                tvStatus.text = "Trạng thái Shizuku: $daemonTag • $formatted FPS"
                tvStatus.setTextColor(Color.parseColor("#34D399"))
            }
            else -> {
                tvStatus.text = "Trạng thái Shizuku: Đã cấp quyền ($daemonTag) • đang lấy mẫu..."
                tvStatus.setTextColor(Color.parseColor("#38BDF8"))
            }
        }

        btnToggleShizukuSampling?.text = if (ready && granted) {
            "Đo lại FPS"
        } else {
            "Bắt đầu đo FPS"
        }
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
        refreshShizukuStatus()
    }

    private fun renderMetrics() {
        val isCompact = MonitorPrefs.isEnabled(this, MonitorPrefs.KEY_COMPACT_HUD, false)
        val showCpu = MonitorPrefs.isEnabled(this, MonitorPrefs.KEY_CPU, true)
        val showGpu = MonitorPrefs.isEnabled(this, MonitorPrefs.KEY_GPU, true)
        val showRam = MonitorPrefs.isEnabled(this, MonitorPrefs.KEY_RAM, true)
        val showTemp = MonitorPrefs.isEnabled(this, MonitorPrefs.KEY_TEMP, true)
        val showFps = MonitorPrefs.isEnabled(this, MonitorPrefs.KEY_FPS, true)

        val showGauges = !isCompact
        gaugeCpu?.visibility = if (showGauges && showCpu) View.VISIBLE else View.GONE
        gaugeGpu?.visibility = if (showGauges && showGpu) View.VISIBLE else View.GONE
        gaugeRam?.visibility = if (showGauges && showRam) View.VISIBLE else View.GONE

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
        if (!isShowingSfDump && lastZones.isNotEmpty()) {
            tvThermalDump?.text = lastZones
        }
    }
}
