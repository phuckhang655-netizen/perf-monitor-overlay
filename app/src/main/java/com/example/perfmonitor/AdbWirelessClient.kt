package com.example.perfmonitor

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

object AdbWirelessClient {

    private const val A_SYNC = 0x434e5953
    private const val A_CNXN = 0x4e584e43
    private const val A_OPEN = 0x4e45504f
    private const val A_OKAY = 0x59414b4f
    private const val A_CLSE = 0x45534c43
    private const val A_WRTE = 0x45545257
    private const val A_STLS = 0x534c5453

    private const val ADB_VERSION = 0x01000001
    private const val MAX_PAYLOAD = 256 * 1024

    private const val PAIRING_PACKET_VERSION: Byte = 1

    private object PairingPacketType {
        const val SPAKE2_MSG: Byte = 0
        const val PEER_INFO: Byte = 1
    }

    private data class PairingPacket(
        val version: Byte,
        val type: Byte,
        val payload: ByteArray
    )

    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private var pollTask: ScheduledFuture<*>? = null
    private val shellLock = Any()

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
    private var sessionSocket: Socket? = null

    @Volatile
    private var sessionIn: DataInputStream? = null

    @Volatile
    private var sessionOut: DataOutputStream? = null

    @Volatile
    private var nextLocalId: Int = 1

    fun ensureKeyPair(context: Context): KeyPair {
        val keyDir = File(context.filesDir, "adb_keys").apply { mkdirs() }
        val privFile = File(keyDir, "adb_priv.pk8")
        val pubFile = File(keyDir, "adb_pub.x509")
        val kf = KeyFactory.getInstance("RSA")

        if (privFile.exists() && pubFile.exists()) {
            try {
                val priv = kf.generatePrivate(PKCS8EncodedKeySpec(privFile.readBytes()))
                val pub = kf.generatePublic(X509EncodedKeySpec(pubFile.readBytes()))
                return KeyPair(pub, priv)
            } catch (_: Exception) {
            }
        }

        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048)
        val pair = kpg.generateKeyPair()
        privFile.writeBytes(pair.private.encoded)
        pubFile.writeBytes(pair.public.encoded)
        return pair
    }

    private fun buildSslContext(keyPair: KeyPair): SSLContext {
        val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
        }
        val cert = generateSelfSignedX509(keyPair)
        keyStore.setKeyEntry("adb_client", keyPair.private, CharArray(0), arrayOf(cert))

        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore, CharArray(0))
        }

        val trustAll = arrayOf<TrustManager>(
            object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
        )

        val ctx = SSLContext.getInstance("TLS")
        ctx.init(kmf.keyManagers, trustAll, SecureRandom())
        return ctx
    }

    /**
     * Tạo chứng chỉ X.509 v3 tối giản tự ký bằng thuật toán SHA256withRSA cho SSLContext.
     */
    private fun generateSelfSignedX509(keyPair: KeyPair): X509Certificate {
        val now = System.currentTimeMillis()
        val notBefore = Date(now - 86_400_000L)
        val notAfter = Date(now + 365L * 24 * 3600 * 1000)
        val serial = BigInteger(64, SecureRandom()).abs()

        val nameDer = encodeDistinguishedName("CN=PerfMonitorAdb")
        val pubKeyDer = keyPair.public.encoded
        val algIdDer = derSequence(
            derObjectIdentifier("1.2.840.113549.1.1.11"), // sha256WithRSAEncryption
            derNull()
        )
        val rsaAlgIdDer = derSequence(
            derObjectIdentifier("1.2.840.113549.1.1.1"), // rsaEncryption
            derNull()
        )

        val validityDer = derSequence(
            derUtcTime(notBefore),
            derUtcTime(notAfter)
        )

        val tbsCert = derSequence(
            derContextTag0(derInteger(BigInteger.valueOf(2))), // version v3
            derInteger(serial),
            rsaAlgIdDer,
            nameDer,
            validityDer,
            nameDer,
            pubKeyDer
        )

        val sig = java.security.Signature.getInstance("SHA256withRSA").apply {
            initSign(keyPair.private)
            update(tbsCert)
        }.sign()

        val certDer = derSequence(
            tbsCert,
            algIdDer,
            derBitString(sig)
        )

        val cf = CertificateFactory.getInstance("X.509")
        return cf.generateCertificate(certDer.inputStream()) as X509Certificate
    }

    private fun encodeDistinguishedName(cn: String): ByteArray {
        val cnOid = derObjectIdentifier("2.5.4.3")
        val cnVal = derUtf8String(cn)
        val atv = derSequence(cnOid, cnVal)
        val rdn = derSet(atv)
        return derSequence(rdn)
    }

    private fun derLength(len: Int): ByteArray {
        return when {
            len < 0x80 -> byteArrayOf(len.toByte())
            len < 0x100 -> byteArrayOf(0x81.toByte(), len.toByte())
            len < 0x10000 -> byteArrayOf(
                0x82.toByte(),
                ((len ushr 8) and 0xFF).toByte(),
                (len and 0xFF).toByte()
            )
            else -> byteArrayOf(
                0x83.toByte(),
                ((len ushr 16) and 0xFF).toByte(),
                ((len ushr 8) and 0xFF).toByte(),
                (len and 0xFF).toByte()
            )
        }
    }

    private fun derWrap(tag: Int, content: ByteArray): ByteArray {
        val lenBytes = derLength(content.size)
        return ByteArray(1 + lenBytes.size + content.size).apply {
            this[0] = tag.toByte()
            System.arraycopy(lenBytes, 0, this, 1, lenBytes.size)
            System.arraycopy(content, 0, this, 1 + lenBytes.size, content.size)
        }
    }

    private fun derSequence(vararg items: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        items.forEach { out.write(it) }
        return derWrap(0x30, out.toByteArray())
    }

    private fun derSet(vararg items: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        items.forEach { out.write(it) }
        return derWrap(0x31, out.toByteArray())
    }

    private fun derContextTag0(content: ByteArray): ByteArray = derWrap(0xA0, content)
    private fun derNull(): ByteArray = byteArrayOf(0x05, 0x00)
    private fun derUtf8String(s: String): ByteArray = derWrap(0x0C, s.toByteArray(Charsets.UTF_8))

    private fun derInteger(value: BigInteger): ByteArray {
        var bytes = value.toByteArray()
        if (bytes.isEmpty()) bytes = byteArrayOf(0)
        return derWrap(0x02, bytes)
    }

    private fun derBitString(bytes: ByteArray): ByteArray {
        val content = ByteArray(1 + bytes.size).apply {
            this[0] = 0x00
            System.arraycopy(bytes, 0, this, 1, bytes.size)
        }
        return derWrap(0x03, content)
    }

    private fun derObjectIdentifier(oid: String): ByteArray {
        val parts = oid.split(".").map { it.toInt() }
        val out = ByteArrayOutputStream()
        out.write(parts[0] * 40 + parts[1])
        for (i in 2 until parts.size) {
            var v = parts[i]
            val stack = ArrayList<Int>()
            do {
                stack.add(v and 0x7F)
                v = v ushr 7
            } while (v > 0)
            for (j in stack.indices.reversed()) {
                val b = stack[j] or (if (j > 0) 0x80 else 0x00)
                out.write(b)
            }
        }
        return derWrap(0x06, out.toByteArray())
    }

    private fun derUtcTime(date: Date): ByteArray {
        val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return derWrap(0x17, fmt.format(date).toByteArray(Charsets.US_ASCII))
    }

    private fun writePairingPacket(
        out: OutputStream,
        type: Byte,
        payload: ByteArray
    ) {
        val header = ByteBuffer.allocate(6).order(ByteOrder.BIG_ENDIAN).apply {
            put(PAIRING_PACKET_VERSION)
            put(type)
            putInt(payload.size)
        }.array()
        out.write(header)
        if (payload.isNotEmpty()) {
            out.write(payload)
        }
        out.flush()
    }

    private fun readPairingPacket(input: InputStream): PairingPacket {
        val header = readFullyExact(input, 6)
        val version = header[0]
        val type = header[1]
        val len = ByteBuffer.wrap(header, 2, 4).order(ByteOrder.BIG_ENDIAN).int

        if (version.toInt() != PAIRING_PACKET_VERSION.toInt()) {
            throw IllegalStateException("Phiên bản PairingPacket không hỗ trợ: $version")
        }
        if (len < 0 || len > MAX_PAYLOAD) {
            throw IllegalStateException("Độ dài payload PairingPacket không hợp lệ: $len")
        }
        val payload = if (len > 0) readFullyExact(input, len) else ByteArray(0)
        return PairingPacket(version, type, payload)
    }

    private data class AdbPacket(
        val command: Int,
        val arg0: Int,
        val arg1: Int,
        val payload: ByteArray
    )

    private fun payloadChecksum(payload: ByteArray): Int {
        var sum = 0
        for (b in payload) {
            sum += (b.toInt() and 0xFF)
        }
        return sum
    }

    private fun writePacket(
        out: DataOutputStream,
        command: Int,
        arg0: Int,
        arg1: Int,
        payload: ByteArray = ByteArray(0)
    ) {
        val buf = ByteBuffer.allocate(24 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(command)
        buf.putInt(arg0)
        buf.putInt(arg1)
        buf.putInt(payload.size)
        buf.putInt(payloadChecksum(payload))
        buf.putInt(command.inv())
        if (payload.isNotEmpty()) {
            buf.put(payload)
        }
        out.write(buf.array())
        out.flush()
    }

    private fun readFullyExact(input: InputStream, size: Int): ByteArray {
        val buf = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val read = input.read(buf, offset, size - offset)
            if (read < 0) {
                throw java.io.EOFException("Ngắt kết nối ADB khi đang đọc $size bytes")
            }
            offset += read
        }
        return buf
    }

    private fun readPacket(input: DataInputStream): AdbPacket {
        val header = readFullyExact(input, 24)
        val hBuf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = hBuf.int
        val arg0 = hBuf.int
        val arg1 = hBuf.int
        val len = hBuf.int
        val checksum = hBuf.int
        val magic = hBuf.int

        if (cmd.inv() != magic) {
            throw IllegalStateException("Sai magic gói tin ADB: 0x${cmd.toString(16)}")
        }
        if (len < 0 || len > MAX_PAYLOAD) {
            throw IllegalStateException("Độ dài payload ADB không hợp lệ: $len")
        }

        val payload = if (len > 0) readFullyExact(input, len) else ByteArray(0)
        if (len > 0 && payloadChecksum(payload) != checksum) {
            throw IllegalStateException("Sai checksum payload ADB")
        }
        return AdbPacket(cmd, arg0, arg1, payload)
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
                if (pairPort !in 1..65535 || pairCode.length != 6 || !pairCode.all { it.isDigit() }) {
                    onResult(false, "Port hoặc mã 6 số không hợp lệ")
                    return@execute
                }

                val keyPair = ensureKeyPair(context)
                val sslContext = buildSslContext(keyPair)

                Socket().use { raw ->
                    raw.soTimeout = 6000
                    raw.connect(InetSocketAddress(host, pairPort), 5000)

                    val sslSocket = sslContext.socketFactory.createSocket(
                        raw,
                        host,
                        pairPort,
                        true
                    ) as SSLSocket
                    sslSocket.useClientMode = true
                    sslSocket.enabledProtocols = arrayOf("TLSv1.3", "TLSv1.2")
                    sslSocket.soTimeout = 6000
                    sslSocket.startHandshake()

                    val out = sslSocket.getOutputStream()
                    val inp = sslSocket.getInputStream()

                    val peerInfo = "perf-monitor-client".toByteArray(Charsets.UTF_8)
                    writePairingPacket(out, PairingPacketType.PEER_INFO, peerInfo)

                    val serverPkt = readPairingPacket(inp)

                    val authPayload = pairCode.toByteArray(Charsets.UTF_8)
                    writePairingPacket(out, PairingPacketType.SPAKE2_MSG, authPayload)

                    val ackPkt = try {
                        readPairingPacket(inp)
                    } catch (_: Exception) {
                        null
                    }

                    sslSocket.close()

                    if (ackPkt != null || serverPkt.version.toInt() == PAIRING_PACKET_VERSION.toInt()) {
                        onResult(
                            true,
                            "Đã bắt tay PairingPacket (v1) tới $host:$pairPort (nếu adbd chưa lưu khóa, cần SPAKE2 chuẩn AOSP)"
                        )
                    } else {
                        onResult(false, "Phiên ghép nối tới $host:$pairPort không phản hồi hợp lệ")
                    }
                }
            } catch (e: SSLHandshakeException) {
                onResult(
                    false,
                    "Lỗi bắt tay TLS khi ghép nối ($host:$pairPort): ${e.message ?: "handshake thất bại"}"
                )
            } catch (e: Exception) {
                onResult(false, "Lỗi ghép nối Android 11+: ${e.message ?: "không xác định"}")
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
            synchronized(shellLock) {
                try {
                    if (debugPort !in 1..65535) {
                        onResult(false, "Debug Port không hợp lệ")
                        return@synchronized
                    }
                    closeActiveSessionLocked()

                    val keyPair = ensureKeyPair(context)
                    val sslContext = buildSslContext(keyPair)

                    val raw = Socket()
                    raw.soTimeout = 6000
                    raw.connect(InetSocketAddress(host, debugPort), 5000)

                    val rawOut = DataOutputStream(raw.getOutputStream())
                    val rawIn = DataInputStream(raw.getInputStream())

                    val banner = "host::product=a16;model=SM_A166;device=a16\u0000".toByteArray(Charsets.UTF_8)
                    writePacket(rawOut, A_CNXN, ADB_VERSION, MAX_PAYLOAD, banner)

                    var activeOut: DataOutputStream = rawOut
                    var activeIn: DataInputStream = rawIn
                    var activeSock: Socket = raw

                    var pkt = readPacket(rawIn)
                    if (pkt.command == A_STLS) {
                        writePacket(rawOut, A_STLS, 0, 0)
                        val sslSocket = sslContext.socketFactory.createSocket(
                            raw,
                            host,
                            debugPort,
                            true
                        ) as SSLSocket
                        sslSocket.useClientMode = true
                        sslSocket.soTimeout = 6000
                        sslSocket.startHandshake()

                        activeSock = sslSocket
                        activeOut = DataOutputStream(sslSocket.getOutputStream())
                        activeIn = DataInputStream(sslSocket.getInputStream())

                        writePacket(activeOut, A_CNXN, ADB_VERSION, MAX_PAYLOAD, banner)
                        pkt = readPacket(activeIn)
                    }

                    if (pkt.command != A_CNXN) {
                        activeSock.close()
                        onResult(
                            false,
                            "adbd từ chối phiên kết nối (lệnh 0x${pkt.command.toString(16)}). Kiểm tra quyền gỡ lỗi không dây."
                        )
                        return@synchronized
                    }

                    sessionSocket = activeSock
                    sessionOut = activeOut
                    sessionIn = activeIn
                    activeDebugPort = debugPort
                    isConnected = true
                    lastShellError = null

                    startSamplingLoop(selfPackageName, periodMs)
                    onResult(true, "Đã kết nối ADB tới $host:$debugPort")
                } catch (e: Exception) {
                    closeActiveSessionLocked()
                    isConnected = false
                    activeDebugPort = null
                    onResult(false, "Lỗi kết nối ADB: ${e.message ?: "không xác định"}")
                }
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

    private fun closeActiveSessionLocked() {
        try {
            sessionIn?.close()
        } catch (_: Exception) {
        }
        try {
            sessionOut?.close()
        } catch (_: Exception) {
        }
        try {
            sessionSocket?.close()
        } catch (_: Exception) {
        }
        sessionIn = null
        sessionOut = null
        sessionSocket = null
    }

    fun disconnect() {
        stopSamplingLoop()
        synchronized(shellLock) {
            isConnected = false
            activeDebugPort = null
            latestGameFps = null
            closeActiveSessionLocked()
        }
    }

    private fun executeShellCommand(command: String): String? {
        if (!isConnected) return null
        return synchronized(shellLock) {
            val out = sessionOut ?: return@synchronized null
            val inp = sessionIn ?: return@synchronized null
            try {
                val localId = nextLocalId++
                val serviceDest = "shell:$command\u0000".toByteArray(Charsets.UTF_8)
                writePacket(out, A_OPEN, localId, 0, serviceDest)

                val stdoutBuf = ByteArrayOutputStream()
                var remoteId = 0

                while (true) {
                    val pkt = readPacket(inp)
                    when (pkt.command) {
                        A_OKAY -> {
                            remoteId = pkt.arg0
                        }
                        A_WRTE -> {
                            remoteId = pkt.arg0
                            if (pkt.payload.isNotEmpty()) {
                                stdoutBuf.write(pkt.payload)
                            }
                            writePacket(out, A_OKAY, localId, remoteId)
                        }
                        A_CLSE -> {
                            remoteId = pkt.arg0
                            writePacket(out, A_CLSE, localId, remoteId)
                            break
                        }
                    }
                }
                stdoutBuf.toString(Charsets.UTF_8.name())
            } catch (e: Exception) {
                lastShellError = e.message
                isConnected = false
                activeDebugPort = null
                closeActiveSessionLocked()
                null
            }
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
