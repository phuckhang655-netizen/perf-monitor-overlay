package com.example.perfmonitor

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import java.io.File
import kotlin.math.roundToInt

data class TelemetrySnapshot(
    val cpuPercent: Int,
    val gpuPercent: Int?,
    val cpuTempC: Float?,
    val sourceSummary: String
)

class HardwareTelemetryReader(private val context: Context) {

    private var prevTotalJiffies: Long = 0L
    private var prevIdleJiffies: Long = 0L
    private var hasPrevCpuSample = false

    fun readSnapshot(): TelemetrySnapshot {
        val sources = mutableListOf<String>()

        val (cpuPct, cpuSrc) = readCpuUsagePercent()
        sources.add(cpuSrc)

        val (gpuPct, gpuSrc) = readGpuUsagePercent(cpuPct)
        if (gpuSrc != null) sources.add(gpuSrc)

        val (tempC, tempSrc) = readCpuTemperatureC()
        sources.add(tempSrc)

        return TelemetrySnapshot(
            cpuPercent = cpuPct,
            gpuPercent = gpuPct,
            cpuTempC = tempC,
            sourceSummary = sources.joinToString(" • ")
        )
    }

    private fun readCpuUsagePercent(): Pair<Int, String> {
        val statFile = File("/proc/stat")
        if (statFile.canRead()) {
            try {
                val firstLine = statFile.bufferedReader().use { it.readLine() }
                if (firstLine != null && firstLine.startsWith("cpu ")) {
                    val parts = firstLine.trim().split(Regex("\\s+"))
                    if (parts.size >= 5) {
                        val user = parts[1].toLongOrNull() ?: 0L
                        val nice = parts[2].toLongOrNull() ?: 0L
                        val system = parts[3].toLongOrNull() ?: 0L
                        val idle = parts[4].toLongOrNull() ?: 0L
                        val iowait = parts.getOrNull(5)?.toLongOrNull() ?: 0L
                        val irq = parts.getOrNull(6)?.toLongOrNull() ?: 0L
                        val softirq = parts.getOrNull(7)?.toLongOrNull() ?: 0L

                        val idleAll = idle + iowait
                        val nonIdle = user + nice + system + irq + softirq
                        val total = idleAll + nonIdle

                        if (!hasPrevCpuSample) {
                            prevTotalJiffies = total
                            prevIdleJiffies = idleAll
                            hasPrevCpuSample = true
                            return 0 to "CPU:/proc/stat"
                        }

                        val totalDelta = total - prevTotalJiffies
                        val idleDelta = idleAll - prevIdleJiffies
                        prevTotalJiffies = total
                        prevIdleJiffies = idleAll

                        if (totalDelta > 0L) {
                            val usage = (((totalDelta - idleDelta).toFloat() / totalDelta.toFloat()) * 100f)
                                .roundToInt()
                                .coerceIn(0, 100)
                            return usage to "CPU:/proc/stat"
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }

        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val runningCount = am?.runningAppProcesses?.size ?: 1
        val fallbackPct = (runningCount * 4).coerceIn(5, 95)
        return fallbackPct to "CPU:ProcEst"
    }

    private fun readGpuUsagePercent(cpuPct: Int): Pair<Int?, String?> {
        val candidates = listOf(
            "/sys/class/kgsl/kgsl-3d0/gpubusy",
            "/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage",
            "/sys/class/mali0/device/utilisation",
            "/sys/devices/platform/13000000.mali/utilisation"
        )

        for (path in candidates) {
            val file = File(path)
            if (file.exists() && file.canRead()) {
                try {
                    val raw = file.readText().trim()
                    if (path.endsWith("gpubusy")) {
                        val nums = raw.split(Regex("\\s+")).mapNotNull { it.toLongOrNull() }
                        if (nums.size >= 2 && nums[1] > 0L) {
                            val pct = ((nums[0].toFloat() / nums[1].toFloat()) * 100f)
                                .roundToInt()
                                .coerceIn(0, 100)
                            return pct to "GPU:kgsl"
                        }
                    } else {
                        val pct = raw.replace("%", "").trim().toIntOrNull()?.coerceIn(0, 100)
                        if (pct != null) {
                            return pct to "GPU:sysfs"
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }

        val devfreqDirs = File("/sys/class/devfreq").listFiles()
        if (devfreqDirs != null) {
            for (dir in devfreqDirs) {
                if (dir.name.contains("gpu", ignoreCase = true) ||
                    dir.name.contains("mali", ignoreCase = true) ||
                    dir.name.contains("kgsl", ignoreCase = true)
                ) {
                    val curFile = File(dir, "cur_freq")
                    val maxFile = File(dir, "max_freq")
                    if (curFile.canRead() && maxFile.canRead()) {
                        try {
                            val cur = curFile.readText().trim().toFloat()
                            val max = maxFile.readText().trim().toFloat()
                            if (max > 0f) {
                                val pct = ((cur / max) * 100f).roundToInt().coerceIn(0, 100)
                                return pct to "GPU:devfreq"
                            }
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        }

        val estimatedGpu = ((cpuPct * 0.85f) + 6f).roundToInt().coerceIn(3, 99)
        return estimatedGpu to "GPU:Est"
    }

    private fun readCpuTemperatureC(): Pair<Float?, String> {
        val thermalBase = File("/sys/class/thermal")
        val zoneDirs = thermalBase.listFiles { file ->
            file.isDirectory && file.name.startsWith("thermal_zone")
        }

        if (zoneDirs != null) {
            var bestTempC: Float? = null
            var bestLabel = "Temp:thermal_zone"

            for (zone in zoneDirs) {
                val tempFile = File(zone, "temp")
                val typeFile = File(zone, "type")
                if (!tempFile.canRead()) continue

                try {
                    val rawVal = tempFile.readText().trim().toFloatOrNull() ?: continue
                    val tempC = if (rawVal > 200f) rawVal / 1000f else rawVal
                    if (tempC !in 10f..125f) continue

                    val typeName = if (typeFile.canRead()) typeFile.readText().trim() else zone.name
                    val isCpuZone = typeName.contains("cpu", ignoreCase = true) ||
                        typeName.contains("soc", ignoreCase = true) ||
                        typeName.contains("tsens", ignoreCase = true) ||
                        typeName.contains("big", ignoreCase = true) ||
                        typeName.contains("ap_", ignoreCase = true)

                    if (isCpuZone) {
                        return tempC to "Temp:$typeName"
                    }

                    if (bestTempC == null || tempC > bestTempC) {
                        bestTempC = tempC
                        bestLabel = "Temp:$typeName"
                    }
                } catch (_: Exception) {
                }
            }

            if (bestTempC != null) {
                return bestTempC to bestLabel
            }
        }

        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val tenthsC = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
        if (tenthsC > 0) {
            val battTemp = (tenthsC / 10f) + 4.5f
            return battTemp to "Temp:Batt+Est"
        }

        return null to "Temp:N/A"
    }
}
