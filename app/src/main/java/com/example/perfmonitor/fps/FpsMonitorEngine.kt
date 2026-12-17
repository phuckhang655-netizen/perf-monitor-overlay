package com.example.perfmonitor.fps

import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.max
import kotlin.math.min

data class FpsSample(
    val fps: Double,
    val avgFrameTimeMs: Double,
    val jankCount: Int,
    val source: String,
    val timestampMs: Long
)

class FpsMonitorEngine(
    private val runShell: suspend (String) -> String,
    private val getForegroundPackage: suspend () -> String?,
    private val cacheTtlMs: Long = 450L,
    private val commandTimeoutMs: Long = 1200L,
    private val vsyncBudgetMs: Double = 16.67
) {
    private val mutex = Mutex()

    // Lưu lịch sử frame timestamp (ns) theo từng package để tính cửa sổ trượt mượt mà
    private val frameHistoryByPkg = HashMap<String, ArrayDeque<Long>>()
    private var lastSample: FpsSample? = null
    private var lastSampleElapsedMs: Long = 0L

    suspend fun sampleFps(forceRefresh: Boolean = false): FpsSample? = mutex.withLock {
        val now = SystemClock.elapsedRealtime()
        val cached = lastSample
        if (!forceRefresh && cached != null && (now - lastSampleElapsedMs) < cacheTtlMs) {
            return@withLock cached
        }

        val pkg = withTimeoutOrNull(600L) { getForegroundPackage() }?.trim().orEmpty()
        if (pkg.isEmpty()) return@withLock cached

        // 1. Thử lấy từ gfxinfo framestats trước (nhanh, có cấu trúc rõ ràng)
        val gfxOutput = runShellSafe("dumpsys gfxinfo $pkg framestats")
        val gfxTimestamps = parseGfxFramestatsTimestamps(gfxOutput)

        val (timestamps, sourceName) = if (gfxTimestamps.size >= 2) {
            gfxTimestamps to "gfxinfo"
        } else {
            // 2. Fallback sang SurfaceFlinger --latency nếu gfxinfo không đủ dữ liệu
            val sfOutput = runShellSafe("dumpsys SurfaceFlinger --latency")
            parseSurfaceFlingerLatencyTimestamps(sfOutput) to "surfaceflinger"
        }

        if (timestamps.size < 2) {
            return@withLock cached
        }

        val history = frameHistoryByPkg.getOrPut(pkg) { ArrayDeque(128) }
        appendUniqueSortedTimestamps(history, timestamps, maxKeep = 90)

        if (history.size < 2) {
            return@withLock cached
        }

        val computed = computeFpsFromHistory(history, sourceName, now) ?: return@withLock cached
        lastSample = computed
        lastSampleElapsedMs = now
        return@withLock computed
    }

    fun reset() {
        frameHistoryByPkg.clear()
        lastSample = null
        lastSampleElapsedMs = 0L
    }

    private suspend fun runShellSafe(cmd: String): String {
        return withContext(Dispatchers.IO) {
            withTimeoutOrNull(commandTimeoutMs) {
                try {
                    runShell(cmd)
                } catch (_: Exception) {
                    ""
                }
            }.orEmpty()
        }
    }

    /**
     * Trích xuất mốc thời gian khung hình (ns) từ output `dumpsys gfxinfo <pkg> framestats`.
     * Các dòng dữ liệu frame gồm nhiều cột số nguyên (ns); ưu tiên lấy cột mốc hoàn thành/hiển thị hợp lệ.
     */
    private fun parseGfxFramestatsTimestamps(raw: String): List<Long> {
        if (raw.isBlank()) return emptyList()
        val result = ArrayList<Long>(64)

        raw.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty() || !trimmed[0].isDigit()) return@forEach

            val parts = trimmed.split(',', ' ', '\t').filter { it.isNotEmpty() }
            if (parts.size < 4) return@forEach

            // Tìm các giá trị timestamp lớn (ns thường > 1_000_000_000)
            var bestTs = 0L
            for (token in parts) {
                val v = token.toLongOrNull() ?: continue
                if (v > 1_000_000_000L && v != Long.MAX_VALUE) {
                    bestTs = max(bestTs, v)
                }
            }
            if (bestTs > 0L) {
                result.add(bestTs)
            }
        }
        return result
    }

    /**
     * Trích xuất chuỗi timestamp (ns) từ `dumpsys SurfaceFlinger --latency`.
     * Dòng đầu thường là refresh period (ns), các dòng sau có 3 cột timestamp (ns).
     */
    private fun parseSurfaceFlingerLatencyTimestamps(raw: String): List<Long> {
        if (raw.isBlank()) return emptyList()
        val result = ArrayList<Long>(64)

        raw.lineSequence().forEach { line ->
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size < 3) return@forEach

            val t0 = parts[0].toLongOrNull() ?: return@forEach
            val t1 = parts[1].toLongOrNull() ?: return@forEach
            val t2 = parts[2].toLongOrNull() ?: return@forEach

            val candidate = when {
                t1 > 0L && t1 != Long.MAX_VALUE -> t1
                t2 > 0L && t2 != Long.MAX_VALUE -> t2
                t0 > 0L && t0 != Long.MAX_VALUE -> t0
                else -> 0L
            }
            if (candidate > 0L) {
                result.add(candidate)
            }
        }
        return result
    }

    private fun appendUniqueSortedTimestamps(
        target: ArrayDeque<Long>,
        incoming: List<Long>,
        maxKeep: Int
    ) {
        val sortedNew = incoming.distinct().sorted()
        for (ts in sortedNew) {
            val last = target.lastOrNull()
            if (last == null || ts > last) {
                target.addLast(ts)
                while (target.size > maxKeep) {
                    target.removeFirst()
                }
            }
        }
    }

    private fun computeFpsFromHistory(
        history: ArrayDeque<Long>,
        source: String,
        nowElapsedMs: Long
    ): FpsSample? {
        val windowSize = min(history.size, 60)
        if (windowSize < 2) return null

        val startIdx = history.size - windowSize
        var sumDeltaNs = 0L
        var validDeltas = 0
        var jankCount = 0
        val jankThresholdNs = (vsyncBudgetMs * 1_000_000.0).toLong()

        var prev = history[startIdx]
        for (i in (startIdx + 1) until history.size) {
            val curr = history[i]
            val deltaNs = curr - prev
            prev = curr

            // Bỏ qua delta bất thường (ví dụ tạm dừng quá lâu > 2 giây hoặc nhảy lùi)
            if (deltaNs in 1_000_000L..2_000_000_000L) {
                sumDeltaNs += deltaNs
                validDeltas++
                if (deltaNs > jankThresholdNs) {
                    jankCount++
                }
            }
        }

        if (validDeltas == 0 || sumDeltaNs <= 0L) return null

        val avgDeltaNs = sumDeltaNs.toDouble() / validDeltas.toDouble()
        val avgFrameTimeMs = avgDeltaNs / 1_000_000.0
        val rawFps = 1_000_000_000.0 / avgDeltaNs
        // Giới hạn biên hợp lý để tránh nhiễu đột biến
        val clampedFps = max(1.0, min(240.0, rawFps))
        val roundedFps = ((clampedFps * 10.0).toInt()) / 10.0

        return FpsSample(
            fps = roundedFps,
            avgFrameTimeMs = ((avgFrameTimeMs * 100.0).toInt()) / 100.0,
            jankCount = jankCount,
            source = source,
            timestampMs = nowElapsedMs
        )
    }
}
