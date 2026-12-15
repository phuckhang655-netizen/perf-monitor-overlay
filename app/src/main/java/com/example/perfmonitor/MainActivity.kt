package com.example.perfmonitor

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.example.perfmonitor.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_RAM = "extra_ram"
        const val EXTRA_RAM_USED_GB = "extra_ram_used_gb"
        const val EXTRA_RAM_TOTAL_GB = "extra_ram_total_gb"
        private const val REQ_POST_NOTIFICATIONS = 3001
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var telemetryReader: HardwareTelemetryReader
    private lateinit var fpsSampler: FpsSampler
    private val uiHandler = Handler(Looper.getMainLooper())

    private var rootScrollView: ScrollView? = null
    private var adbSectionView: LinearLayout? = null
    private var etPairPortInput: EditText? = null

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
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        rootScrollView = binding.root as? ScrollView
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

        handleIntentFocus(intent)
        renderMetrics()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntentFocus(intent)
    }

    private fun handleIntentFocus(intent: Intent?) {
        if (intent?.getBooleanExtra("focus_adb_pairing", false) == true) {
            adbSectionView?.post {
                rootScrollView?.smoothScrollTo(0, adbSectionView?.top ?: 0)
                etPairPortInput?.requestFocus()
            }
        }
    }

    private fun ensureNotificationPermissionAndShowHelper(portHint: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    REQ_POST_NOTIFICATIONS
                )
                return
            }
        }
        AdbPairingNotificationHelper.showPairingHelperNotification(this, portHint)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_POST_NOTIFICATIONS) {
            val portHint = etPairPortInput?.text?.toString()?.trim() ?: ""
            AdbPairingNotificationHelper.showPairingHelperNotification(this, portHint)
        }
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

        val adbSection = buildAdbWirelessSection()
        adbSectionView = adbSection
        panel.addView(adbSection)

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
                        if (AdbWirelessClient.isConnected) {
                            AdbWirelessClient.startSamplingLoop(packageName, ms)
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

    private fun buildAdbWirelessSection(): LinearLayout {
        val prefs = getSharedPreferences("perf_monitor_prefs", Context.MODE_PRIVATE)

        fun styledInput(
            hintText: String,
            savedText: String,
            maxLen: Int
        ): EditText {
            return EditText(this).apply {
                hint = hintText
                setText(savedText)
                setHintTextColor(Color.parseColor("#64748B"))
                setTextColor(Color.parseColor("#F8FAFC"))
                textSize = 12f
                gravity = Gravity.CENTER
                inputType = InputType.TYPE_CLASS_NUMBER
                filters = arrayOf(InputFilter.LengthFilter(maxLen))
                setPadding(dp(6), dp(8), dp(6), dp(8))
                background = boxBg("#162136", "#2A3B5C", 8)
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    1f
                )
            }
        }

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
            text = "ADB Không dây (FPS game thật)"
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
        }

        val tvAdbStatus = TextView(this).apply {
            textSize = 11f
            setPadding(0, dp(4), 0, dp(8))
            val savedDebugPort = prefs.getString("key_adb_debug_port", "") ?: ""
            if (AdbWirelessClient.isConnected && AdbWirelessClient.activeDebugPort != null) {
                text = "Trạng thái ADB: Đã kết nối 127.0.0.1:${AdbWirelessClient.activeDebugPort}"
                setTextColor(Color.parseColor("#34D399"))
            } else if (savedDebugPort.isNotEmpty()) {
                text = "Trạng thái ADB: Đã lưu cổng $savedDebugPort (chờ kết nối phiên)"
                setTextColor(Color.parseColor("#34D399"))
            } else {
                text = "Trạng thái ADB: Chưa kết nối (đang dùng UI FPS dự phòng)"
                setTextColor(Color.parseColor("#94A3B8"))
            }
        }

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val etPairPort = styledInput(
            hintText = "Pair Port",
            savedText = prefs.getString("key_adb_pair_port", "") ?: "",
            maxLen = 5
        ).apply {
            (layoutParams as LinearLayout.LayoutParams).rightMargin = dp(6)
        }
        etPairPortInput = etPairPort

        val etPairCode = styledInput(
            hintText = "Mã 6 số",
            savedText = "",
            maxLen = 6
        ).apply {
            (layoutParams as LinearLayout.LayoutParams).rightMargin = dp(6)
        }

        val etDebugPort = styledInput(
            hintText = "Debug Port",
            savedText = prefs.getString("key_adb_debug_port", "") ?: "",
            maxLen = 5
        )

        inputRow.addView(etPairPort)
        inputRow.addView(etPairCode)
        inputRow.addView(etDebugPort)

        val btnNotifHelper = Button(this).apply {
            text = "Thông báo ghép nối nhanh (kiểu Shizuku)"
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.parseColor("#38BDF8"))
            background = boxBg("#132036", "#2B4C7E", 8)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8)
            }
            setOnClickListener {
                val hintPort = etPairPort.text.toString().trim()
                prefs.edit().putString("key_adb_pair_port", hintPort).apply()
                ensureNotificationPermissionAndShowHelper(hintPort)
                tvAdbStatus.text = "Trạng thái ADB: Đã gửi thông báo ghép nối nhanh"
                tvAdbStatus.setTextColor(Color.parseColor("#38BDF8"))
            }
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8)
            }
        }

        val btnPair = Button(this).apply {
            text = "Ghép nối"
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
                val pairPortStr = etPairPort.text.toString().trim()
                val pairCode = etPairCode.text.toString().trim()
                val pairPort = pairPortStr.toIntOrNull()

                if (pairPort == null || pairCode.length != 6) {
                    tvAdbStatus.text = "Trạng thái ADB: Nhập đủ Pair Port và mã ghép nối 6 số"
                    tvAdbStatus.setTextColor(Color.parseColor("#F87171"))
                    return@setOnClickListener
                }

                prefs.edit().putString("key_adb_pair_port", pairPortStr).apply()
                tvAdbStatus.text = "Trạng thái ADB: Đang ghép nối tới cổng $pairPort..."
                tvAdbStatus.setTextColor(Color.parseColor("#FBBF24"))

                AdbWirelessClient.pairDevice(
                    context = this@MainActivity,
                    pairPort = pairPort,
                    pairCode = pairCode
                ) { ok, message ->
                    runOnUiThread {
                        tvAdbStatus.text = "Trạng thái ADB: $message"
                        tvAdbStatus.setTextColor(
                            Color.parseColor(if (ok) "#34D399" else "#F87171")
                        )
                    }
                }
            }
        }

        val btnConnect = Button(this).apply {
            text = "Kết nối"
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
                val debugPortStr = etDebugPort.text.toString().trim()
                val debugPort = debugPortStr.toIntOrNull()

                if (debugPort == null) {
                    tvAdbStatus.text = "Trạng thái ADB: Nhập Debug Port (Gỡ lỗi không dây)"
                    tvAdbStatus.setTextColor(Color.parseColor("#F87171"))
                    return@setOnClickListener
                }

                prefs.edit()
                    .putString("key_adb_debug_port", debugPortStr)
                    .putBoolean("key_adb_connected", true)
                    .apply()

                tvAdbStatus.text = "Trạng thái ADB: Đang kết nối 127.0.0.1:$debugPort..."
                tvAdbStatus.setTextColor(Color.parseColor("#FBBF24"))

                val intervalMs = MonitorPrefs.getPollIntervalMs(this@MainActivity)
                AdbWirelessClient.connectShell(
                    context = this@MainActivity,
                    debugPort = debugPort,
                    selfPackageName = packageName,
                    periodMs = intervalMs
                ) { ok, message ->
                    runOnUiThread {
                        tvAdbStatus.text = "Trạng thái ADB: $message"
                        tvAdbStatus.setTextColor(
                            Color.parseColor(if (ok) "#34D399" else "#F87171")
                        )
                    }
                }
            }
        }

        btnRow.addView(btnPair)
        btnRow.addView(btnConnect)

        section.addView(tvTitle)
        section.addView(tvAdbStatus)
        section.addView(inputRow)
        section.addView(btnNotifHelper)
        section.addView(btnRow)

        return section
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

        if (lastZones.isNotEmpty()) {
            tvThermalDump?.text = lastZones
        }
    }
}
