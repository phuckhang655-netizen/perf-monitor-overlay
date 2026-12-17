package com.example.perfmonitor

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import kotlin.math.abs
import kotlin.math.roundToInt

class OverlayMonitorService : Service() {

    companion object {
        const val CHANNEL_ID = "perf_monitor_overlay_channel"
        const val NOTIFICATION_ID = 1001
        const val ACTION_TELEMETRY_UPDATE = "com.example.perfmonitor.ACTION_TELEMETRY_UPDATE"
        const val EXTRA_FPS = "extra_fps"
        const val EXTRA_CPU = "extra_cpu"
        const val EXTRA_GPU = "extra_gpu"
        const val EXTRA_TEMP = "extra_temp"
        const val EXTRA_SOURCE = "extra_source"

        @Volatile
        var isOverlayRunning: Boolean = false
            private set
    }

    private lateinit var windowManager: WindowManager
    private var overlayView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var topPillBar: LinearLayout? = null
    private var gaugesRow: LinearLayout? = null
    private var hudGaugeCpu: CircularPercentView? = null
    private var hudGaugeGpu: CircularPercentView? = null
    private var hudGaugeRam: CircularPercentView? = null
    private var tvRamDetail: TextView? = null

    private lateinit var telemetryReader: HardwareTelemetryReader
    private lateinit var fpsSampler: FpsSampler
    private val mainHandler = Handler(Looper.getMainLooper())

    private var currentFps: Int = 0
    private var lastCpu: Int = 0
    private var lastGpu: Int? = null
    private var lastRam: Int = 0
    private var lastRamUsedGb: Float = 0f
    private var lastRamTotalGb: Float = 0f
    private var lastTempC: Float? = null

    /**
     * Only a real SurfaceFlinger measurement is shown. The Choreographer value (the overlay's own
     * refresh rate) is NOT the game's FPS, so it is never used as a fallback.
     */
    @Suppress("UNUSED_PARAMETER")
    private fun resolveActiveFps(ownRefreshFps: Int): Int {
        val real = ShizukuShellBridge.latestGameFps
        return if (ShizukuShellBridge.hasPermission() && real != null && real > 0f) {
            real.roundToInt()
        } else {
            0
        }
    }

    private fun ensureShizukuSamplingStarted(intervalMs: Long) {
        if (!ShizukuShellBridge.hasPermission()) return
        if (!ShizukuShellBridge.isDaemonRunning) {
            ShizukuShellBridge.runInBackground {
                ShizukuShellBridge.deployAndStartDaemon(this@OverlayMonitorService, intervalMs)
            }
        }
        ShizukuShellBridge.startSamplingLoop(
            selfPackageName = packageName,
            periodMs = intervalMs
        )
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            val intervalMs = MonitorPrefs.getPollIntervalMs(this@OverlayMonitorService)
            ensureShizukuSamplingStarted(intervalMs)

            val snap = telemetryReader.readSnapshot()
            lastCpu = snap.cpuPercent
            lastGpu = snap.gpuPercent
            lastRam = snap.ramPercent
            lastRamUsedGb = snap.ramUsedGb
            lastRamTotalGb = snap.ramTotalGb
            lastTempC = snap.cpuTempC

            val effectiveFps = resolveActiveFps(currentFps)
            currentFps = effectiveFps

            val hasShizukuFps = ShizukuShellBridge.hasPermission() &&
                (ShizukuShellBridge.latestGameFps ?: 0f) > 0f
            val modeLabel = if (ShizukuShellBridge.isDaemonRunning) "Daemon SF" else "Shizuku SF"
            val sourceLabel = if (hasShizukuFps) {
                "${snap.sourceSummary} + $modeLabel"
            } else {
                snap.sourceSummary
            }

            updateHudViews(
                fps = effectiveFps,
                cpu = lastCpu,
                gpu = lastGpu,
                ram = lastRam,
                ramUsedGb = lastRamUsedGb,
                ramTotalGb = lastRamTotalGb,
                tempC = lastTempC
            )

            val broadcast = Intent(ACTION_TELEMETRY_UPDATE).apply {
                setPackage(packageName)
                putExtra(EXTRA_FPS, effectiveFps)
                putExtra(EXTRA_CPU, lastCpu)
                putExtra(EXTRA_GPU, lastGpu ?: -1)
                putExtra(MainActivity.EXTRA_RAM, lastRam)
                putExtra(MainActivity.EXTRA_RAM_USED_GB, lastRamUsedGb)
                putExtra(MainActivity.EXTRA_RAM_TOTAL_GB, lastRamTotalGb)
                putExtra(EXTRA_TEMP, lastTempC ?: -1f)
                putExtra(EXTRA_SOURCE, sourceLabel)
            }
            sendBroadcast(broadcast)

            mainHandler.postDelayed(this, intervalMs)
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }

        ShizukuShellBridge.registerListeners()
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())

        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        telemetryReader = HardwareTelemetryReader(this)

        fpsSampler = FpsSampler { sampledFps ->
            val effectiveFps = resolveActiveFps(sampledFps)
            currentFps = effectiveFps
            val isCompact = MonitorPrefs.isEnabled(this, MonitorPrefs.KEY_COMPACT_HUD, false)
            val tvFps = overlayView?.findViewById<TextView>(R.id.tvHudFps)
            val showFps = MonitorPrefs.isEnabled(this, MonitorPrefs.KEY_FPS, true)
            tvFps?.visibility = if (showFps || isCompact) View.VISIBLE else View.GONE
            tvFps?.text = if (effectiveFps > 0) "$effectiveFps FPS" else "-- FPS"
            refreshTopBarVisibility()
        }

        attachOverlayWindow()
        ensureShizukuSamplingStarted(MonitorPrefs.getPollIntervalMs(this))
        fpsSampler.start()
        isOverlayRunning = true
        mainHandler.post(pollRunnable)
    }

    private fun dp(value: Float): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value,
            resources.displayMetrics
        ).toInt()
    }

    private fun cardBg(
        fillColor: Int = Color.parseColor("#DC0B111C"),
        strokeColor: Int = Color.parseColor("#26E2E8F0"),
        radiusDp: Float = 14f,
        strokeWidthDp: Float = 1f
    ): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fillColor)
            setStroke(dp(strokeWidthDp).coerceAtLeast(1), strokeColor)
        }
    }

    private fun stylePillBadge(tv: TextView?, textColorHex: String) {
        tv ?: return
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        tv.setTypeface(tv.typeface, Typeface.BOLD)
        tv.setTextColor(Color.parseColor(textColorHex))
        tv.setPadding(dp(8f), dp(4f), dp(8f), dp(4f))
        tv.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(999f).toFloat()
            setColor(Color.parseColor("#1AFFFFFF"))
        }
        val lp = (tv.layoutParams as? ViewGroup.MarginLayoutParams) ?: LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        lp.setMargins(0, 0, dp(6f), 0)
        tv.layoutParams = lp
    }

    private fun buildSleekHudLayout(inflatedView: View): View {
        val tvFps = inflatedView.findViewById<TextView>(R.id.tvHudFps)
        val tvCpu = inflatedView.findViewById<TextView>(R.id.tvHudCpu)
        val tvGpu = inflatedView.findViewById<TextView>(R.id.tvHudGpu)
        val tvTemp = inflatedView.findViewById<TextView>(R.id.tvHudTemp)

        listOf(tvFps, tvCpu, tvGpu, tvTemp).forEach { v ->
            (v?.parent as? ViewGroup)?.removeView(v)
        }

        tvCpu?.visibility = View.GONE
        tvGpu?.visibility = View.GONE

        stylePillBadge(tvFps, "#38BDF8")
        stylePillBadge(tvTemp, "#FBBF24")

        val rootCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg()
            setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        if (tvFps != null) topRow.addView(tvFps)
        if (tvTemp != null) topRow.addView(tvTemp)

        val gRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(6f), 0, 0)
        }

        val gCpu = CircularPercentView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(46f), dp(46f)).apply {
                setMargins(dp(3f), 0, dp(3f), 0)
            }
        }
        val gGpu = CircularPercentView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(46f), dp(46f)).apply {
                setMargins(dp(3f), 0, dp(3f), 0)
            }
        }
        val gRam = CircularPercentView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(46f), dp(46f)).apply {
                setMargins(dp(3f), 0, dp(3f), 0)
            }
        }

        gRow.addView(gCpu)
        gRow.addView(gGpu)
        gRow.addView(gRam)

        val ramSub = TextView(this).apply {
            textSize = 10f
            setTextColor(Color.parseColor("#94A3B8"))
            gravity = Gravity.CENTER
            setPadding(0, dp(3f), 0, 0)
        }

        rootCard.addView(topRow)
        rootCard.addView(gRow)
        rootCard.addView(ramSub)

        topPillBar = topRow
        gaugesRow = gRow
        hudGaugeCpu = gCpu
        hudGaugeGpu = gGpu
        hudGaugeRam = gRam
        tvRamDetail = ramSub

        return rootCard
    }

    private fun refreshTopBarVisibility() {
        val isCompact = MonitorPrefs.isEnabled(this, MonitorPrefs.KEY_COMPACT_HUD, false)
        val showFps = MonitorPrefs.isEnabled(this, MonitorPrefs.KEY_FPS, true)
        val showTemp = MonitorPrefs.isEnabled(this, MonitorPrefs.KEY_TEMP, true)
        topPillBar?.visibility = if (isCompact || showFps || showTemp) View.VISIBLE else View.GONE
    }

    private fun attachOverlayWindow() {
        val rawInflated = LayoutInflater.from(this).inflate(R.layout.overlay_hud, null)
        val view = buildSleekHudLayout(rawInflated)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12f)
            y = dp(72f)
        }

        val doubleTapDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDoubleTap(e: MotionEvent): Boolean {
                    val currentCompact = MonitorPrefs.isEnabled(
                        this@OverlayMonitorService,
                        MonitorPrefs.KEY_COMPACT_HUD,
                        false
                    )
                    val nextCompact = !currentCompact
                    MonitorPrefs.setEnabled(
                        this@OverlayMonitorService,
                        MonitorPrefs.KEY_COMPACT_HUD,
                        nextCompact
                    )
                    updateHudViews(
                        fps = currentFps,
                        cpu = lastCpu,
                        gpu = lastGpu,
                        ram = lastRam,
                        ramUsedGb = lastRamUsedGb,
                        ramTotalGb = lastRamTotalGb,
                        tempC = lastTempC
                    )
                    return true
                }
            }
        )

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var isDragging = false
        val touchSlop = dp(8f)

        view.setOnTouchListener { _, event ->
            doubleTapDetector.onTouchEvent(event)
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    isDragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (!isDragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        isDragging = true
                    }
                    if (isDragging) {
                        params.x = initialX + dx
                        params.y = initialY + dy
                        windowManager.updateViewLayout(view, params)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isDragging = false
                    true
                }
                else -> false
            }
        }

        windowManager.addView(view, params)
        overlayView = view
        layoutParams = params
    }

    private fun updateHudViews(
        fps: Int,
        cpu: Int,
        gpu: Int?,
        ram: Int,
        ramUsedGb: Float,
        ramTotalGb: Float,
        tempC: Float?
    ) {
        val view = overlayView ?: return
        val isCompact = MonitorPrefs.isEnabled(this, MonitorPrefs.KEY_COMPACT_HUD, false)
        val tvFps = view.findViewById<TextView>(R.id.tvHudFps)
        val tvTemp = view.findViewById<TextView>(R.id.tvHudTemp)

        val showFps = MonitorPrefs.isEnabled(this, MonitorPrefs.KEY_FPS, true)
        val showCpu = MonitorPrefs.isEnabled(this, MonitorPrefs.KEY_CPU, true)
        val showGpu = MonitorPrefs.isEnabled(this, MonitorPrefs.KEY_GPU, true)
        val showRam = MonitorPrefs.isEnabled(this, MonitorPrefs.KEY_RAM, true)
        val showTemp = MonitorPrefs.isEnabled(this, MonitorPrefs.KEY_TEMP, true)

        tvFps?.visibility = if (showFps || (isCompact && !showTemp)) View.VISIBLE else View.GONE
        tvTemp?.visibility = if (showTemp) View.VISIBLE else View.GONE
        refreshTopBarVisibility()

        val showGauges = !isCompact
        hudGaugeCpu?.visibility = if (showGauges && showCpu) View.VISIBLE else View.GONE
        hudGaugeGpu?.visibility = if (showGauges && showGpu) View.VISIBLE else View.GONE
        hudGaugeRam?.visibility = if (showGauges && showRam) View.VISIBLE else View.GONE
        gaugesRow?.visibility = if (showGauges && (showCpu || showGpu || showRam)) View.VISIBLE else View.GONE

        tvFps?.text = if (fps > 0) "$fps FPS" else "-- FPS"
        tvTemp?.text = if (tempC != null) {
            String.format("%.1f°C", tempC)
        } else {
            "--°C"
        }

        hudGaugeCpu?.setData(cpu, "#38BDF8", "CPU")
        hudGaugeGpu?.setData(gpu ?: 0, "#A78BFA", "GPU")
        hudGaugeRam?.setData(ram, "#34D399", "RAM")

        if (!isCompact && showRam && ramTotalGb > 0f) {
            tvRamDetail?.visibility = View.VISIBLE
            tvRamDetail?.text = "RAM ${String.format("%.1f", ramUsedGb)}/${String.format("%.1f", ramTotalGb)} GB"
        } else {
            tvRamDetail?.visibility = View.GONE
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.overlay_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Perf Monitor đang chạy")
            .setContentText("Đang đo FPS, CPU, GPU, RAM và nhiệt độ")
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        isOverlayRunning = false
        mainHandler.removeCallbacks(pollRunnable)
        fpsSampler.stop()
        ShizukuShellBridge.stopSamplingLoop()
        ShizukuShellBridge.runInBackground {
            ShizukuShellBridge.stopDaemon()
        }
        ShizukuShellBridge.unregisterListeners()
        overlayView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
        overlayView = null
        topPillBar = null
        gaugesRow = null
        hudGaugeCpu = null
        hudGaugeGpu = null
        hudGaugeRam = null
        tvRamDetail = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
