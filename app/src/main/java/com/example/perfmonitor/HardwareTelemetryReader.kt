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
    val ramPercent: Int,
    val ramUsedGb: Float,
    val ramTotalGb: Float,
    val cpuTempC: Float?,
    val sourceSummary: String,
    val readableZones: String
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

        val (ramPct, ramUsedGb, ramTotalGb) = readMemoryInfo()
        sources.add("RAM:${ramPct}%")

        val (tempC, tempSrc) = readCpuTemperatureC()
        sources.add(tempSrc)

        val zonesText = scanReadableThermalZones()

        return TelemetrySnapshot(
            cpuPercent = cpuPct,
            gpuPercent = gpuPct,
            ramPercent = ramPct,
            ramUsedGb = ramUsedGb,
            ramTotalGb = ramTotalGb,
            cpuTempC = tempC,
            sourceSummary = sources.joinToString(" • "),
            readableZones = zonesText
        )
    }

    fun scanReadableThermalZones(): String {
        val items = mutableListOf<String>()

        for (i in 0..64) {
            val zone = File("/sys/class/thermal/thermal_zone$i")
            val tempFile = File(zone, "temp")
            val typeFile = File(zone, "type")

            if (!tempFile.exists() || !tempFile.canRead()) continue

            try {
                val raw = tempFile.readText().trim().toFloatOrNull() ?: continue
                val tempC = if (raw > 200f) raw / 1000f else raw
                val typeName = if (typeFile.exists() && typeFile.canRead()) {
                    typeFile.readText().trim()
                } else {
                    "zone$i"
                }
                items.add("tz$i($typeName): ${String.format("%.1f", tempC)}°C")
            } catch (_: Exception) {
            }
        }

        return if (items.isEmpty()) {
            "Zones đọc được: 0 (SELinux chặn mọi thermal_zone0..64)"
        } else {
            "Zones đọc được (${items.size}): " + items.joinToString(" | ")
        }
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
        val gpuBusyPct = readSysfsGpuBusyPercent()
        if (gpuBusyPct != null) {
            return gpuBusyPct to "GPU:gpu_busy"
        }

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

    private fun readSysfsGpuBusyPercent(): Int? {
        val file = File("/sys/kernel/gpu/gpu_busy")
        if (!file.exists() || !file.canRead()) return null
        return try {
            val cleaned = file.readText().replace("%", "").trim()
            val value = cleaned.toFloatOrNull()?.toInt() ?: return null
            value.coerceIn(0, 100)
        } catch (_: Exception) {
            null
        }
    }

    private fun readSysfsGpuTmuTempC(): Float? {
        val file = File("/sys/kernel/gpu/gpu_tmu")
        if (!file.exists() || !file.canRead()) return null
        return try {
            val raw = file.readText().trim().toFloatOrNull() ?: return null
            val tempC = if (raw > 200f) raw / 1000f else raw
            if (tempC in 15f..120f) tempC else null
        } catch (_: Exception) {
            null
        }
    }

    private fun readCpuTemperatureC(): Pair<Float?, String> {
        val batteryTempC = readBatteryTempC()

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

        var bestNamedTemp: Float? = null
        var bestNamedLabel = ""
        var highestOtherTemp: Float? = null
        var highestOtherLabel = ""

        for (i in 0..64) {
            val zone = File("/sys/class/thermal/thermal_zone$i")
            val tempFile = File(zone, "temp")
            val typeFile = File(zone, "type")
            if (!tempFile.exists() || !tempFile.canRead()) continue

            try {
                val rawVal = tempFile.readText().trim().toFloatOrNull() ?: continue
                val tempC = if (rawVal > 200f) rawVal / 1000f else rawVal
                if (tempC !in 15f..120f) continue

                val typeName = if (typeFile.exists() && typeFile.canRead()) {
                    typeFile.readText().trim()
                } else {
                    "zone$i"
                }
                val lower = typeName.lowercase()

                if (lower.contains("batt") || lower.contains("chg") || lower.contains("usb")) {
                    continue
                }

                val matchesCpuKeyword = lower.contains("cpu") ||
                    lower.contains("soc") ||
                    lower.contains("ap_") ||
                    lower.contains("tsens") ||
                    lower.contains("mtk") ||
                    lower.contains("core") ||
                    lower.contains("cluster") ||
                    lower.contains("big") ||
                    lower.contains("little")

                if (matchesCpuKeyword) {
                    if (bestNamedTemp == null || tempC > bestNamedTemp) {
                        bestNamedTemp = tempC
                        bestNamedLabel = "Temp:$typeName"
                    }
                } else {
                    if (highestOtherTemp == null || tempC > highestOtherTemp) {
                        highestOtherTemp = tempC
                        highestOtherLabel = "Temp:tz$i($typeName)"
                    }
                }
            } catch (_: Exception) {
            }
        }

        if (bestNamedTemp != null) {
            return bestNamedTemp to bestNamedLabel
        }
        if (highestOtherTemp != null) {
            return highestOtherTemp to highestOtherLabel
        }

        val gpuTmuTempC = readSysfsGpuTmuTempC()
        if (gpuTmuTempC != null) {
            return gpuTmuTempC to "Temp:GPU_TMU"
        }

        if (batteryTempC != null) {
            return batteryTempC to "Temp:BattFallback"
        }

        return null to "Temp:N/A"
    }

    private fun readBatteryTempC(): Float? {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val tenthsC = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
        return if (tenthsC > 0) tenthsC / 10f else null
    }

    private fun readMemoryInfo(): Triple<Int, Float, Float> {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val info = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(info)

        val totalBytes = info.totalMem.takeIf { it > 0L } ?: 1L
        val availBytes = info.availMem.coerceIn(0L, totalBytes)
        val usedBytes = totalBytes - availBytes

        val pct = ((usedBytes.toDouble() / totalBytes.toDouble()) * 100.0)
            .roundToInt()
            .coerceIn(0, 100)

        val gbDivisor = 1024.0 * 1024.0 * 1024.0
        val usedGb = (usedBytes / gbDivisor).toFloat()
        val totalGb = (totalBytes / gbDivisor).toFloat()

        return Triple(pct, usedGb, totalGb)
    }
}
