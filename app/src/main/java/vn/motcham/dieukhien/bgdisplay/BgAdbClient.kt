package vn.motcham.dieukhien.bgdisplay

import android.content.Context
import android.util.Base64
import android.util.Log
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.RSAKeyGenParameterSpec
import java.security.interfaces.RSAPublicKey
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager
import org.conscrypt.Conscrypt
import vn.motcham.dieukhien.livestream.SelfSignedCert
import java.net.Socket as JavaSocket
import java.security.Principal

/**
 * Khóa ADB của Một Chạm — 6.5: khóa PHẦN MỀM RSA 2048 tự ký chứng chỉ
 * (kiểu libadb/Shizuku), lưu PKCS12 trong filesDir riêng của app.
 *
 * Vì sao bỏ AndroidKeyStore: máy thật Xiaomi/HyperOS 18/12/2026, cả
 * 6.2 (khóa v1 thiếu PSS) lẫn 6.4 (khóa v2 có RSA-PSS + digest đủ)
 * đều chết handshake TLS ghép nối với cùng lỗi
 * "SSLHandshakeException Read error RSA routines OPENSSL_internal".
 * KMF trên AndroidKeyStore còn có thể chọn nhầm alias v1 cũ. Khóa
 * phần mềm ký PSS bằng Conscrypt/BoringSSL thuần, không qua
 * Keystore của ROM, và X509KeyManager dưới đây ép đúng một alias.
 * Alias Keystore cũ v1/v2 bị xóa khi init để không còn đường chọn
 * nhầm. Chưa ghép thành công lần nào nên đổi khóa an toàn.
 */
object BgAdbKey {
    private const val ALIAS = "motcham_adb_key_v3"
    private const val STORE_FILE = "adb-key-v3.p12"
    private val STORE_PASS = "motcham-adb-v3".toCharArray()
    private val OLD_KEYSTORE_ALIASES = listOf("motcham_adb_key", "motcham_adb_key_v2")

    @Volatile private var storeDir: File? = null
    @Volatile private var cached: Pair<KeyPair, X509Certificate>? = null

    /** Gọi sớm từ BgWirelessBootstrap/App: nhớ filesDir + dọn alias cũ. */
    @Volatile var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
        storeDir = context.applicationContext.filesDir
        runCatching {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            OLD_KEYSTORE_ALIASES.forEach { alias ->
                if (ks.containsAlias(alias)) {
                    ks.deleteEntry(alias)
                    Log.i(BG_TAG, "đã xóa alias Keystore cũ $alias (6.5 dùng khóa phần mềm)")
                }
            }
        }.onFailure { Log.w(BG_TAG, "dọn alias Keystore cũ lỗi (không chặn)", it) }
    }

    @Synchronized
    private fun material(): Pair<KeyPair, X509Certificate> {
        cached?.let { return it }
        val dir = storeDir ?: throw BgException(
            "ADB_KEY_NOT_INIT",
            "Khóa ADB chưa được khởi tạo filesDir",
            "BgWirelessBootstrap phải gọi BgAdbKey.init(context) trước khi ghép/nối"
        )
        val file = File(dir, STORE_FILE)
        if (file.isFile && file.length() > 0) {
            runCatching {
                val ks = KeyStore.getInstance("PKCS12")
                file.inputStream().use { ks.load(it, STORE_PASS) }
                val entry = ks.getEntry(ALIAS, KeyStore.PasswordProtection(STORE_PASS))
                    as KeyStore.PrivateKeyEntry
                val cert = entry.certificate as X509Certificate
                val pair = KeyPair(cert.publicKey, entry.privateKey)
                cached = pair to cert
                return pair to cert
            }.onFailure { Log.w(BG_TAG, "đọc khóa ADB phần mềm cũ lỗi, sinh mới", it) }
        }
        val pair = KeyPairGenerator.getInstance("RSA").apply {
            initialize(RSAKeyGenParameterSpec(2048, RSAKeyGenParameterSpec.F4), SecureRandom())
        }.generateKeyPair()
        val cert = selfSignedRsaCert(pair)
        val ks = KeyStore.getInstance("PKCS12").apply {
            load(null, STORE_PASS)
            setKeyEntry(ALIAS, pair.private, STORE_PASS, arrayOf(cert))
        }
        val tmp = File(dir, "$STORE_FILE.tmp")
        tmp.outputStream().use { ks.store(it, STORE_PASS) }
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true); tmp.delete()
        }
        Log.i(BG_TAG, "đã sinh khóa ADB phần mềm v3 (RSA 2048, cert tự ký clientAuth)")
        cached = pair to cert
        return pair to cert
    }

    fun keyPair(): KeyPair = material().first

    /** Chứng chỉ tự ký SHA256withRSA, EKU clientAuth, DER tối thiểu. */
    private fun selfSignedRsaCert(pair: KeyPair): X509Certificate {
        val der = SelfSignedCert.Der
        val random = SecureRandom()
        val now = System.currentTimeMillis()
        val notBefore = java.util.Date(now - 86_400_000)
        val notAfter = java.util.Date(now + 9L * 365 * 86_400_000)
        val serial = ByteArray(16).also { random.nextBytes(it) }
        serial[0] = (serial[0].toInt() and 0x7F).toByte()
        if (serial.all { it == 0.toByte() }) serial[15] = 1
        // sha256WithRSAEncryption + NULL params (RFC 4055).
        val algId = der.sequence(der.oid("1.2.840.113549.1.1.11"), der.nullValue())
        val name = der.sequence(
            der.set(der.sequence(der.oid("2.5.4.3"), der.utf8("MotCham")))
        )
        val extensions = der.sequence(
            der.sequence(
                der.oid("2.5.29.19"), der.booleanTrue(), der.octetString(der.sequence())
            ),
            der.sequence(
                der.oid("2.5.29.15"), der.booleanTrue(),
                der.octetString(der.bitString(byteArrayOf(0x80.toByte()), unusedBits = 7))
            ),
            // extendedKeyUsage: clientAuth (1.3.6.1.5.5.7.3.2)
            der.sequence(
                der.oid("2.5.29.37"),
                der.octetString(der.sequence(der.oid("1.3.6.1.5.5.7.3.2")))
            )
        )
        val tbs = der.sequence(
            der.explicit(0, der.integer(byteArrayOf(2))),
            der.integer(serial),
            algId,
            name,
            der.sequence(der.utcTime(notBefore), der.utcTime(notAfter)),
            name,
            pair.public.encoded,
            der.explicit(3, extensions)
        )
        val signature = Signature.getInstance("SHA256withRSA").apply {
            initSign(pair.private, random)
            update(tbs)
        }.sign()
        val certDer = der.sequence(tbs, algId, der.bitString(signature, unusedBits = 0))
        return CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
    }

    /**
     * SSLContext với đúng một chứng chỉ client của khóa phần mềm.
     * X509ExtendedKeyManager tùy biến ép chọn ALIAS v3, không để
     * KeyManagerFactory tự chọn alias nào khác.
     */
    /**
     * Buộc socket đi qua Wi-Fi nhà, tránh VPN/mạng di động làm máy báo
     * "không cùng mạng" khi ghép (anh báo 07:31). Không có Wi-Fi thì
     * để nguyên đường mặc định.
     */
    fun bindToWifi(socket: Socket) {
        runCatching {
            val ctx = appContext ?: return
            val cm = ctx.getSystemService(android.net.ConnectivityManager::class.java)
                ?: return
            val wifi = cm.allNetworks.firstOrNull { network ->
                cm.getNetworkCapabilities(network)
                    ?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
            } ?: return
            wifi.bindSocket(socket)
        }
    }

    fun hasWifi(): Boolean = runCatching {
        val ctx = appContext ?: return false
        val cm = ctx.getSystemService(android.net.ConnectivityManager::class.java)
            ?: return false
        cm.allNetworks.any { network ->
            cm.getNetworkCapabilities(network)
                ?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
        }
    }.getOrDefault(false)

    fun sslContext(): SSLContext {
        val (pair, cert) = material()
        val keyManager = object : X509ExtendedKeyManager() {
            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) =
                arrayOf(ALIAS)
            override fun chooseClientAlias(
                keyType: Array<out String>?, issuers: Array<out Principal>?, socket: JavaSocket?
            ) = ALIAS
            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?) = null
            override fun chooseServerAlias(
                keyType: String?, issuers: Array<out Principal>?, socket: JavaSocket?
            ) = null
            override fun getCertificateChain(alias: String?) =
                if (alias == ALIAS) arrayOf(cert) else null
            override fun getPrivateKey(alias: String?) =
                if (alias == ALIAS) pair.private else null
            override fun chooseEngineClientAlias(
                keyType: Array<out String>?, issuers: Array<out Principal>?,
                engine: javax.net.ssl.SSLEngine?
            ) = ALIAS
            override fun chooseEngineServerAlias(
                keyType: String?, issuers: Array<out Principal>?,
                engine: javax.net.ssl.SSLEngine?
            ) = null
        }
        // adbd dùng chứng chỉ tự ký sinh lúc ghép; tin cậy nằm ở việc adbd
        // chỉ chấp nhận khóa client đã ghép + kiểm chứng uid helper sau đó,
        // không nằm ở chuỗi chứng chỉ máy chủ (mô hình adb pair/connect).
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        return SSLContext.getInstance("TLS", Conscrypt.newProvider()).apply {
            init(arrayOf(keyManager), arrayOf<TrustManager>(trustAll), SecureRandom())
        }
    }

    /**
     * Khóa công khai dạng text của ADB (struct RSAPublicKey của AOSP
     * libcrypto_utils: len, n0inv, modulus LE, rr LE, exponent; base64
     * + " tên"). Đây là thứ PeerInfo gửi lúc ghép và AUTH gửi lúc nối cũ.
     */
    fun adbPublicKeyText(name: String = "motcham@android"): String {
        val pub = keyPair().public as RSAPublicKey
        val modulus = pub.modulus
        val words = 2048 / 32
        val two32 = BigInteger.ONE.shiftLeft(32)
        val n0 = modulus.mod(two32)
        val n0inv = two32.subtract(n0.modInverse(two32)).mod(two32)
        val rr = BigInteger.ONE.shiftLeft(2 * 2048).mod(modulus)
        val buf = ByteBuffer.allocate(4 + 4 + words * 4 + words * 4 + 4)
            .order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(words)
        buf.putInt(n0inv.toInt())
        putLittleEndianWords(buf, modulus, words)
        putLittleEndianWords(buf, rr, words)
        buf.putInt(pub.publicExponent.toInt())
        return Base64.encodeToString(buf.array(), Base64.NO_WRAP) + " " + name
    }

    private fun putLittleEndianWords(buf: ByteBuffer, value: BigInteger, words: Int) {
        var v = value
        val mask = BigInteger.valueOf(0xFFFF_FFFFL)
        repeat(words) {
            buf.putInt(v.and(mask).toInt())
            v = v.shiftRight(32)
        }
    }

    /** Ký token AUTH kiểu cũ (SHA1withRSA PKCS#1 v1.5). */
    fun signAuthToken(token: ByteArray): ByteArray {
        val sig = Signature.getInstance("SHA1withRSA")
        sig.initSign(keyPair().private as PrivateKey)
        sig.update(token)
        return sig.sign()
    }

    /**
     * Vật liệu khóa xuất từ phiên TLS (RFC 5705) để buộc mật khẩu SPAKE2
     * vào đúng phiên ghép: label "adb-label\0", 64 byte. Android giấu API
     * này trong Conscrypt nên gọi reflection, thử các chữ ký đã biết.
     */
    fun exportKeyingMaterial(socket: SSLSocket): ByteArray {
        // 6.6: đóng gói Conscrypt chính thức trong APK (kiểu libadb),
        // socket tạo từ provider này nên xuất vật liệu khóa trực tiếp.
        // Trước đây gọi Class.forName("org.conscrypt.Conscrypt") khi
        // chưa đóng gói thư viện -> ClassNotFoundException máy thật.
        val out = runCatching {
            Conscrypt.exportKeyingMaterial(socket, "adb-label\u0000", null, 64)
        }.getOrNull()
        if (out != null && out.size == 64) return out
        throw BgException(
            "TLS_EXPORTER_UNAVAILABLE",
            "Ghép chưa được, anh thử lại giúp em",
            "Exporter TLS không xuất được 64 byte"
        )
    }
}

/**
 * Client ADB tối thiểu nói chuyện thẳng với adbd trên máy (không qua
 * máy chủ ADB, không Tailscale): CNXN -> STLS nâng TLS -> CNXN -> OPEN
 * exec:. Chỉ đủ để chạy lệnh shell và giữ stream stdin/stdout cho helper.
 */
class BgAdbConnection private constructor(
    private var socket: Socket,
    private var input: DataInputStream,
    private var output: OutputStream
) {
    private val writeLock = Object()
    private val nextLocalId = AtomicInteger(1)
    private val streams = ConcurrentHashMap<Int, BgAdbExecStream>()
    @Volatile private var closed = false
    @Volatile var deviceBanner: String = ""
        private set
    // 6.9: vết gói tin gần nhất để lỗi OPEN kèm bằng chứng thật.
    val packetTrace = java.util.Collections.synchronizedList(ArrayList<String>())
    internal fun trace(what: String) {
        packetTrace.add(what)
        while (packetTrace.size > 24) packetTrace.removeAt(0)
    }
    fun traceText(): String = synchronized(packetTrace) { packetTrace.joinToString(" ") }

    private val readerThread = Thread({ readLoop() }, "motcham-adb-reader")
        .apply { isDaemon = true }

    /**
     * Mở stream lệnh shell. 6.9: thử exec: trước (kiểu Mika, PTY raw),
     * adbd không OKAY thì thử shell: trên cùng kết nối (dịch vụ shell
     * luôn có mặt; một số ROM/HyperOS không trả OKAY cho exec: qua
     * cổng nối không dây). Lỗi kèm vết gói tin + banner để chẩn đoán.
     */
    fun exec(command: String, timeoutMs: Long = 10_000): BgAdbExecStream {
        check(!closed) { "kết nối ADB đã đóng" }
        var lastError: BgException? = null
        for (service in listOf("exec", "shell")) {
            val localId = nextLocalId.getAndIncrement()
            val stream = BgAdbExecStream(this, localId)
            streams[localId] = stream
            try {
                trace("OPEN($service:$localId)")
                sendPacket(CMD_OPEN, localId, 0,
                    "$service:$command\u0000".toByteArray(Charsets.UTF_8))
                if (stream.awaitOpen(timeoutMs)) {
                    trace("OPEN_OK($service:$localId)")
                    return stream
                }
                streams.remove(localId)
                lastError = BgException(
                    "ADB_EXEC_TIMEOUT",
                    "adbd không mở stream $service trong ${timeoutMs}ms; " +
                        "banner=${deviceBanner.take(160)}; packets=${traceText()}",
                    "Kiểm chứng Gỡ lỗi Wi-Fi còn bật và khóa đã ghép chưa; quét lại cổng mDNS"
                )
            } catch (e: Exception) {
                streams.remove(localId)
                if (e is BgException) lastError = e
                else lastError = BgException(
                    "ADB_EXEC_FAILED", "Mở $service thất bại: ${e.message}; packets=${traceText()}")
            }
        }
        throw lastError ?: BgException("ADB_EXEC_FAILED", "Mở stream shell thất bại")
    }

    /** Chạy lệnh một lần, gom stdout tới khi stream đóng hoặc hết giờ. */
    fun execOnce(command: String, timeoutMs: Long = 10_000): String {
        val stream = exec(command, timeoutMs)
        try {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val n = stream.input.read(buf, 0, buf.size, deadline - System.currentTimeMillis())
                if (n < 0) break
                if (n > 0) out.write(buf, 0, n)
            }
            return out.toString(Charsets.UTF_8.name())
        } finally {
            stream.close()
        }
    }

    internal fun sendPacket(command: Int, arg0: Int, arg1: Int, payload: ByteArray) {
        val checksum = payload.fold(0) { acc, b -> acc + (b.toInt() and 0xFF) }
        val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(command); putInt(arg0); putInt(arg1)
            putInt(payload.size); putInt(checksum); putInt(command xor -1)
        }
        synchronized(writeLock) {
            output.write(header.array())
            if (payload.isNotEmpty()) output.write(payload)
            output.flush()
        }
    }

    private fun readLoop() {
        try {
            while (!closed) {
                val packet = readPacket(input) ?: break
                trace("rx:${packetName(packet.command)}(${packet.arg0},${packet.arg1},${packet.payload.size})")
                when (packet.command) {
                    CMD_OKAY -> streams[packet.arg1]?.onOkay(packet.arg0)
                    CMD_WRTE -> {
                        val stream = streams[packet.arg1]
                        if (stream != null) {
                            stream.onData(packet.payload)
                            // Xác nhận đã nhận để adbd gửi tiếp (flow control ADB).
                            runCatching { sendPacket(CMD_OKAY, packet.arg1, packet.arg0, EMPTY) }
                        }
                    }
                    CMD_CLSE -> streams.remove(packet.arg1)?.onClose()
                    CMD_CNXN -> deviceBanner = packet.payload.toString(Charsets.UTF_8)
                    else -> Log.w(BG_TAG, "gói ADB lạ cmd=0x${packet.command.toString(16)}")
                }
            }
        } catch (e: Exception) {
            if (!closed) Log.w(BG_TAG, "vòng đọc ADB kết thúc", e)
        } finally {
            streams.values.forEach { it.onClose() }
            streams.clear()
        }
    }

    fun isAlive(): Boolean = !closed && socket.isConnected && !socket.isClosed

    fun close() {
        closed = true
        runCatching { socket.close() }
    }

    internal data class Packet(
        val command: Int, val arg0: Int, val arg1: Int, val payload: ByteArray
    )

    companion object {
        private const val CMD_CNXN = 0x4e584e43
        private const val CMD_AUTH = 0x48545541
        private const val CMD_OPEN = 0x4e45504f
        private const val CMD_OKAY = 0x59414b4f
        private const val CMD_CLSE = 0x45534c43
        private const val CMD_WRTE = 0x45545257
        private const val CMD_STLS = 0x534c5453
        private const val ADB_VERSION = 0x01000001
        private const val STLS_VERSION = 0x01000000
        private const val MAX_DATA = 256 * 1024
        // 6.9: banner kiểu adb host thật (trước đây "host::" trống —
        // adbd HyperOS nhận CNXN nhưng không mở stream). Không khai
        // delayed_ack để giữ flow-control OKAY từng gói như cũ.
        private const val HOST_BANNER = "host::features=shell_v2,cmd,stat_v2,ls_v2," +
            "fixed_push_mkdir,apex,abb,fixed_push_symlink_timestamp,abb_exec," +
            "remount_shell,track_app,sendrecv_v2,openscreen_mdns\u0000"
        private const val AUTH_TOKEN = 1
        private const val AUTH_SIGNATURE = 2
        private const val AUTH_RSAPUBLICKEY = 3
        private val EMPTY = ByteArray(0)

        /**
         * Nối tới adbd tại host:port (cổng _adb-tls-connect._tcp tìm qua
         * mDNS). Xử lý cả nâng TLS (STLS) lẫn AUTH kiểu cũ.
         */
        fun connect(host: String, port: Int, timeoutMs: Long = 10_000): BgAdbConnection {
            // 6.5: TLS 1.3 trước, handshake STLS chết thì nối lại TLS 1.2.
            var last: BgException? = null
            for (protocol in listOf("TLSv1.3", "TLSv1.2")) {
                try {
                    return connectOnce(host, port, timeoutMs, protocol)
                } catch (e: BgException) {
                    last = e
                    if (!e.message.orEmpty().contains("handshake", ignoreCase = true) &&
                        !e.message.orEmpty().contains("SSL", ignoreCase = true)
                    ) throw e
                    Log.w(BG_TAG, "nối ADB $protocol lỗi, thử giao thức còn lại: ${e.message}")
                }
            }
            throw last ?: BgException("ADB_CONNECT_FAILED", "Nối ADB thất bại cả TLS 1.3 lẫn 1.2")
        }

        private fun connectOnce(
            host: String, port: Int, timeoutMs: Long, protocol: String
        ): BgAdbConnection {
            val socket = Socket()
            try {
                // 6.9: IP Wi-Fi của chính máy phải đi qua mạng Wi-Fi
                // (tránh VPN/di động nuốt đường tự nối); loopback để nguyên.
                if (host != "127.0.0.1" && host != "::1") BgAdbKey.bindToWifi(socket)
                socket.connect(InetSocketAddress(host, port), timeoutMs.toInt())
                socket.soTimeout = timeoutMs.toInt()
                socket.tcpNoDelay = true
                var input = DataInputStream(BufferedInputStream(socket.getInputStream()))
                var output: OutputStream = socket.getOutputStream()
                val conn = BgAdbConnection(socket, input, output)

                conn.sendPacket(CMD_CNXN, ADB_VERSION, MAX_DATA,
                    HOST_BANNER.toByteArray(Charsets.UTF_8))
                var packet = readPacket(input)
                    ?: throw IOException("adbd đóng kết nối ngay khi CNXN")
                if (packet.command == CMD_STLS) {
                    conn.sendPacket(CMD_STLS, STLS_VERSION, 0, EMPTY)
                    val sslSocket = BgAdbKey.sslContext().socketFactory
                        .createSocket(socket, host, port, true) as SSLSocket
                    sslSocket.enabledProtocols = arrayOf(protocol)
                    sslSocket.soTimeout = timeoutMs.toInt()
                    sslSocket.startHandshake()
                    input = DataInputStream(BufferedInputStream(sslSocket.getInputStream()))
                    output = sslSocket.getOutputStream()
                    conn.socket = sslSocket
                    conn.input = input
                    conn.output = output
                    // 6.11 GỐC LỖI: KHÔNG gửi CNXN lần hai sau TLS.
                    // adbd tự đưa transport online + gửi banner ngay khi
                    // handshake xong; CNXN thứ hai bị đọc như kết nối mới
                    // -> handle_offline + trả STLS, rồi OPEN bị bỏ im lặng
                    // (đúng vết gói máy thật 6.10: OPEN rồi rx STLS).
                    packet = readPacket(input)
                        ?: throw IOException("adbd đóng kết nối sau STLS")
                    if (packet.command == CMD_STLS) {
                        packet = readPacket(input)
                            ?: throw IOException("adbd đóng kết nối sau STLS phụ")
                    }
                }
                var authRounds = 0
                while (packet.command == CMD_AUTH && authRounds < 3) {
                    authRounds++
                    when (packet.arg0) {
                        AUTH_TOKEN -> {
                            val signature = BgAdbKey.signAuthToken(packet.payload)
                            conn.sendPacket(CMD_AUTH, AUTH_SIGNATURE, 0, signature)
                        }
                        else -> throw IOException("AUTH arg0 lạ: ${packet.arg0}")
                    }
                    packet = readPacket(input)
                        ?: throw IOException("adbd đóng kết nối khi AUTH")
                    if (packet.command == CMD_AUTH && authRounds == 1) {
                        // Khóa chưa được tin: gửi khóa công khai, adbd có thể
                        // hiện hộp xác nhận trên màn hình (đường dự phòng,
                        // đường chính là ghép mã 6 số trước).
                        conn.sendPacket(
                            CMD_AUTH, AUTH_RSAPUBLICKEY, 0,
                            (BgAdbKey.adbPublicKeyText() + "\u0000")
                                .toByteArray(Charsets.UTF_8)
                        )
                        packet = readPacket(input)
                            ?: throw IOException("adbd đóng kết nối khi gửi khóa")
                    }
                }
                if (packet.command != CMD_CNXN) {
                    throw BgException(
                        "ADB_CONNECT_REFUSED",
                        "adbd không chấp nhận kết nối (cmd=0x${packet.command.toString(16)}). " +
                            "Khóa chưa ghép hoặc Gỡ lỗi Wi-Fi vừa tắt",
                        "Ghép lại bằng mã 6 số một lần, hoặc kiểm chứng trạng thái Gỡ lỗi Wi-Fi"
                    )
                }
                conn.deviceBanner = packet.payload.toString(Charsets.UTF_8)
                conn.socket.soTimeout = 0
                conn.readerThread.start()
                Log.i(BG_TAG, "ADB nối đạt $host:$port banner=${conn.deviceBanner.take(80)}")
                return conn
            } catch (e: Exception) {
                runCatching { socket.close() }
                if (e is BgException) throw e
                throw BgException(
                    "ADB_CONNECT_FAILED",
                    "Nối ADB $host:$port thất bại: ${e.javaClass.simpleName}: ${e.message}",
                    "Cổng có thể đã đổi (bật/tắt Gỡ lỗi Wi-Fi, đổi Wi-Fi, reboot) — quét mDNS lại"
                )
            }
        }

        internal fun packetName(command: Int): String = when (command) {
            CMD_CNXN -> "CNXN"; CMD_AUTH -> "AUTH"; CMD_OPEN -> "OPEN"
            CMD_OKAY -> "OKAY"; CMD_CLSE -> "CLSE"; CMD_WRTE -> "WRTE"
            CMD_STLS -> "STLS"; else -> "0x${command.toString(16)}"
        }

        internal fun readPacket(input: DataInputStream): Packet? {
            val header = ByteArray(24)
            try {
                input.readFully(header)
            } catch (e: IOException) {
                return null
            }
            val buf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            val command = buf.int
            val arg0 = buf.int
            val arg1 = buf.int
            val length = buf.int
            val checksum = buf.int
            val magic = buf.int
            if (magic != (command xor -1)) throw IOException("magic gói ADB sai")
            if (length < 0 || length > 4 * 1024 * 1024) {
                throw IOException("độ dài gói ADB bất thường: $length")
            }
            val payload = ByteArray(length)
            if (length > 0) input.readFully(payload)
            val actual = payload.fold(0) { acc, b -> acc + (b.toInt() and 0xFF) }
            // ADB_VERSION_SKIP_CHECKSUM: một số adbd gửi checksum 0.
            if (checksum != 0 && checksum != actual) {
                throw IOException("checksum gói ADB sai")
            }
            return Packet(command, arg0, arg1, payload)
        }
    }
}

/** Một stream exec: stdin ghi có flow-control OKAY, stdout đọc theo hàng đợi. */
class BgAdbExecStream internal constructor(
    private val connection: BgAdbConnection,
    private val localId: Int
) {
    @Volatile private var remoteId: Int = -1
    @Volatile private var closed = false
    private val openQueue = LinkedBlockingQueue<Boolean>()
    private val ackQueue = LinkedBlockingQueue<Boolean>()
    private val dataQueue = LinkedBlockingQueue<ByteArray>()

    val input: BgAdbInputStream = BgAdbInputStream(dataQueue) { closed }
    val output: OutputStream = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            var sent = 0
            while (sent < length) {
                val chunk = minOf(16 * 1024, length - sent)
                val payload = bytes.copyOfRange(offset + sent, offset + sent + chunk)
                connection.sendPacket(CMD_WRTE, localId, remoteId, payload)
                // ADB flow control: chờ OKAY mới gửi tiếp, có deadline.
                val ack = ackQueue.poll(10, TimeUnit.SECONDS)
                    ?: throw IOException("adbd không OKAY dữ liệu exec trong 10s")
                if (!ack) throw IOException("stream exec đã đóng khi ghi")
                sent += chunk
            }
        }

        override fun close() = this@BgAdbExecStream.close()
    }

    internal fun awaitOpen(timeoutMs: Long): Boolean =
        openQueue.poll(timeoutMs.coerceAtLeast(1), TimeUnit.MILLISECONDS) == true

    internal fun onOkay(remote: Int) {
        if (remoteId < 0) {
            remoteId = remote
            openQueue.put(true)
        } else {
            ackQueue.put(true)
        }
    }

    internal fun onData(payload: ByteArray) {
        if (payload.isNotEmpty()) dataQueue.put(payload)
    }

    internal fun onClose() {
        if (closed) return
        closed = true
        openQueue.put(false)
        ackQueue.put(false)
        dataQueue.put(EOF)
    }

    fun isClosed(): Boolean = closed

    fun close() {
        if (closed) return
        closed = true
        runCatching {
            connection.sendPacket(CMD_CLSE, localId, remoteId, ByteArray(0))
        }
        dataQueue.put(EOF)
    }

    companion object {
        private const val CMD_OKAY = 0x59414b4f
        private const val CMD_CLSE = 0x45534c43
        private const val CMD_WRTE = 0x45545257
        internal val EOF = ByteArray(0)
    }
}

/** InputStream đọc từ hàng đợi gói WRTE, có đọc kèm deadline cho execOnce. */
class BgAdbInputStream internal constructor(
    private val queue: LinkedBlockingQueue<ByteArray>,
    private val isClosed: () -> Boolean
) : InputStream() {
    private var current: ByteArray? = null
    private var pos = 0
    private var eof = false

    override fun read(): Int {
        val one = ByteArray(1)
        val n = read(one, 0, 1)
        return if (n < 0) -1 else one[0].toInt() and 0xFF
    }

    override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
        read(bytes, offset, length, -1)

    /** timeoutMs <0: chờ vô hạn; hết giờ trả 0; EOF trả -1. */
    fun read(bytes: ByteArray, offset: Int, length: Int, timeoutMs: Long): Int {
        if (length == 0) return 0
        while (current == null || pos >= current!!.size) {
            if (eof) return -1
            val next = if (timeoutMs < 0) {
                queue.take()
            } else {
                queue.poll(timeoutMs.coerceAtLeast(1), TimeUnit.MILLISECONDS)
                    ?: return if (isClosed()) -1 else 0
            }
            if (next === BgAdbExecStream.EOF) {
                eof = true
                return -1
            }
            current = next
            pos = 0
        }
        val available = current!!.size - pos
        val n = minOf(length, available)
        System.arraycopy(current!!, pos, bytes, offset, n)
        pos += n
        return n
    }
}
