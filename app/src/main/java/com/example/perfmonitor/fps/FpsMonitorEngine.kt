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
    private val frameHistoryByPkg = HashMap<String, ArrayDeque<Long>>()
    private var lastSample: FpsSample? = null
    private var lastSampleElapsedMs: Long = 0L
    private val lastNewFrameElapsedMs = HashMap<String, Long>()

    suspend fun sampleFps(forceRefresh: Boolean = false): FpsSample? = mutex.withLock {
        val now = SystemClock.elapsedRealtime()
        val cached = lastSample
        if (!forceRefresh && cached != null && (now - lastSampleElapsedMs) < cacheTtlMs) {
            return@withLock cached
        }

        val pkg = withTimeoutOrNull(600L) { getForegroundPackage() }?.trim().orEmpty()
        if (pkg.isEmpty()) return@withLock cached

        // SurfaceFlinger sees every layer (OpenGL/Vulkan games included). gfxinfo only knows
        // HWUI-rendered UI frames, so it is used only when SurfaceFlinger yields nothing.
        val sfOutput = runShellSafe("dumpsys SurfaceFlinger --latency")
        val sfTimestamps = parseSurfaceFlingerLatencyTimestamps(sfOutput)

        val (timestamps, sourceName) = if (sfTimestamps.size >= 2) {
            sfTimestamps to "surfaceflinger"
        } else {
            val gfxOutput = runShellSafe("dumpsys gfxinfo $pkg framestats")
            parseGfxFramestatsTimestamps(gfxOutput) to "gfxinfo"
        }

        if (timestamps.size < 2) {
            return@withLock cached
        }

        val history = frameHistoryByPkg.getOrPut(pkg) { ArrayDeque(128) }
        val lastBefore = history.lastOrNull()
        appendUniqueSortedTimestamps(history, timestamps, maxKeep = 240)
        if (history.lastOrNull() != lastBefore) {
            lastNewFrameElapsedMs[pkg] = now
        }
        if (history.size < 2) {
            return@withLock cached
        }

        // No new presented frame for a while -> the app is really idle (0 FPS), not "last value".
        val idleForMs = now - (lastNewFrameElapsedMs[pkg] ?: now)
        if (idleForMs > 1500L) {
            val idle = FpsSample(0.0, 0.0, 0, sourceName, now)
            lastSample = idle
            lastSampleElapsedMs = now
            return@withLock idle
        }

        val computed = computeFpsFromHistory(history, sourceName, now) ?: return@withLock cached
        lastSample = computed
        lastSampleElapsedMs = now
        return@withLock computed
    }

    fun reset() {
        frameHistoryByPkg.clear()
        lastNewFrameElapsedMs.clear()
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

    private fun parseGfxFramestatsTimestamps(raw: String): List<Long> {
        if (raw.isBlank()) return emptyList()
        val result = ArrayList<Long>(64)
        raw.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty() || !trimmed[0].isDigit()) return@forEach
            val parts = trimmed.split(',', ' ', '\t').filter { it.isNotEmpty() }
            if (parts.size < 4) return@forEach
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
        val last = history.last()
        val windowNs = 1_000_000_000L
        var startIdx = history.size - 1
        while (startIdx > 0 && last - history[startIdx - 1] <= windowNs) startIdx--
        // Need at least 3 frames for a stable window; otherwise use the last two.
        if (history.size - startIdx < 3) startIdx = max(0, history.size - 3)
        val count = history.size - startIdx
        if (count < 2) return null

        val spanNs = last - history[startIdx]
        if (spanNs <= 0L) return null

        val jankThresholdNs = (vsyncBudgetMs * 1_500_000.0).toLong()   // > 1.5 vsync = a missed frame
        var jankCount = 0
        for (i in (startIdx + 1) until history.size) {
            if (history[i] - history[i - 1] > jankThresholdNs) jankCount++
        }

        val rawFps = (count - 1) * 1_000_000_000.0 / spanNs.toDouble()
        val clampedFps = max(0.0, min(480.0, rawFps))
        val avgFrameTimeMs = spanNs.toDouble() / (count - 1) / 1_000_000.0
        return FpsSample(
            fps = ((clampedFps * 10.0).toInt()) / 10.0,
            avgFrameTimeMs = ((avgFrameTimeMs * 100.0).toInt()) / 100.0,
            jankCount = jankCount,
            source = source,
            timestampMs = nowElapsedMs
        )
    }
}
