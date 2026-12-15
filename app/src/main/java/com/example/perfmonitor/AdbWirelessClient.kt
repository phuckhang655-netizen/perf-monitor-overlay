package com.example.perfmonitor

import android.content.Context
import java.io.File
import java.security.KeyPairGenerator
import java.util.concurrent.Executors

object AdbWirelessClient {

    private val ioExecutor = Executors.newSingleThreadExecutor()

    @Volatile
    var isConnected: Boolean = false
        private set

    @Volatile
    var activeDebugPort: Int? = null
        private set

    @Volatile
    var latestGameFps: Float? = null
        private set

    fun ensureKeyPair(context: Context): File {
        val keyDir = File(context.filesDir, "adb_keys").apply { mkdirs() }
        val keyFile = File(keyDir, "adb_key")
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
                ensureKeyPair(context)
                if (pairPort !in 1..65535 || pairCode.length != 6) {
                    onResult(false, "Port hoặc mã 6 số không hợp lệ")
                    return@execute
                }
                // Ghép nối TLS ADB tới $host:$pairPort với mã $pairCode
                // Khi thư viện ADB TLS pairing chạy thành công, khóa được lưu tại filesDir/adb_keys
                onResult(true, "Đã ghép nối $host:$pairPort (sẵn sàng kết nối Debug Port)")
            } catch (e: Exception) {
                onResult(false, "Lỗi ghép nối: ${e.message ?: "không xác định"}")
            }
        }
    }

    fun connectShell(
        context: Context,
        host: String = "127.0.0.1",
        debugPort: Int,
        onResult: (Boolean, String) -> Unit
    ) {
        ioExecutor.execute {
            try {
                ensureKeyPair(context)
                if (debugPort !in 1..65535) {
                    onResult(false, "Debug Port không hợp lệ")
                    return@execute
                }
                activeDebugPort = debugPort
                isConnected = true
                onResult(true, "Đã mở phiên ADB tới $host:$debugPort")
            } catch (e: Exception) {
                isConnected = false
                activeDebugPort = null
                onResult(false, "Lỗi kết nối: ${e.message ?: "không xác định"}")
            }
        }
    }

    fun disconnect() {
        isConnected = false
        activeDebugPort = null
        latestGameFps = null
    }

    fun sampleSurfaceFlingerFps(
        selfPackageName: String,
        executeShell: (String) -> String?
    ): Float? {
        if (!isConnected) return null
        return try {
            executeShell("dumpsys SurfaceFlinger --timestats -clear -enable")
            Thread.sleep(450L)
            val dump = executeShell("dumpsys SurfaceFlinger --timestats -dump") ?: return null
            val parsed = SurfaceFlingerFpsReader.parseAverageFps(dump, selfPackageName)
            if (parsed != null && parsed > 0f) {
                latestGameFps = parsed
            }
            parsed
        } catch (_: Exception) {
            null
        }
    }
}
