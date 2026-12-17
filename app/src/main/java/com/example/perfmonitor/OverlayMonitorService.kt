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

    private fun resolveActiveFps(fallbackFps: Int): Int {
        if (ShizukuShellBridge.hasPermission()) {
            val shizukuFps = ShizukuShellBridge.latestGameFps
            return if (shizukuFps != null && shizukuFps > 0f) {
                shizukuFps.roundToInt()
            } else {
                0
            }
        }
        return fallbackFps
    }

    private fun ensureShizukuSamplingStarted(intervalMs: Long) {
        if (ShizukuShellBridge.hasPermission()) {
            ShizukuShellBridge.startSamplingLoop(
                selfPackageName = packageName,
                periodMs = intervalMs
            )
        }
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
            val sourceLabel = if (hasShizukuFps) {
                "${snap.sourceSummary} + Shizuku SurfaceFlinger"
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

        val
