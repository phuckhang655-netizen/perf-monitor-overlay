package com.example.perfmonitor

import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import com.example.perfmonitor.fps.FpsMonitorEngine
import com.example.perfmonitor.fps.FpsSample
import kotlinx.coroutines.runBlocking
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

data class DaemonFpsState(
    val timestampMs: Long,
    val pkg: String,
    val layer: String,
    val fps: Double,
    val status: String = ""
)

object ShizukuShellBridge {

    const val SHIZUKU_PERMISSION_REQUEST_CODE = 1001
    private const val DAEMON_BIN_PATH = "/data/local/tmp/perf_daemon"
    private const val DAEMON_STATE_PATH = "/data/local/tmp/perf_fps.txt"

    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var pollTask: ScheduledFuture<*>? = null
    private var permissionCallback: ((Boolean) -> Unit)? = null

    @Volatile
    var latestGameFps: Float? = null
        private set

    @Volatile
    var latestSample: FpsSample? = null
        private set

    @Volatile
    var lastShellError: String? = null
        private set

    @Volatile
    var isDaemonRunning: Boolean = false
        private set

    @Volatile
    var daemonNote: String = ""
        private set

    @Volatile
    private var latencyLayer: String? = null

    @Volatile
    private var latencyPkg: String? = null

    @Volatile
    private var latencyProbeMs: Long = 0L

    @Volatile
    private var cachedForegroundPkg: String? = null

    @Volatile
    private var lastPkgCheckMs: Long = 0L

    @Volatile
    private var cachedTargetLayer: String? = null

    @Volatile
    private var cachedLayerForPkg: String? = null

    @Volatile
    private var lastLayerCheckMs: Long = 0L

    private val fpsEngine = FpsMonitorEngine(
        runShell = { cmd ->
            if (cmd == "dumpsys SurfaceFlinger --latency") {
                val pkg = resolveForegroundPackage()
                (if (pkg != null) bestLatencyOutput(pkg) else null).orEmpty()
            } else {
                executeShellCommand(cmd).orEmpty()
            }
        },
        getForegroundPackage = { resolveForegroundPackage() },
        cacheTtlMs = 450L,
        commandTimeoutMs = 4000L,
        vsyncBudgetMs = 16.67
    )

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        lastShellError = null
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        stopSamplingLoop()
        fpsEngine.reset()
        cachedTargetLayer = null
        cachedLayerForPkg = null
        isDaemonRunning = false
        lastShellError = "Dịch vụ Shizuku đã dừng"
    }

    private val requestPermissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == SHIZUKU_PERMISSION_REQUEST_CODE) {
                val granted = grantResult == PackageManager.PERMISSION_GRANTED
                permissionCallback?.invoke(granted)
                permissionCallback = null
            }
        }

    fun registerListeners() {
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addRequestPermissionResultListener(requestPermissionResultListener)
    }

    fun unregisterListeners() {
        Shizuku.removeBinderReceivedListener(binderReceivedListener)
        Shizuku.removeBinderDeadListener(binderDeadListener)
        Shizuku.removeRequestPermissionResultListener(requestPermissionResultListener)
    }

    fun isServiceReady(): Boolean {
        return try {
            Shizuku.pingBinder()
        } catch (_: Exception) {
            false
        }
    }

    fun hasPermission(): Boolean {
        if (!isServiceReady()) return false
        return try {
            if (Shizuku.isPreV11()) {
                false
            } else {
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            }
        } catch (_: Exception) {
            false
        }
    }

    fun requestPermissionIfNeeded(onResult: (Boolean, String) -> Unit) {
        if (!isServiceReady()) {
            onResult(false, "Shizuku chưa chạy. Hãy mở app Shizuku và khởi động dịch vụ.")
            return
        }
        if (hasPermission()) {
            onResult(true, "Đã được cấp quyền Shizuku")
            return
        }
        if (Shizuku.shouldShowRequestPermissionRationale()) {
            onResult(false, "Bạn đã từ chối quyền Shizuku trước đó. Hãy cấp lại trong app Shizuku.")
            return
        }
        permissionCallback = { granted ->
            mainHandler.post {
                if (granted) {
                    onResult(true, "Đã cấp quyền Shizuku thành công")
                } else {
                    onResult(false, "Quyền Shizuku bị từ chối")
                }
            }
        }
        try {
            Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
        } catch (e: Exception) {
            permissionCallback = null
            onResult(false, "Lỗi xin quyền Shizuku: ${e.message ?: "không xác định"}")
        }
    }

    fun deployAndStartDaemon(context: Context, periodMs: Long = 500L): Boolean {
        if (!hasPermission()) return false
        val nativeDir = context.applicationInfo.nativeLibraryDir
        val srcBin = "$nativeDir/libperf_daemon.so"
        val safePeriod = periodMs.coerceIn(250L, 5000L)

        val cmd = """
            if [ -f "$srcBin" ]; then
                cp "$srcBin" "$DAEMON_BIN_PATH" && chmod 0755 "$DAEMON_BIN_PATH"
            else
                echo "NO_LIB"
            fi
            if [ -x "$DAEMON_BIN_PATH" ]; then
                "$DAEMON_BIN_PATH" stop >/dev/null 2>&1 || true
                "$DAEMON_BIN_PATH" start $safePeriod >/dev/null 2>&1 || true
                sleep 0.5
                if "$DAEMON_BIN_PATH" status >/dev/null 2>&1; then echo "DAEMON_OK"; else echo "DAEMON_FAIL"; fi
            else
                echo "DAEMON_MISSING"
            fi
        """.trimIndent()

        val out = executeShellCommand(cmd)?.trim().orEmpty()
        val ok = out.contains("DAEMON_OK")
        daemonNote = out.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(",")
        isDaemonRunning = ok
        if (!ok) {
            lastShellError = null
        }
        return ok
    }

    fun stopDaemon(): Boolean {
        if (!hasPermission()) return false
        val cmd = """
            if [ -x "$DAEMON_BIN_PATH" ]; then
                "$DAEMON_BIN_PATH" stop >/dev/null 2>&1 || true
            fi
        """.trimIndent()
        val ok = executeShellCommand(cmd) != null
        isDaemonRunning = false
        return ok
    }

    /**
     * Reads the state file written by perf_daemon. Returns null when the data is missing,
     * stale (daemon dead / game closed) or the daemon could not measure anything (fps < 0).
     * fps == 0.0 means "layer is idle", which is a real measurement.
     */
    fun readDaemonState(): DaemonFpsState? {
        if (!hasPermission()) return null
        val raw = executeShellCommand("cat \"$DAEMON_STATE_PATH\" 2>/dev/null") ?: return null
        if (raw.isBlank()) return null

        var tsMs = 0L
        var periodMs = 500L
        var pkg = ""
        var layer = ""
        var status = ""
        var fps = -1.0

        raw.lineSequence().forEach { line ->
            val idx = line.indexOf('=')
            if (idx <= 0) return@forEach
            val k = line.substring(0, idx).trim()
            val v = line.substring(idx + 1).trim()
            when (k) {
                "ts_ms" -> tsMs = v.toLongOrNull() ?: 0L
                "period_ms" -> periodMs = v.toLongOrNull() ?: 500L
                "pkg" -> pkg = v
                "layer" -> layer = v
                "status" -> status = v
                "fps" -> fps = v.toDoubleOrNull() ?: -1.0
            }
        }

        if (fps < 0.0 || fps.isNaN() || fps.isInfinite() || fps > 480.0) return null

        val maxAgeMs = maxOf(3000L, periodMs * 3 + 1500L)
        if (tsMs <= 0L || System.currentTimeMillis() - tsMs > maxAgeMs) return null

        return DaemonFpsState(
            timestampMs = tsMs,
            pkg = pkg,
            layer = layer,
            fps = fps,
            status = status
        )
    }

    fun executeShellCommand(command: String): String? {
        if (!hasPermission()) {
            lastShellError = "Chưa có quyền Shizuku hoặc dịch vụ chưa sẵn sàng"
            return null
        }
        return try {
            val newProcessMethod = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            )
            newProcessMethod.isAccessible = true
            val process = newProcessMethod.invoke(
                null,
                arrayOf("sh", "-c", command),
                null,
                null
            ) as Process

            val output = StringBuilder()
            BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    output.append(line).append('\n')
                }
            }
            val errText = BufferedReader(InputStreamReader(process.errorStream)).use { it.readText() }.trim()
            val exitCode = process.waitFor()
            if (exitCode != 0 && output.isEmpty()) {
                lastShellError = "Shell exit=$exitCode: ${errText.ifEmpty { "lỗi không rõ" }}"
                return null
            }
            if (output.isEmpty() && errText.isNotEmpty()) {
                lastShellError = errText
                return errText
            }
            lastShellError = null
            output.toString()
        } catch (e: Exception) {
            lastShellError = e.message ?: "Lỗi chạy lệnh qua Shizuku"
            null
        }
    }

    fun runDebugCommand(command: String, maxLines: Int = 20): String {
        if (!hasPermission()) {
            return "Chưa có quyền Shizuku hoặc dịch vụ chưa bật"
        }
        val raw = executeShellCommand(command)
            ?: return "Lỗi thực thi: ${lastShellError ?: "không rõ"}"
        if (raw.isBlank()) {
            return "Lệnh chạy xong nhưng trả về rỗng"
        }
        return raw.lineSequence()
            .map { it.trimEnd() }
            .filter { it.isNotBlank() }
            .take(maxLines)
            .joinToString("\n")
    }

    private fun resolveForegroundPackage(selfPackageName: String = "com.example.perfmonitor"): String? {
        val now = System.currentTimeMillis()
        val cached = cachedForegroundPkg
        if (cached != null && (now - lastPkgCheckMs) < 1200L) {
            return cached
        }
        val pkgRegex = Regex("([a-zA-Z0-9_]+(\\.[a-zA-Z0-9_]+)+)/")
        fun scan(cmd: String): List<String> {
            val dump = executeShellCommand(cmd) ?: return emptyList()
            return pkgRegex.findAll(dump)
                .map { it.groupValues[1] }
                .filter { it != selfPackageName && it != "com.android.systemui" }
                .toList()
        }
        var matches = scan("dumpsys window windows | grep -E 'mCurrentFocus|mFocusedApp'")
        if (matches.isEmpty()) {
            matches = scan("dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity'")
        }
        val detected = matches.lastOrNull() ?: matches.firstOrNull() ?: cached
        if (detected != null) {
            cachedForegroundPkg = detected
            lastPkgCheckMs = now
        }
        return detected
    }

    /** Layer name exactly as `dumpsys SurfaceFlinger --latency` expects it (keeps the "#id" suffix). */
    private fun extractCleanLayerName(rawLine: String): String {
        var t = rawLine.trim()
        if (t.startsWith("RequestedLayerState{")) {
            t = t.removePrefix("RequestedLayerState{").removeSuffix("}")
        }
        val m = Regex("#\\d+(?=\\s|$)").find(t)
        if (m != null) return t.substring(0, m.range.last + 1).trim()
        return t.substringBefore(" parentId=").trim()
    }

    private fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    private fun lastPresentTimestamp(out: String): Long {
        var best = 0L
        out.lineSequence().drop(1).forEach { line ->
            val p = line.trim().split(Regex("\\s+"))
            if (p.size >= 3) {
                val t = p[1].toLongOrNull()
                if (t != null && t > 0L && t != Long.MAX_VALUE && t > best) best = t
            }
        }
        return best
    }

    /**
     * `--latency` output of the layer of [pkg] that is actually presenting frames. Games draw on a
     * SurfaceView/BLAST layer, not on the window layer, so every candidate is probed.
     */
    private fun bestLatencyOutput(pkg: String): String? {
        val now = System.currentTimeMillis()
        val cached = latencyLayer
        if (cached != null && latencyPkg == pkg && now - latencyProbeMs < 5000L) {
            val out = executeShellCommand("dumpsys SurfaceFlinger --latency " + shellQuote(cached))
            if (out != null && lastPresentTimestamp(out) > 0L) return out
        }

        val listOut = executeShellCommand("dumpsys SurfaceFlinger --list") ?: return null
        val names = listOut.lineSequence()
            .map { extractCleanLayerName(it) }
            .filter {
                it.isNotEmpty() && it.contains(pkg) && !it.contains("perfmonitor") &&
                    !it.contains("transition-leash") && !it.contains("animation-leash") &&
                    !it.contains("ActivityRecordInputSink")
            }
            .toList()
        val isSurface = { n: String -> n.contains("SurfaceView") || n.contains("BLAST") }
        val ordered = (names.filter(isSurface).reversed() + names.filterNot(isSurface).reversed())
            .distinct().take(5)

        var bestOut: String? = null
        var bestTs = -1L
        var bestName: String? = null
        for (name in ordered) {
            for (variant in listOf(name, name.replace(Regex("#\\d+$"), "")).distinct()) {
                val out = executeShellCommand("dumpsys SurfaceFlinger --latency " + shellQuote(variant)) ?: continue
                val last = lastPresentTimestamp(out)
                if (last > bestTs) {
                    bestTs = last
                    bestOut = out
                    bestName = variant
                }
                if (last > 0L) break
            }
        }
        latencyLayer = bestName
        latencyPkg = pkg
        latencyProbeMs = now
        return bestOut
    }

    /** Human-readable report used by the "Chẩn đoán FPS" button (run while the game is in front). */
    fun diagnoseFps(): String {
        fun sh(cmd: String, maxLines: Int = 8, maxChars: Int = 200): String {
            val out = executeShellCommand(cmd)?.trim().orEmpty()
            if (out.isEmpty()) return "(rỗng)"
            return out.lineSequence().take(maxLines).joinToString("\n") { it.take(maxChars) }
        }
        val sb = StringBuilder()
        sb.appendLine("== máy ==")
        sb.appendLine(sh("getprop ro.product.model; getprop ro.build.version.release; getprop ro.build.version.sdk", 3))
        sb.appendLine("== focus (window) ==")
        sb.appendLine(sh("dumpsys window windows | grep -E 'mCurrentFocus|mFocusedApp'", 4))
        sb.appendLine("== focus (activity) ==")
        sb.appendLine(sh("dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity'", 4))
        cachedForegroundPkg = null
        lastPkgCheckMs = 0L
        val pkg = resolveForegroundPackage()
        sb.appendLine("== pkg phát hiện: ${pkg ?: "(không)"} ==")
        if (pkg != null) {
            val layers = executeShellCommand("dumpsys SurfaceFlinger --list").orEmpty().lineSequence()
                .map { extractCleanLayerName(it) }
                .filter { it.contains(pkg) }
                .take(8)
                .toList()
            sb.appendLine("== layer của pkg (${layers.size}) ==")
            layers.forEach { name ->
                sb.appendLine(name.take(160))
                sb.appendLine(sh("dumpsys SurfaceFlinger --latency " + shellQuote(name), 4, 90).prependIndent("   "))
            }
            sb.appendLine("== timestats ==")
            sb.appendLine(sh("dumpsys SurfaceFlinger --timestats -enable >/dev/null 2>&1; dumpsys SurfaceFlinger --timestats -dump | grep -A6 " + shellQuote(pkg), 14, 110))
        }
        sb.appendLine("== daemon (${if (isDaemonRunning) "chạy" else "không chạy"}; note=$daemonNote) ==")
        sb.appendLine(sh("ls -l $DAEMON_BIN_PATH; cat $DAEMON_STATE_PATH; $DAEMON_BIN_PATH status", 12))
        return sb.toString()
    }

    private fun resolveTargetLayer(pkg: String): String? {
        val now = System.currentTimeMillis()
        val cached = cachedTargetLayer
        if (cached != null && cachedLayerForPkg == pkg && (now - lastLayerCheckMs) < 1200L) {
            return cached
        }

        val listOut = executeShellCommand("dumpsys SurfaceFlinger --list") ?: return cached
        val cleanLayers = listOut.lineSequence()
            .map { extractCleanLayerName(it) }
            .filter { it.isNotEmpty() }
            .toList()
        if (cleanLayers.isEmpty()) return cached

        val pkgLayers = cleanLayers.filter { name ->
            name.contains(pkg, ignoreCase = true) && !name.contains("perfmonitor", ignoreCase = true)
        }
        val matchedPkg = pkgLayers.lastOrNull { it.contains("SurfaceView") || it.contains("BLAST") }
            ?: pkgLayers.lastOrNull()

        val selected = matchedPkg ?: cleanLayers.lastOrNull { name ->
            !name.contains("StatusBar", ignoreCase = true) &&
                !name.contains("NavigationBar", ignoreCase = true) &&
                !name.contains("perfmonitor", ignoreCase = true) &&
                !name.contains("WallpaperWindowToken", ignoreCase = true) &&
                !name.contains("InputMethod", ignoreCase = true) &&
                name.contains("/")
        }

        if (selected != null) {
            cachedTargetLayer = selected
            cachedLayerForPkg = pkg
            lastLayerCheckMs = now
        }
        return selected ?: cached
    }

    fun startSamplingLoop(
        selfPackageName: String = "com.example.perfmonitor",
        periodMs: Long = 1000L,
        onFpsUpdated: ((Float?) -> Unit)? = null
    ) {
        stopSamplingLoop()
        val safePeriod = periodMs.coerceAtLeast(650L)
        pollTask = scheduler.scheduleWithFixedDelay({
            if (!hasPermission()) return@scheduleWithFixedDelay
            val fps = sampleSurfaceFlingerFps(selfPackageName)
            if (onFpsUpdated != null) {
                mainHandler.post { onFpsUpdated(fps) }
            }
        }, 0L, safePeriod, TimeUnit.MILLISECONDS)
    }

    fun stopSamplingLoop() {
        pollTask?.cancel(false)
        pollTask = null
    }

    fun sampleSurfaceFlingerFps(
        selfPackageName: String = "com.example.perfmonitor",
        executeShell: ((String) -> String?)? = null
    ): Float? {
        if (!hasPermission()) {
            clearLatest()
            return null
        }
        return try {
            val daemonState = readDaemonState()
            if (daemonState != null) {
                val roundedFps = ((daemonState.fps * 10.0).toInt()) / 10.0
                val avgMs = if (roundedFps > 0.0) ((1000.0 / roundedFps) * 100.0).toInt() / 100.0 else 0.0
                latestSample = FpsSample(
                    fps = roundedFps,
                    avgFrameTimeMs = avgMs,
                    jankCount = 0,
                    source = "daemon:sf",
                    timestampMs = daemonState.timestampMs
                )
                val fpsFloat = roundedFps.toFloat()
                latestGameFps = fpsFloat
                lastShellError = null
                return fpsFloat
            }

            // Daemon has nothing usable: try the in-app SurfaceFlinger reader.
            val sample = runBlocking {
                fpsEngine.sampleFps(forceRefresh = false)
            }
            if (sample != null && sample.fps >= 0.0) {
                latestSample = sample
                val fpsFloat = sample.fps.toFloat()
                latestGameFps = fpsFloat
                lastShellError = null
                fpsFloat
            } else {
                // No real measurement: do not keep showing the previous (stale) value.
                clearLatest()
                lastShellError = null
                null
            }
        } catch (e: Exception) {
            clearLatest()
            lastShellError = e.message ?: "Lỗi ngoại lệ khi đọc FPS"
            null
        }
    }

    private fun clearLatest() {
        latestGameFps = null
        latestSample = null
    }

    fun runInBackground(block: () -> Unit) {
        ioExecutor.execute(block)
    }
}
