package com.example.perfmonitor

import android.content.Context
import io.github.rhythmcache.adb.AdbClient
import io.github.rhythmcache.adb.FileKeyProvider
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking

object AdbWirelessClient {

    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private var pollTask: ScheduledFuture<*>? = null

    @Volatile
    var isConnected: Boolean = false
        private set

    @Volatile
    var activeDebugPort: Int? = null
        private set

    @Volatile
    var latestGameFps: Float? = null
        private set

    @Volatile
    var lastShellError: String? = null
        private set

    @Volatile
    private var activeClient: AdbClient? = null

    private fun buildKeyProvider(context: Context): FileKeyProvider {
        val keyDir = File(context.filesDir, "adb_keys").apply { mkdirs() }
        val keyFile = File(keyDir, "adbkey")
        return FileKeyProvider(keyFile)
    }

    fun pairDevice(
        context: Context,
        host: String = "127.0.0.1",
        pairPort: Int,
        pairCode: String,
        onResult: (Boolean, String) -> Unit
    ) {
        ioExecutor.execute {
            try {
                if (pairPort !in 1..65535 || pairCode.length != 6) {
                    onResult(false, "Port hoặc mã 6 số không hợp lệ")
                    return@execute
                }
                val keyProvider = buildKeyProvider(context)
                runBlocking {
                    AdbClient.pairTls(host, pairPort, pairCode, keyProvider)
                }
                onResult(true, "Ghép nối TLS thành công tới $host:$pairPort")
            } catch (e: Exception) {
                onResult(false, "Lỗi ghép nối TLS: ${e.message ?: "không xác định"}")
            }
        }
    }

    fun connectShell(
        context: Context,
        host: String = "127.0.0.1",
        debugPort: Int,
        selfPackageName: String = "com.example.perfmonitor",
        periodMs: Long = 1000L,
        onResult: (Boolean, String) -> Unit
    ) {
        ioExecutor.execute {
            try {
                if (debugPort !in 1..65535) {
                    onResult(false, "Debug Port không hợp lệ")
                    return@execute
                }
                closeActiveClient()
                val keyProvider = buildKeyProvider(context)
                val client = runBlocking {
                    AdbClient.connectTls(host, debugPort, keyProvider)
                }
                activeClient = client
                activeDebugPort = debugPort
                isConnected = true
                lastShellError = null
                startSamplingLoop(selfPackageName, periodMs)
                onResult(true, "Đã kết nối shell ADB TLS tới $host:$debugPort")
            } catch (e: Exception) {
                closeActiveClient()
                isConnected = false
                activeDebugPort = null
                onResult(false, "Lỗi kết nối shell: ${e.message ?: "không xác định"}")
            }
        }
    }

    fun startSamplingLoop(
        selfPackageName: String = "com.example.perfmonitor",
        periodMs: Long = 1000L
    ) {
        stopSamplingLoop()
        val safePeriod = periodMs.coerceAtLeast(650L)
        pollTask = scheduler.scheduleWithFixedDelay({
            if (!isConnected) return@scheduleWithFixedDelay
            sampleSurfaceFlingerFps(selfPackageName) { cmd ->
                executeShellCommand(cmd)
            }
        }, 0L, safePeriod, TimeUnit.MILLISECONDS)
    }

    fun stopSamplingLoop() {
        pollTask?.cancel(false)
        pollTask = null
    }

    private fun closeActiveClient() {
        val current = activeClient
        activeClient = null
        if (current != null) {
            try {
                current.close()
            } catch (_: Exception) {
            }
        }
    }

    fun disconnect() {
        stopSamplingLoop()
        isConnected = false
        activeDebugPort = null
        latestGameFps = null
        closeActiveClient()
    }

    private fun executeShellCommand(command: String): String? {
        val client = activeClient ?: return null
        if (!isConnected) return null
        return try {
            val result = runBlocking {
                client.shell(command)
            }
            result.stdoutText
        } catch (e: Exception) {
            lastShellError = e.message
            null
        }
    }

    fun sampleSurfaceFlingerFps(
        selfPackageName: String,
        executeShell: (String) -> String?
    ): Float? {
        if (!isConnected) return null
        return try {
            executeShell("dumpsys SurfaceFlinger --timestats -clear -enable") ?: run {
                lastShellError = "Chưa có phản hồi shell ADB"
                return null
            }
            Thread.sleep(450L)
            val dump = executeShell("dumpsys SurfaceFlinger --timestats -dump") ?: run {
                lastShellError = "Không đọc được dump SurfaceFlinger"
                return null
            }
            val parsed = SurfaceFlingerFpsReader.parseAverageFps(dump, selfPackageName)
            if (parsed != null && parsed > 0f) {
                latestGameFps = parsed
                lastShellError = null
            }
            parsed
        } catch (e: Exception) {
            lastShellError = e.message
            null
        }
    }
}
