package com.example.perfmonitor

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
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
import android.view.WindowManager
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

    private lateinit var telemetryReader: HardwareTelemetryReader
    private lateinit var fpsSampler: FpsSampler
    private val mainHandler = Handler(Looper.getMainLooper())

    private var currentFps: Int = 0

    private val pollRunnable = object : Runnable {
        override fun run() {
            val snap = telemetryReader.readSnapshot()
            updateHudViews(
                fps = currentFps,
                cpu = snap.cpuPercent,
                gpu = snap.gpuPercent,
                tempC = snap.cpuTempC
            )

            val broadcast = Intent(ACTION_TELEMETRY_UPDATE).apply {
                setPackage(packageName)
                putExtra(EXTRA_FPS, currentFps)
                putExtra(EXTRA_CPU, snap.cpuPercent)
                putExtra(EXTRA_GPU, snap.gpuPercent ?: -1)
                putExtra(EXTRA_TEMP, snap.cpuTempC ?: -1f)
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
            overlayView?.findViewById<TextView>(R.id.tvHudFps)?.text = "FPS: $sampledFps"
        }

        attachOverlayWindow()
        fpsSampler.start()
        isOverlayRunning = true
        mainHandler.post(pollRunnable)
    }

    private fun attachOverlayWindow() {
        val inflater = LayoutInflater.from(this)
        val view = inflater.inflate(R.layout.overlay_hud, null)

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

    private fun updateHudViews(fps: Int, cpu: Int, gpu: Int?, tempC: Float?) {
        val view = overlayView ?: return
        val tvFps = view.findViewById<TextView>(R.id.tvHudFps)
        val tvCpu = view.findViewById<TextView>(R.id.tvHudCpu)
        val tvGpu = view.findViewById<TextView>(R.id.tvHudGpu)
        val tvTemp = view.findViewById<TextView>(R.id.tvHudTemp)

        tvFps.text = if (fps > 0) "FPS: $fps" else "FPS: --"
        tvCpu.text = "CPU: $cpu%"
        tvGpu.text = if (gpu != null) "GPU: $gpu%" else "GPU: N/A"
        tvTemp.text = if (tempC != null) {
            String.format("TEMP: %.1f°C", tempC)
        } else {
            "TEMP: N/A"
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
            .setContentText("Đang đo FPS, CPU, GPU và nhiệt độ CPU")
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
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
