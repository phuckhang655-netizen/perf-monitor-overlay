package com.example.perfmonitor

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.HardwarePropertiesManager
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
                    if (parts.size >= 8) {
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
                        } else {
                            val totalDelta = total - prevTotalJiffies
                            val idleDelta = idleAll - prevIdleJiffies
                            prevTotalJiffies = total
                            prevIdleJiffies = idleAll

                            if (totalDelta > 40L && totalDelta >= idleDelta) {
                                val usage = (((totalDelta - idleDelta).toFloat() / totalDelta.toFloat()) * 100f)
                                    .roundToInt()
                                    .coerceIn(0, 100)
                                return usage to "CPU:/proc/stat"
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }

        val freqInfo = readCpuFrequencySummary()
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val procCount = am?.runningAppProcesses?.size ?: 1

        if (freqInfo != null) {
            val (avgRatio, peakMhz) = freqInfo
            // Kết hợp tỷ lệ xung nhịp và mức hoạt động tiến trình để tránh báo vống khi máy nhàn
            val combined = ((avgRatio * 45f) + (procCount.coerceAtMost(20) * 1.1f))
                .roundToInt()
                .coerceIn(2, 95)
            return combined to "CPU:Freq(${peakMhz}MHz)"
        }

        return (procCount * 3).coerceIn(4, 75) to "CPU:ProcEst"
    }

    private fun readCpuFrequencySummary(): Pair<Float, Int>? {
        val cpuRoot = File("/sys/devices/system/cpu")
        val cores = cpuRoot.listFiles { f ->
            f.isDirectory && f.name.matches(Regex("cpu\\d+"))
        } ?: return null

        var ratioSum = 0f
        var peakMhz = 0
        var count = 0

        for (core in cores) {
            val curFile = File(core, "cpufreq/scaling_cur_freq")
            val maxFile = File(core, "cpufreq/cpuinfo_max_freq")
            val maxAltFile = File(core, "cpufreq/scaling_max_freq")

            if (!curFile.canRead()) continue
            val maxNode = when {
                maxFile.canRead() -> maxFile
                maxAltFile.canRead() -> maxAltFile
                else -> null
            } ?: continue

            try {
                val curKhz = curFile.readText().trim().toFloat()
                val maxKhz = maxNode.readText().trim().toFloat()
                if (maxKhz > 0f && curKhz >= 0f) {
                    ratioSum += (curKhz / maxKhz).coerceIn(0f, 1f)
                    val curMhz = (curKhz / 1000f).roundToInt()
                    if (curMhz > peakMhz) peakMhz = curMhz
                    count++
                }
            } catch (_: Exception) {
            }
        }

        if (count == 0) return null
        return (ratioSum / count) to peakMhz
    }

    private fun readGpuUsagePercent(cpuPct: Int): Pair<Int?, String?> {
        val directPaths = listOf(
            "/sys/class/kgsl/kgsl-3d0/gpubusy",
            "/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage",
            "/sys/class/mali0/device/utilisation",
            "/sys/devices/platform/13000000.mali/utilisation",
            "/sys/devices/platform/13040000.mali/utilisation",
            "/proc/mali/utilization",
            "/proc/gpufreq/gpufreq_var_dump"
        )

        for (path in directPaths) {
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
                        val match = Regex("(\\d{1,3})").find(raw)
                        val pct = match?.groupValues?.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 100)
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
                    dir.name.contains("kgsl", ignoreCase = true) ||
                    dir.name.contains("mfg", ignoreCase = true)
                ) {
                    val curFile = File(dir, "cur_freq")
                    val maxFile = File(dir, "max_freq")
                    if (curFile.canRead() && maxFile.canRead()) {
                        try {
                            val cur = curFile.readText().trim().toFloat()
                            val max = maxFile.readText().trim().toFloat()
                            if (max > 0f) {
                                val pct = ((cur / max) * 100f).roundToInt().coerceIn(0, 100)
                                return pct to "GPU:${dir.name}"
                            }
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        }

        val est = (cpuPct * 0.2f).roundToInt().coerceIn(0, 75)
        return est to "GPU:Est"
    }

    private fun readCpuTemperatureC(): Pair<Float?, String> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                val hpm = context.getSystemService(Context.HARDWARE_PROPERTIES_SERVICE) as? HardwarePropertiesManager
                val temps = hpm?.getDeviceTemperatures(
                    HardwarePropertiesManager.DEVICE_TEMPERATURE_CPU,
                    HardwarePropertiesManager.TEMPERATURE_CURRENT
                )
                if (temps != null && temps.isNotEmpty()) {
                    val valid = temps.filter { it in 15f..120f }
                    if (valid.isNotEmpty()) {
                        return valid.maxOrNull()!! to "Temp:HPM_CPU"
                    }
                }
            } catch (_: Exception) {
            }
        }

        val thermalBase = File("/sys/class/thermal")
        val zoneDirs = thermalBase.listFiles { file ->
            file.isDirectory && file.name.startsWith("thermal_zone")
        }

        var bestScore = Int.MIN_VALUE
        var bestTemp: Float? = null
        var bestLabel = ""

        if (zoneDirs != null) {
            for (zone in zoneDirs) {
                val tempFile = File(zone, "temp")
                val typeFile = File(zone, "type")
                if (!tempFile.canRead()) continue

                try {
                    val rawVal = tempFile.readText().trim().toFloatOrNull() ?: continue
                    val tempC = if (rawVal > 200f) rawVal / 1000f else rawVal
                    if (tempC !in 15f..120f) continue

                    val typeName = if (typeFile.canRead()) typeFile.readText().trim() else zone.name
                    val lower = typeName.lowercase()

                    var score = 0
                    if (lower.contains("cpu") || lower.contains("soc") || lower.contains("ap_")) score += 60
                    if (lower.contains("mtk") || lower.contains("tsens") || lower.contains("core") || lower.contains("cluster")) score += 40
                    if (lower.contains("big") || lower.contains("little")) score += 30
                    if (lower.contains("gpu")) score -= 10
                    if (lower.contains("skin") || lower.contains("shell") || lower.contains("wifi") || lower.contains("pa")) score -= 30
                    if (lower.contains("batt") || lower.contains("chg") || lower.contains("usb")) score -= 100

                    // Cộng nhẹ theo nhiệt độ để ưu tiên cảm biến thực sự phản hồi nhiệt trên chip
                    val totalScore = score + tempC.roundToInt()
                    if (totalScore > bestScore) {
                        bestScore = totalScore
                        bestTemp = tempC
                        bestLabel = "Temp:$typeName"
                    }
                } catch (_: Exception) {
                }
            }
        }

        if (bestTemp != null && bestScore > -50) {
            return bestTemp to bestLabel
        }

        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val tenthsC = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
        if (tenthsC > 0) {
            return (tenthsC / 10f) to "Temp:BattFallback"
        }

        return null to "Temp:N/A"
    }
}
