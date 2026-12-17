package com.example.perfmonitor

import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

object ShizukuShellBridge {

    const val SHIZUKU_PERMISSION_REQUEST_CODE = 1001

    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var pollTask: ScheduledFuture<*>? = null
    private var permissionCallback: ((Boolean) -> Unit)? = null

    @Volatile
    var latestGameFps: Float? = null
        private set

    @Volatile
    var lastShellError: String? = null
        private set

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        lastShellError = null
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        stopSamplingLoop()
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

    fun startSamplingLoop(
        selfPackageName: String = "com.example.perfmonitor",
        periodMs: Long = 1000L,
        onFpsUpdated: ((Float?) -> Unit)? = null
    ) {
        stopSamplingLoop()
        val safePeriod = periodMs.coerceAtLeast(650L)
        pollTask = scheduler.scheduleWithFixedDelay({
            if (!hasPermission()) return@scheduleWithFixedDelay
            val fps = sampleSurfaceFlingerFps(selfPackageName) { cmd ->
                executeShellCommand(cmd)
            }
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
        selfPackageName: String,
        executeShell: (String) -> String? = { cmd -> executeShellCommand(cmd) }
    ): Float? {
        if (!hasPermission()) return null
        return try {
            executeShell("dumpsys SurfaceFlinger --timestats -clear -enable") ?: run {
                lastShellError = "Lỗi bật timestats SurfaceFlinger"
                return null
            }
            Thread.sleep(700L)
            val dump = executeShell("dumpsys SurfaceFlinger --timestats -dump")
            if (dump.isNullOrBlank()) {
                lastShellError = "Dump SurfaceFlinger rỗng"
                return null
            }
            val parsed = SurfaceFlingerFpsReader.parseAverageFps(dump, selfPackageName)
            if (parsed != null && parsed > 0f) {
                latestGameFps = parsed
                lastShellError = null
            } else {
                lastShellError = "Không khớp dữ liệu FPS trong dump"
            }
            parsed
        } catch (e: Exception) {
            lastShellError = e.message ?: "Lỗi ngoại lệ khi đọc FPS"
            null
        }
    }

    fun runInBackground(block: () -> Unit) {
        ioExecutor.execute(block)
    }
}
