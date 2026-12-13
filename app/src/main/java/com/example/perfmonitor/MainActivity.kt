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
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.example.perfmonitor.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var telemetryReader: HardwareTelemetryReader
    private lateinit var fpsSampler: FpsSampler
    private val uiHandler = Handler(Looper.getMainLooper())

    private var tvThermalDump: TextView? = null
    private var localFps = 0
    private var lastCpu = 0
    private var lastGpu: Int? = null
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
        attachThermalDumpView()

        telemetryReader = HardwareTelemetryReader(this)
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

    private fun attachThermalDumpView() {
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

        val dumpView = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(24, 16, 24, 24)
        }
        targetGroup.addView(dumpView)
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
        val fpsText = if (localFps > 0) "$localFps" else "--"
        val gpuText = if (lastGpu != null) "${lastGpu}%" else "N/A"
        val tempText = if (lastTemp != null) String.format("%.1f°C", lastTemp) else "N/A"

        binding.tvLiveMetrics.text =
            "FPS: $fpsText | CPU: ${lastCpu}% | GPU: $gpuText | CPU Temp: $tempText"

        if (lastSource.isNotEmpty()) {
            binding.tvSensorSource.text = "Nguồn dữ liệu: $lastSource"
        }

        if (lastZones.isNotEmpty()) {
            tvThermalDump?.text = lastZones
        }
    }
}
