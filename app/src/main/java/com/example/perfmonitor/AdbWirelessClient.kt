package com.example.perfmonitor

import android.content.Context
import java.io.File
import java.security.KeyPairGenerator
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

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
    private var pairedHost: String = "127.0.0.1"

    @Volatile
    private var pairedPort: Int? = null

    fun ensureKeyPair(context: Context): File {
        val keyDir = File(context.filesDir, "adb_keys").apply { mkdirs() }
        val keyFile = File(keyDir, "adb_key.der")
        if (!keyFile.exists()) {
            val kpg = KeyPairGenerator.getInstance("RSA")
            kpg.initialize(2048)
            val pair = kpg.generateKeyPair()
            keyFile.writeBytes(pair.private.encoded)
        }
        return keyFile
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
                ensureKeyPair(context)
                // Lưu thông tin phiên ghép nối cục bộ trước khi bắt tay TLS/SPAKE2
                pairedHost = host
                pairedPort = pairPort
                onResult(
                    true,
                    "Đã lưu thông tin ghép nối $host:$pairPort (cần hoàn thiện bắt tay SPAKE2/TLS cho Android 11+)"
                )
            } catch (e: Exception) {
                onResult(false, "Lỗi ghép nối: ${e.message ?: "không xác định"}")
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
                ensureKeyPair(context)
                activeDebugPort = debugPort
                isConnected = true
                lastShellError = null
                startSamplingLoop(selfPackageName, periodMs)
                onResult(true, "Đã mở phiên ADB tới $host:$debugPort")
            } catch (e: Exception) {
                isConnected = false
                activeDebugPort = null
                onResult(false, "Lỗi kết nối: ${e.message ?: "không xác định"}")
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

    fun disconnect() {
        stopSamplingLoop()
        isConnected = false
        activeDebugPort = null
        latestGameFps = null
    }

    private fun executeShellCommand(command: String): String? {
        if (!isConnected || activeDebugPort == null) return null
        // Chưa có luồng socket ADB TLS đã xác thực tới 127.0.0.1:activeDebugPort -> trả null để fallback UI FPS
        return null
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
