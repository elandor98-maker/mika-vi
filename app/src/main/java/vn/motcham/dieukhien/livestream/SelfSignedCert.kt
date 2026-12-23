package vn.motcham.dieukhien.livestream

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocketFactory

/**
 * Chứng chỉ tự ký sinh ngay trong máy cho server HTTPS xem trực tiếp.
 *
 * Vì sao cần: WebCodecs (giải mã H.264 trong trình duyệt) chỉ chạy ở
 * "secure context" — http://192.168.x.x thường KHÔNG có VideoDecoder,
 * còn https:// thì có, kể cả chứng chỉ tự ký sau khi anh bấm
 * "Nâng cao → Tiếp tục" một lần. Không dùng thư viện ngoài: tự viết
 * bộ mã hóa DER tối thiểu cho X.509 v3, khóa EC P-256 (sinh nhanh,
 * Chrome/Edge/Safari đều nhận), SAN chứa đúng các IP LAN/Tailscale
 * sẽ bind nên trình duyệt không báo sai tên máy.
 *
 * Chứng chỉ sinh mới mỗi phiên, không lưu xuống đĩa; vân tay SHA-256
 * được trả qua live_start/live_status để đối chiếu khi cần.
 */
object SelfSignedCert {

    class Material(
        val serverSocketFactory: SSLServerSocketFactory,
        val fingerprintSha256: String,
    )

    fun create(addresses: List<InetAddress>): Material {
        val random = SecureRandom()
        val keyPair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"), random)
        }.generateKeyPair()

        val now = System.currentTimeMillis()
        val notBefore = Date(now - 24L * 3600_000L)
        // Chrome từ chối chứng chỉ máy chủ sống quá 398 ngày.
        val notAfter = Date(now + 390L * 24L * 3600_000L)
        val serial = ByteArray(16).also { random.nextBytes(it) }
        serial[0] = (serial[0].toInt() and 0x7F).toByte()
        if (serial.all { it == 0.toByte() }) serial[15] = 1

        val algId = Der.sequence(Der.oid(OID_ECDSA_SHA256))
        val name = Der.sequence(
            Der.set(Der.sequence(Der.oid(OID_CN), Der.utf8("MotCham Live"))),
        )
        val sanNames = mutableListOf<ByteArray>()
        for (addr in addresses) {
            val raw = addr.address
            if (raw.size == 4 || raw.size == 16) sanNames += Der.contextPrimitive(7, raw)
        }
        sanNames += Der.contextPrimitive(2, "localhost".toByteArray(Charsets.US_ASCII))

        val extensions = Der.sequence(
            // basicConstraints critical, cA=false (SEQUENCE rỗng)
            Der.sequence(
                Der.oid("2.5.29.19"), Der.booleanTrue(), Der.octetString(Der.sequence()),
            ),
            // keyUsage critical: chỉ digitalSignature (bit 0)
            Der.sequence(
                Der.oid("2.5.29.15"), Der.booleanTrue(),
                Der.octetString(Der.bitString(byteArrayOf(0x80.toByte()), unusedBits = 7)),
            ),
            // extendedKeyUsage: serverAuth
            Der.sequence(
                Der.oid("2.5.29.37"),
                Der.octetString(Der.sequence(Der.oid("1.3.6.1.5.5.7.3.1"))),
            ),
            // subjectAltName
            Der.sequence(
                Der.oid("2.5.29.17"),
                Der.octetString(Der.sequence(*sanNames.toTypedArray())),
            ),
        )

        val tbs = Der.sequence(
            Der.explicit(0, Der.integer(byteArrayOf(2))), // version v3
            Der.integer(serial),
            algId,
            name, // issuer = subject (tự ký)
            Der.sequence(Der.utcTime(notBefore), Der.utcTime(notAfter)),
            name,
            keyPair.public.encoded, // SubjectPublicKeyInfo đã là DER sẵn
            Der.explicit(3, extensions),
        )
        val signature = Signature.getInstance("SHA256withECDSA").apply {
            initSign(keyPair.private, random)
            update(tbs)
        }.sign()
        val certDer = Der.sequence(tbs, algId, Der.bitString(signature, unusedBits = 0))

        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate

        val password = CharArray(24) { (random.nextInt(26) + 'a'.code).toChar() }
        val keyStore = KeyStore.getInstance("PKCS12").apply {
            load(null, password)
            setKeyEntry("motcham-live", keyPair.private, password, arrayOf(cert))
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore, password)
        }
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(kmf.keyManagers, null, random)
        }
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(certDer)
            .joinToString(":") { "%02X".format(it) }
        return Material(sslContext.serverSocketFactory, fingerprint)
    }

    private const val OID_ECDSA_SHA256 = "1.2.840.10045.4.3.2"
    private const val OID_CN = "2.5.4.3"

    /** Bộ mã hóa DER tối thiểu, chỉ các kiểu X.509 ở trên cần. */
    internal object Der {
        private fun tlv(tag: Int, content: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(tag)
            writeLength(out, content.size)
            out.write(content)
            return out.toByteArray()
        }

        private fun writeLength(out: ByteArrayOutputStream, length: Int) {
            if (length < 0x80) {
                out.write(length)
                return
            }
            val bytes = mutableListOf<Int>()
            var v = length
            while (v > 0) {
                bytes.add(0, v and 0xFF)
                v = v ushr 8
            }
            out.write(0x80 or bytes.size)
            bytes.forEach { out.write(it) }
        }

        private fun concat(parts: Array<out ByteArray>): ByteArray {
            val out = ByteArrayOutputStream()
            parts.forEach { out.write(it) }
            return out.toByteArray()
        }

        fun sequence(vararg parts: ByteArray): ByteArray = tlv(0x30, concat(parts))
        fun set(vararg parts: ByteArray): ByteArray = tlv(0x31, concat(parts))
        fun octetString(content: ByteArray): ByteArray = tlv(0x04, content)
        fun utf8(value: String): ByteArray = tlv(0x0C, value.toByteArray(Charsets.UTF_8))
        fun booleanTrue(): ByteArray = tlv(0x01, byteArrayOf(0xFF.toByte()))
        fun nullValue(): ByteArray = byteArrayOf(0x05, 0x00)

        fun integer(rawPositive: ByteArray): ByteArray {
            var bytes = rawPositive
            while (bytes.size > 1 && bytes[0] == 0.toByte() && (bytes[1].toInt() and 0x80) == 0) {
                bytes = bytes.copyOfRange(1, bytes.size)
            }
            if ((bytes[0].toInt() and 0x80) != 0) bytes = byteArrayOf(0) + bytes
            return tlv(0x02, bytes)
        }

        fun bitString(content: ByteArray, unusedBits: Int): ByteArray =
            tlv(0x03, byteArrayOf(unusedBits.toByte()) + content)

        fun explicit(number: Int, content: ByteArray): ByteArray =
            tlv(0xA0 or number, content)

        fun contextPrimitive(number: Int, content: ByteArray): ByteArray =
            tlv(0x80 or number, content)

        fun utcTime(date: Date): ByteArray {
            val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            return tlv(0x17, fmt.format(date).toByteArray(Charsets.US_ASCII))
        }

        fun oid(dotted: String): ByteArray {
            val parts = dotted.split('.').map { it.toLong() }
            val out = ByteArrayOutputStream()
            out.write((parts[0] * 40 + parts[1]).toInt())
            for (i in 2 until parts.size) {
                var v = parts[i]
                val stack = mutableListOf<Int>()
                stack.add((v and 0x7F).toInt())
                v = v ushr 7
                while (v > 0) {
                    stack.add(0, ((v and 0x7F) or 0x80).toInt())
                    v = v ushr 7
                }
                // Các byte trừ byte cuối phải có bit 0x80; vòng trên đã gắn
                // cho mọi byte được đẩy thêm, byte cuối giữ nguyên.
                stack.forEach { out.write(it) }
            }
            return tlv(0x06, out.toByteArray())
        }
    }
}
