package com.example.perfmonitor

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Choreographer
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var telemetryReader: HardwareTelemetryReader
    private val handler = Handler(Looper.getMainLooper())

    private var tvPermissionStatus: TextView? = null
    private var tvLiveStats: TextView? = null
    private var tvSourceSummary: TextView? = null
    private var tvThermalDump: TextView? = null
    private var btnRequestPermission: Button? = null
    private var btnToggleOverlay: Button? = null

    private var frameCount = 0
    private var lastFpsTimeNs = 0L
    private var currentFps = 0

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (lastFpsTimeNs == 0L) {
                lastFpsTimeNs = frameTimeNanos
            }
            frameCount++
            val elapsedNs = frameTimeNanos - lastFpsTimeNs
            if (elapsedNs >= 500_000_000L) {
                currentFps = ((frameCount * 1_000_000_000.0) / elapsedNs).toInt().coerceIn(1, 240)
                frameCount = 0
                lastFpsTimeNs = frameTimeNanos
            }
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            refreshUi()
            handler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        telemetryReader = HardwareTelemetryReader(this)
        bindOrBuildViews()

        btnRequestPermission?.setOnClickListener {
            openOverlayPermissionSettings()
        }

        btnToggleOverlay?.setOnClickListener {
            if (!canDrawOverlays()) {
                openOverlayPermissionSettings()
                return@setOnClickListener
            }
            val serviceIntent = Intent(this, OverlayService::class.java)
            if (isOverlayRunning()) {
                serviceIntent.action = "STOP"
                stopService(serviceIntent)
            } else {
                serviceIntent.action = "START"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(serviceIntent)
                } else {
                    startService(serviceIntent)
                }
            }
            refreshUi()
        }
    }

    override fun onResume() {
        super.onResume()
        lastFpsTimeNs = 0L
        frameCount = 0
        Choreographer.getInstance().postFrameCallback(frameCallback)
        handler.removeCallbacks(pollRunnable)
        handler.post(pollRunnable)
    }

    override fun onPause() {
        super.onPause()
        Choreographer.getInstance().removeFrameCallback(frameCallback)
        handler.removeCallbacks(pollRunnable)
    }

    private fun bindOrBuildViews() {
        val layoutResId = resources.getIdentifier("activity_main", "layout", packageName)
        if (layoutResId != 0) {
            setContentView(layoutResId)
            tvPermissionStatus = findViewById(idByName("tvPermissionStatus"))
            tvLiveStats = findViewById(idByName("tvLiveStats"))
            tvSourceSummary = findViewById(idByName("tvSourceSummary"))
            btnRequestPermission = findViewById(idByName("btnRequestPermission"))
            btnToggleOverlay = findViewById(idByName("btnToggleOverlay"))
            tvThermalDump = findViewById(idByName("tvThermalDump"))

            if (tvThermalDump == null) {
                val rootGroup = findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as? ViewGroup
                val extraTv = TextView(this).apply {
                    textSize = 12f
                    setTextColor(Color.parseColor("#B0BEC5"))
                    setPadding(24, 16, 24, 24)
                }
                rootGroup?.addView(extraTv)
                tvThermalDump = extraTv
            }
            return
        }

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0F172A"))
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 48, 36, 48)
        }

        val permTv = TextView(this).apply {
            textSize = 15f
            setTextColor(Color.WHITE)
        }
        val permBtn = Button(this).apply {
            text = "Cấp quyền hiển thị trên ứng dụng khác"
        }
        val toggleBtn = Button(this).apply {
            text = "Bật Overlay"
        }
        val liveTv = TextView(this).apply {
            textSize = 16f
            setTextColor(Color.parseColor("#38BDF8"))
            setPadding(0, 24, 0, 8)
        }
        val srcTv = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, 0, 0, 16)
        }
        val dumpTv = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
        }

        container.addView(permTv)
        container.addView(permBtn)
        container.addView(toggleBtn)
        container.addView(liveTv)
        container.addView(srcTv)
        container.addView(dumpTv)
        scroll.addView(container)
        setContentView(scroll)

        tvPermissionStatus = permTv
        btnRequestPermission = permBtn
        btnToggleOverlay = toggleBtn
        tvLiveStats = liveTv
        tvSourceSummary = srcTv
        tvThermalDump = dumpTv
    }

    private fun idByName(name: String): Int = resources.getIdentifier(name, "id", packageName)

    private fun canDrawOverlays(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)
    }

    private fun openOverlayPermissionSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }
    }

    private fun isOverlayRunning(): Boolean {
        return try {
            OverlayService::class.java.getDeclaredField("isRunning").getBoolean(null)
        } catch (_: Exception) {
            false
        }
    }

    private fun refreshUi() {
        val granted = canDrawOverlays()
        tvPermissionStatus?.text = if (granted) {
            "Trạng thái quyền Overlay: Đã cấp quyền"
        } else {
            "Trạng thái quyền Overlay: Chưa cấp quyền"
        }

        btnToggleOverlay?.text = if (isOverlayRunning()) "Tắt Overlay" else "Bật Overlay"

        val snap = telemetryReader.readSnapshot()
        val tempStr = snap.cpuTempC?.let {
            String.format(Locale.getDefault(), "%.1f°C", it)
        } ?: "N/A"
        val gpuStr = snap.gpuPercent?.let { "$it%" } ?: "N/A"

        tvLiveStats?.text = "FPS: $currentFps | CPU: ${snap.cpuPercent}% | GPU: $gpuStr | CPU Temp: $tempStr"
        tvSourceSummary?.text = "Nguồn dữ liệu: ${snap.sourceSummary}"
        tvThermalDump?.text = snap.readableZones
    }
}
