package com.example.perfmonitor

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat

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

    private var hudGaugeCpu: CircularPercentView? = null
    private var hudGaugeGpu: CircularPercentView? = null
    private var hudGaugeRam: CircularPercentView? = null
    private var tvHudRam: TextView? = null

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

    private val pollRunnable = object : Runnable {
        override fun run() {
            val snap = telemetryReader.readSnapshot()
            lastCpu = snap.cpuPercent
            lastGpu = snap.gpuPercent
            lastRam = snap.ramPercent
            lastRamUsedGb = snap.ramUsedGb
            lastRamTotalGb = snap.ramTotalGb
            lastTempC = snap.cpuTempC

            updateHudViews(
                fps = currentFps,
                cpu = lastCpu,
                gpu = lastGpu,
                ram = lastRam,
                ramUsedGb = lastRamUsedGb,
                ramTotalGb = lastRamTotalGb,
                tempC = lastTempC
            )

            val broadcast = Intent(ACTION_TELEMETRY_UPDATE).apply {
                setPackage(packageName)
                putExtra(EXTRA_FPS, currentFps)
                putExtra(EXTRA_CPU, lastCpu)
                putExtra(EXTRA_GPU, lastGpu ?: -1)
                putExtra(MainActivity.EXTRA_RAM, lastRam)
                putExtra(MainActivity.EXTRA_RAM_USED_GB, lastRamUsedGb)
                putExtra(MainActivity.EXTRA_RAM_TOTAL_GB, lastRamTotalGb)
                putExtra(EXTRA_TEMP, lastTempC ?: -1f)
                putExtra(EXTRA_SOURCE, snap.sourceSummary)
            }
            sendBroadcast(broadcast)

            mainHandler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }

        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())

        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        telemetryReader = HardwareTelemetryReader(this)

        fpsSampler = FpsSampler { sampledFps ->
            currentFps = sampledFps
            val tvFps = overlayView?.findViewById<TextView>(R.id.tvHudFps)
            val showFps = MonitorPrefs.isEnabled(this, MonitorPrefs.KEY_FPS, true)
            tvFps?.visibility = if (showFps) View.VISIBLE else View.GONE
            tvFps?.text = if (sampledFps > 0) "FPS: $sampledFps" else "FPS: --"
        }

        attachOverlayWindow()
        fpsSampler.start()
        isOverlayRunning = true
        mainHandler.post(pollRunnable)
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }

    private fun enhanceOverlayWithRamAndGauges(rootView: View) {
        val container = rootView as? ViewGroup ?: return

        val gaugesRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(4))
        }

        val gCpu = CircularPercentView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                setMargins(dp(3), 0, dp(3), 0)
            }
        }
        val gGpu = CircularPercentView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                setMargins(dp(3), 0, dp(3), 0)
            }
        }
        val gRam = CircularPercentView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                setMargins(dp(3), 0, dp(3), 0)
            }
        }

        gaugesRow.addView(gCpu)
        gaugesRow.addView(gGpu)
        gaugesRow.addView(gRam)

        val ramLabel = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.parseColor("#34D399"))
            text = "RAM: --"
        }

        container.addView(gaugesRow)
        container.addView(ramLabel)

        hudGaugeCpu = gCpu
        hudGaugeGpu = gGpu
        hudGaugeRam = gRam
        tvHudRam = ramLabel
    }

    private fun attachOverlayWindow() {
        val inflater = LayoutInflater.from(this)
        val view = inflater.inflate(R.layout.overlay_hud, null)
        enhanceOverlayWithRamAndGauges(view)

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
            x = 24
            y = 140
        }

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f

        view.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = initialX + (event.rawX - initialTouchX).toInt()
                    params.y = initialY + (event.rawY - initialTouchY).toInt()
                    windowManager.updateViewLayout(view, params)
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
        val tvFps = view.findViewById<TextView>(R.id.tvHudFps)
        val tvCpu = view.findViewById<TextView>(R.id.tvHudCpu)
        val tvGpu = view.findViewById<TextView>(R.id.tvHudGpu)
        val tvTemp = view.findViewById<TextView>(R.id.tvHudTemp)

        val showFps = MonitorPrefs.isEnabled(this, MonitorPrefs.KEY_FPS, true)
        val showCpu = MonitorPrefs.isEnabled(this, MonitorPrefs.KEY_CPU, true)
        val showGpu = MonitorPrefs.isEnabled(this, MonitorPrefs.KEY_GPU, true)
        val showRam = MonitorPrefs.isEnabled(this, MonitorPrefs.KEY_RAM, true)
        val showTemp = MonitorPrefs.isEnabled(this, MonitorPrefs.KEY_TEMP, true)

        tvFps.visibility = if (showFps) View.VISIBLE else View.GONE
        tvCpu.visibility = if (showCpu) View.VISIBLE else View.GONE
        tvGpu.visibility = if (showGpu) View.VISIBLE else View.GONE
        tvTemp.visibility = if (showTemp) View.VISIBLE else View.GONE
        tvHudRam?.visibility = if (showRam) View.VISIBLE else View.GONE

        hudGaugeCpu?.visibility = if (showCpu) View.VISIBLE else View.GONE
        hudGaugeGpu?.visibility = if (showGpu) View.VISIBLE else View.GONE
        hudGaugeRam?.visibility = if (showRam) View.VISIBLE else View.GONE

        tvFps.text = if (fps > 0) "FPS: $fps" else "FPS: --"
        tvCpu.text = "CPU: $cpu%"
        tvGpu.text = if (gpu != null) "GPU: $gpu%" else "GPU: N/A"
        tvHudRam?.text = if (ramTotalGb > 0f) {
            "RAM: $ram% (${String.format("%.1f", ramUsedGb)}/${String.format("%.1f", ramTotalGb)}G)"
        } else {
            "RAM: $ram%"
        }
        tvTemp.text = if (tempC != null) {
            String.format("TEMP: %.1f°C", tempC)
        } else {
            "TEMP: N/A"
        }

        hudGaugeCpu?.setData(cpu, "#38BDF8", "CPU")
        hudGaugeGpu?.setData(gpu ?: 0, "#A78BFA", "GPU")
        hudGaugeRam?.setData(ram, "#34D399", "RAM")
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
        overlayView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
        overlayView = null
        hudGaugeCpu = null
        hudGaugeGpu = null
        hudGaugeRam = null
        tvHudRam = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
