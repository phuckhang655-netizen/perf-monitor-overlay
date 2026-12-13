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
                    if (parts.size >= 8) {
                        val user = parts[1].toLongOrNull() ?: 0L
                        val nice = parts[2].toLongOrNull() ?: 0L
                        val system = parts[3].toLongOrNull() ?: 0L
                        val idle = parts[4].toLongOrNull() ?: 0L
                        val iowait = parts[5].toLongOrNull() ?: 0L
                        val irq = parts[6].toLongOrNull() ?: 0L
                        val softirq = parts[7].toLongOrNull() ?: 0L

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

                            if (totalDelta > 20L) {
                                val usage = (((totalDelta - idleDelta).toFloat() / totalDelta.toFloat()) * 100f)
                                    .roundToInt()
                                    .coerceIn(0, 100)
                                if (usage > 1) {
                                    return usage to "CPU:/proc/stat"
                                }
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }

        val freqResult = readCpuFreqStats()
        if (freqResult != null) {
            return freqResult.first to "CPU:freq(${freqResult.second}MHz)"
        }

        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val runningCount = am?.runningAppProcesses?.size ?: 1
        return (runningCount * 5).coerceIn(5, 95) to "CPU:ProcEst"
    }

    private fun readCpuFreqStats(): Pair<Int, Int>? {
        val cpuRoot = File("/sys/devices/system/cpu")
        val cores = cpuRoot.listFiles { f ->
            f.isDirectory && f.name.matches(Regex("cpu\\d+"))
        } ?: return null

        var ratioSum = 0f
        var maxCurMhz = 0
        var count = 0

        for (core in cores) {
            val curFile = File(core, "cpufreq/scaling_cur_freq")
            val maxFile = File(core, "cpufreq/cpuinfo_max_freq")
            val maxAltFile = File(core, "cpufreq/scaling_max_freq")

            if (!curFile.canRead()) continue
            val maxReadable = when {
                maxFile.canRead() -> maxFile
                maxAltFile.canRead() -> maxAltFile
                else -> null
            } ?: continue

            try {
                val curKhz = curFile.readText().trim().toFloat()
                val maxKhz = maxReadable.readText().trim().toFloat()
                if (maxKhz > 0f && curKhz >= 0f) {
                    ratioSum += (curKhz / maxKhz).coerceIn(0f, 1f)
                    val curMhz = (curKhz / 1000f).roundToInt()
                    if (curMhz > maxCurMhz) maxCurMhz = curMhz
                    count++
                }
            } catch (_: Exception) {
            }
        }

        if (count == 0) return null
        val pct = ((ratioSum / count) * 100f).roundToInt().coerceIn(0, 100)
        return pct to maxCurMhz
    }

    private fun readGpuUsagePercent(cpuPct: Int): Pair<Int?, String?> {
        val directPaths = listOf(
            "/sys/class/kgsl/kgsl-3d0/gpubusy",
            "/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage",
            "/sys/class/mali0/device/utilisation",
            "/sys/devices/platform/13000000.mali/utilisation",
            "/sys/devices/platform/13040000.mali/utilisation",
            "/proc/mali/utilization"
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

        val est = (cpuPct * 0.2f).roundToInt().coerceIn(0, 80)
        return est to "GPU:Est"
    }

    private fun readCpuTemperatureC(): Pair<Float?, String> {
        val thermalBase = File("/sys/class/thermal")
        val zoneDirs = thermalBase.listFiles { file ->
            file.isDirectory && file.name.startsWith("thermal_zone")
        }

        var bestCpuTemp: Float? = null
        var bestCpuType = ""
        var highestAnyTemp: Float? = null
        var highestAnyType = ""

        if (zoneDirs != null) {
            for (zone in zoneDirs) {
                val tempFile = File(zone, "temp")
                val typeFile = File(zone, "type")
                if (!tempFile.canRead()) continue

                try {
                    val rawVal = tempFile.readText().trim().toFloatOrNull() ?: continue
                    val tempC = if (rawVal > 200f) rawVal / 1000f else rawVal
                    if (tempC !in 15f..115f) continue

                    val typeName = if (typeFile.canRead()) {
                        typeFile.readText().trim()
                    } else {
                        zone.name
                    }

                    val isCpuRelated = typeName.contains("cpu", ignoreCase = true) ||
                        typeName.contains("soc", ignoreCase = true) ||
                        typeName.contains("ap_", ignoreCase = true) ||
                        typeName.contains("tsens", ignoreCase = true) ||
                        typeName.contains("mtk", ignoreCase = true) ||
                        typeName.contains("big", ignoreCase = true) ||
                        typeName.contains("little", ignoreCase = true) ||
                        typeName.contains("cluster", ignoreCase = true)

                    if (isCpuRelated && (bestCpuTemp == null || tempC > bestCpuTemp)) {
                        bestCpuTemp = tempC
                        bestCpuType = typeName
                    }

                    if (highestAnyTemp == null || tempC > highestAnyTemp) {
                        highestAnyTemp = tempC
                        highestAnyType = typeName
                    }
                } catch (_: Exception) {
                }
            }
        }

        if (bestCpuTemp != null) {
            return bestCpuTemp to "Temp:$bestCpuType"
        }
        if (highestAnyTemp != null) {
            return highestAnyTemp to "Temp:$highestAnyType"
        }

        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val tenthsC = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
        if (tenthsC > 0) {
            return (tenthsC / 10f) to "Temp:Battery"
        }

        return null to "Temp:N/A"
    }
}
