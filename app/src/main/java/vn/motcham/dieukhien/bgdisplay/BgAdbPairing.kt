package vn.motcham.dieukhien.bgdisplay

import android.util.Log
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLSocket

/**
 * Ghép nối Gỡ lỗi Wi-Fi một lần (Android 11+), giao thức AOSP
 * packages/modules/adb/pairing_connection + pairing_auth:
 *  1. TLS 1.3 thẳng tới cổng ghép (_adb-tls-pairing._tcp), cert hai bên
 *     không kiểm chuỗi — tin cậy đến từ mã 6 số qua SPAKE2.
 *  2. Mật khẩu SPAKE2 = mã 6 số (ASCII) + 64 byte vật liệu khóa xuất từ
 *     phiên TLS (label "adb-label\0"), buộc ghép vào đúng phiên này.
 *  3. Trao đổi SPAKE2_MSG (32 byte điểm Ed25519) hai chiều.
 *  4. Trao đổi PEER_INFO mã hóa AES-128-GCM: app gửi khóa công khai ADB,
 *     máy trả GUID thiết bị. Giải mã được trả lời = ghép thành công.
 *
 * SPAKE2 của BoringSSL (Edwards25519, không phải RFC 9382) nằm sau
 * [BgSpake2Engine]; bản 6.2 cắm [KotlinSpake2Engine] thuần Kotlin
 * đối chiếu từng bước với spake25519.cc gốc (Apache-2.0) kèm unit
 * test Alice/Bob + vector RFC 8032. Mọi phần còn lại (khung gói,
 * PeerInfo, HKDF, AES-GCM, TLS exporter) viết thật ở đây.
 */
interface BgSpake2Engine {
    interface Session {
        /** Tin SPAKE2 của mình, 32 byte. */
        val outboundMessage: ByteArray

        /** Xử lý tin của máy, trả bí mật chung để dẫn xuất khóa AES. */
        fun processPeerMessage(peerMessage: ByteArray): ByteArray
    }

    /**
     * Tạo phiên SPAKE2 phía client (Alice, tên "adb pair client",
     * phía máy là Bob "adb pair server" theo AOSP pairing_auth).
     */
    fun createClientSession(password: ByteArray): Session
}

/** Mặc định khi chưa có cầu native: báo rõ, không giả vờ ghép được. */
object UnavailableBgSpake2Engine : BgSpake2Engine {
    override fun createClientSession(password: ByteArray): BgSpake2Engine.Session {
        throw BgException(
            "SPAKE2_UNAVAILABLE",
            "Chưa có động cơ SPAKE2 (BoringSSL) trong bản dựng này nên chưa ghép mã 6 số được",
            "Coordinator cắm cầu native BoringSSL SPAKE2 (kiểu Shizuku adb_pairing.cpp) " +
                "vào BgSpake2Engine, hoặc ghép một lần bằng máy tính/relay rồi dùng đường nối lại"
        )
    }
}

class BgAdbPairing(private val spake2: BgSpake2Engine) {

    /**
     * Ghép với adbd tại host:port cổng ghép bằng mã 6 số anh đọc trên
     * màn hình Cài đặt. Trả GUID thiết bị để đối chiếu mDNS sau này.
     * Mã chỉ sống khi hộp ghép của hệ thống đang mở; không lưu mã.
     */
    fun pair(host: String, port: Int, pairingCode: String, timeoutMs: Long = 20_000): String {
        // 6.5: thử TLS 1.3 trước, handshake chết thì thử lại TLS 1.2
        // (mã ghép còn nguyên vì chưa trao SPAKE2). Chỉ retry khi lỗi
        // ở khâu handshake, không retry khi đã trao đổi SPAKE2/PeerInfo.
        var last: BgException? = null
        for (protocol in listOf("TLSv1.3", "TLSv1.2")) {
            try {
                return pairOnce(host, port, pairingCode, timeoutMs, protocol)
            } catch (e: BgException) {
                last = e
                Log.w(BG_TAG, "ghép $protocol lỗi ${e.errorCode}: ${e.message}")
                if (e.errorCode != "PAIRING_TLS_HANDSHAKE") throw e
            }
        }
        throw last ?: BgException("PAIRING_FAILED", "Ghép thất bại cả TLS 1.3 lẫn 1.2")
    }

    private fun pairOnce(
        host: String, port: Int, pairingCode: String, timeoutMs: Long, protocol: String
    ): String {
        val code = pairingCode.trim()
        require(code.length == 6 && code.all { it.isDigit() }) {
            "mã ghép phải là 6 chữ số"
        }
        val timer = StageTimer("adb_pair")
        val raw = Socket()
        var tls: SSLSocket? = null
        try {
            BgAdbKey.bindToWifi(raw)
            raw.connect(InetSocketAddress(host, port), timeoutMs.toInt())
            raw.soTimeout = timeoutMs.toInt()
            tls = BgAdbKey.sslContext().socketFactory
                .createSocket(raw, host, port, true) as SSLSocket
            tls.enabledProtocols = arrayOf(protocol)
            tls.soTimeout = timeoutMs.toInt()
            try {
                tls.startHandshake()
            } catch (e: Exception) {
                throw BgException(
                    "PAIRING_TLS_HANDSHAKE",
                    "Handshake TLS ghép ($protocol) thất bại: " +
                        "${e.javaClass.simpleName}: ${e.message}",
                    "6.5 tự thử giao thức TLS còn lại; nếu cả hai chết, " +
                        "kiểm tra hộp ghép còn mở và đúng cổng ghép"
                )
            }
            timer.mark("tls_$protocol")

            val exported = BgAdbKey.exportKeyingMaterial(tls)
            val password = code.toByteArray(Charsets.US_ASCII) + exported
            val session = spake2.createClientSession(password)
            password.fill(0)
            timer.mark("spake2_init")

            val input = DataInputStream(tls.inputStream)
            val output = tls.outputStream
            writePacket(output, TYPE_SPAKE2_MSG, session.outboundMessage)
            val peerSpake = readPacket(input)
            if (peerSpake.first != TYPE_SPAKE2_MSG) {
                throw BgException(
                    "PAIRING_PROTOCOL",
                    "Máy trả gói type=${peerSpake.first}, chờ SPAKE2_MSG",
                    "Mở lại hộp ghép mã trên máy rồi thử lại"
                )
            }
            val sharedSecret = session.processPeerMessage(peerSpake.second)
            timer.mark("spake2_exchange")

            val cipher = PairingCipher(sharedSecret)
            sharedSecret.fill(0)
            val peerInfo = buildPeerInfo()
            writePacket(output, TYPE_PEER_INFO, cipher.encrypt(peerInfo))
            val reply = readPacket(input)
            if (reply.first != TYPE_PEER_INFO) {
                throw BgException(
                    "PAIRING_PROTOCOL",
                    "Máy trả gói type=${reply.first}, chờ PEER_INFO",
                    "Mở lại hộp ghép mã trên máy rồi thử lại"
                )
            }
            val plain = try {
                cipher.decrypt(reply.second)
            } catch (e: Exception) {
                throw BgException(
                    "PAIRING_CODE_WRONG",
                    "Giải mã trả lời ghép thất bại — mã 6 số sai hoặc đã hết hạn",
                    "Giữ nguyên hộp ghép đang mở trên máy, nhập lại đúng mã đang hiện"
                )
            }
            timer.mark("peer_info")
            val guid = parseDeviceGuid(plain)
            Log.i(BG_TAG, "ghép ADB đạt, guid=${guid.take(24)}… total=${timer.totalMs()}ms")
            return guid
        } catch (e: BgException) {
            throw e
        } catch (e: Exception) {
            throw BgException(
                "PAIRING_FAILED",
                "Ghép Gỡ lỗi Wi-Fi thất bại: ${e.javaClass.simpleName}: ${e.message}",
                "Kiểm tra hộp ghép còn mở, đúng cổng ghép (khác cổng nối), cùng mạng Wi-Fi"
            )
        } finally {
            runCatching { tls?.close() }
            runCatching { raw.close() }
        }
    }

    private fun buildPeerInfo(): ByteArray {
        val info = ByteArray(PEER_INFO_SIZE)
        info[0] = PEER_TYPE_RSA_PUBLIC_KEY
        val keyText = BgAdbKey.adbPublicKeyText().toByteArray(Charsets.UTF_8)
        val n = minOf(keyText.size, PEER_INFO_SIZE - 1)
        System.arraycopy(keyText, 0, info, 1, n)
        return info
    }

    private fun parseDeviceGuid(plain: ByteArray): String {
        if (plain.size < 2) return ""
        // plain[0] = type (1 = GUID); phần còn lại là chuỗi GUID đệm 0.
        val end = (1 until plain.size).firstOrNull { plain[it] == 0.toByte() }
            ?: plain.size
        return String(plain, 1, end - 1, Charsets.UTF_8)
    }

    private fun writePacket(output: OutputStream, type: Byte, payload: ByteArray) {
        val header = ByteBuffer.allocate(6).order(ByteOrder.BIG_ENDIAN).apply {
            put(HEADER_VERSION)
            put(type)
            putInt(payload.size)
        }
        output.write(header.array())
        output.write(payload)
        output.flush()
    }

    private fun readPacket(input: DataInputStream): Pair<Byte, ByteArray> {
        val header = ByteArray(6)
        input.readFully(header)
        val buf = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
        val version = buf.get()
        val type = buf.get()
        val length = buf.int
        if (version != HEADER_VERSION) {
            throw IOException("phiên bản gói ghép lạ: $version")
        }
        if (length < 0 || length > MAX_PAYLOAD) {
            throw IOException("độ dài gói ghép bất thường: $length")
        }
        val payload = ByteArray(length)
        if (length > 0) input.readFully(payload)
        return type to payload
    }

    /**
     * AES-128-GCM theo pairing_auth: khóa HKDF-SHA256(bí mật SPAKE2,
     * info "adb pairing_auth aes-128-gcm key"), nonce 12 byte với bộ đếm
     * little-endian 8 byte đầu, đếm riêng từng chiều từ 0.
     */
    private class PairingCipher(sharedSecret: ByteArray) {
        private val key: ByteArray = hkdfSha256(
            ikm = sharedSecret,
            info = "adb pairing_auth aes-128-gcm key".toByteArray(Charsets.US_ASCII),
            length = 16
        )
        private var encryptCounter = 0L
        private var decryptCounter = 0L

        fun encrypt(plain: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(128, nonce(encryptCounter++))
            )
            return cipher.doFinal(plain)
        }

        fun decrypt(cipherText: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(128, nonce(decryptCounter++))
            )
            return cipher.doFinal(cipherText)
        }

        private fun nonce(counter: Long): ByteArray =
            ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
                .putLong(counter).array()

        companion object {
            /** HKDF-SHA256 (RFC 5869), salt rỗng = 32 byte 0 theo AOSP. */
            fun hkdfSha256(ikm: ByteArray, info: ByteArray, length: Int): ByteArray {
                val salt = ByteArray(32)
                val prk = hmac(salt, ikm)
                val out = ByteArrayOutputStreamCompat()
                var previous = ByteArray(0)
                var counter = 1
                while (out.size() < length) {
                    val mac = Mac.getInstance("HmacSHA256")
                    mac.init(SecretKeySpec(prk, "HmacSHA256"))
                    mac.update(previous)
                    mac.update(info)
                    mac.update(counter.toByte())
                    previous = mac.doFinal()
                    out.write(previous)
                    counter++
                }
                return out.toByteArray().copyOf(length)
            }

            private fun hmac(key: ByteArray, data: ByteArray): ByteArray {
                val mac = Mac.getInstance("HmacSHA256")
                mac.init(SecretKeySpec(key, "HmacSHA256"))
                return mac.doFinal(data)
            }
        }
    }

    private class ByteArrayOutputStreamCompat : java.io.ByteArrayOutputStream()

    companion object {
        private const val HEADER_VERSION: Byte = 1
        private const val TYPE_SPAKE2_MSG: Byte = 0
        private const val TYPE_PEER_INFO: Byte = 1
        private const val PEER_INFO_SIZE = 8192
        private const val MAX_PAYLOAD = PEER_INFO_SIZE * 2
        private const val PEER_TYPE_RSA_PUBLIC_KEY: Byte = 0
    }
}
