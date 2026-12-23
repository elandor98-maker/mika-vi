package vn.motcham.dieukhien.bgdisplay

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * SPAKE2 biến thể BoringSSL (spake25519, Apache-2.0) hiện thực thuần
 * Kotlin — không cầu native/CMake, không thư viện ngoài.
 *
 * Đối chiếu từng bước với BoringSSL crypto/curve25519/spake25519.cc:
 *  - Điểm mặt nạ M/N là hằng số công khai của BoringSSL (encoded hex
 *    ghi trong file gốc), sinh từ seed "edwards25519 point generation
 *    seed (M)/(N)".
 *  - Khóa tạm: 64 byte ngẫu nhiên, rút gọn mod bậc nhóm l
 *    (x25519_sc_reduce), nhân hệ số đồng 8 (left_shift_3).
 *  - password_hash = SHA-512(password); password_scalar =
 *    sc_reduce(password_hash) rồi áp "password scalar hack" của
 *    BoringSSL: cộng l/2l/4l theo 3 bit thấp để scalar thành bội của
 *    8 mà không đổi điểm mặt nạ trong nhóm bậc nguyên tố.
 *  - Tin gửi: encode(khóa_tạm*B + password_scalar*M) phía Alice,
 *    password_scalar*N phía Bob.
 *  - Bí mật chung: SHA-512 trên transcript có tiền tố độ dài 8 byte
 *    little-endian: tên Alice, tên Bob, tin Alice, tin Bob,
 *    encode(khóa_tạm*(tin_máy - password_scalar*điểm_mặt_nạ_máy)),
 *    password_hash. Trả trọn 64 byte cho HKDF ở BgAdbPairing.
 *
 * Tên vai theo AOSP pairing_auth: client Alice "adb pair client",
 * máy Bob "adb pair server" (kèm byte 0 kết thúc, đúng AOSP pairing_auth kClientName[]/sizeof — thiếu byte 0 làm bí mật chung lệch, máy báo mã sai dù nhập đúng, sửa 6.8).
 *
 * Lưu ý trung thực: số học BigInteger ở đây không hằng-thời-gian như
 * BoringSSL. Bề mặt tấn công là adbd trên chính máy trong cửa sổ ghép
 * ngắn; mật khẩu SPAKE2 gồm mã 6 số + vật liệu khóa TLS xuất ra nên
 * phía mạng không biết trước để khai thác timing thành đoán mã offline
 * rẻ hơn giao thức cho phép. Đổi lại: không native, build/test được
 * mọi nơi, kiểm chứng bằng test Alice/Bob + vector Ed25519 chuẩn.
 */
object KotlinSpake2Engine : BgSpake2Engine {
    override fun createClientSession(password: ByteArray): BgSpake2Engine.Session =
        Spake2Session(Role.ALICE, password, SecureRandom())

    /** Chỉ cho unit test đối chiếu hai phía; production chỉ dùng Alice. */
    internal fun createServerSessionForTest(
        password: ByteArray,
        random: SecureRandom = SecureRandom()
    ): BgSpake2Engine.Session = Spake2Session(Role.BOB, password, random)

    internal fun createClientSessionForTest(
        password: ByteArray,
        random: SecureRandom
    ): BgSpake2Engine.Session = Spake2Session(Role.ALICE, password, random)

    internal enum class Role { ALICE, BOB }

    private class Spake2Session(
        private val role: Role,
        password: ByteArray,
        random: SecureRandom
    ) : BgSpake2Engine.Session {
        private val privateScalar: BigInteger
        private val passwordHash: ByteArray
        private val passwordScalar: BigInteger
        override val outboundMessage: ByteArray
        @Volatile private var used = false

        init {
            val privateTmp = ByteArray(64)
            random.nextBytes(privateTmp)
            // sc_reduce rồi left_shift_3 (nhân 8) như BoringSSL.
            privateScalar = Ed25519Math.reduceWide(privateTmp)
                .shiftLeft(3)
            privateTmp.fill(0)

            passwordHash = MessageDigest.getInstance("SHA-512").digest(password)
            var scalar = Ed25519Math.reduceWide(passwordHash)
            // Password scalar hack: kiểm tra từng bit trên scalar ĐÃ cập
            // nhật sau mỗi lần cộng, đúng thứ tự BoringSSL.
            if (scalar.testBit(0)) scalar += Ed25519Math.ORDER
            if (scalar.testBit(1)) scalar += Ed25519Math.ORDER.shiftLeft(1)
            if (scalar.testBit(2)) scalar += Ed25519Math.ORDER.shiftLeft(2)
            check(!scalar.testBit(0) && !scalar.testBit(1) && !scalar.testBit(2)) {
                "password scalar chưa thành bội của 8"
            }
            passwordScalar = scalar

            val maskPoint = if (role == Role.ALICE) Ed25519Math.POINT_M
            else Ed25519Math.POINT_N
            val msgPoint = Ed25519Math.add(
                Ed25519Math.scalarMultBase(privateScalar),
                Ed25519Math.scalarMult(maskPoint, passwordScalar)
            )
            outboundMessage = Ed25519Math.encode(msgPoint)
        }

        override fun processPeerMessage(peerMessage: ByteArray): ByteArray {
            check(!used) { "phiên SPAKE2 chỉ dùng một lần" }
            used = true
            require(peerMessage.size == 32) { "tin SPAKE2 của máy phải là 32 byte" }
            val peerPoint = Ed25519Math.decode(peerMessage)
                ?: throw BgException(
                    "PAIRING_PROTOCOL",
                    "Điểm SPAKE2 máy gửi không nằm trên đường cong Ed25519",
                    "Mở lại hộp ghép mã trên máy rồi thử lại"
                )
            val peerMaskPoint = if (role == Role.ALICE) Ed25519Math.POINT_N
            else Ed25519Math.POINT_M
            val unmasked = Ed25519Math.add(
                peerPoint,
                Ed25519Math.negate(
                    Ed25519Math.scalarMult(peerMaskPoint, passwordScalar)
                )
            )
            val dhEncoded = Ed25519Math.encode(
                Ed25519Math.scalarMult(unmasked, privateScalar)
            )

            val aliceName = "adb pair client\u0000".toByteArray(Charsets.US_ASCII)
            val bobName = "adb pair server\u0000".toByteArray(Charsets.US_ASCII)
            val aliceMsg = if (role == Role.ALICE) outboundMessage else peerMessage
            val bobMsg = if (role == Role.ALICE) peerMessage else outboundMessage

            val sha = MessageDigest.getInstance("SHA-512")
            for (part in listOf(aliceName, bobName, aliceMsg, bobMsg,
                dhEncoded, passwordHash)) {
                sha.update(lengthPrefixLe(part.size))
                sha.update(part)
            }
            return sha.digest()
        }

        private fun lengthPrefixLe(length: Int): ByteArray {
            val out = ByteArray(8)
            var value = length.toLong()
            for (i in 0 until 8) {
                out[i] = (value and 0xff).toByte()
                value = value ushr 8
            }
            return out
        }
    }
}

/**
 * Số học Ed25519 (twisted Edwards, a=-1) bằng BigInteger.
 * Chỉ đủ cho SPAKE2: cộng điểm, nhân scalar, encode/decode chuẩn
 * RFC 8032. Kiểm chứng bằng vector khóa công khai RFC 8032 trong
 * unit test.
 */
internal object Ed25519Math {
    private val P: BigInteger =
        BigInteger.ONE.shiftLeft(255) - BigInteger.valueOf(19)
    /** Bậc nhóm con nguyên tố l của Ed25519. */
    val ORDER: BigInteger = BigInteger.ONE.shiftLeft(252) +
        BigInteger("27742317777372353535851937790883648493")
    private val D: BigInteger = BigInteger.valueOf(-121665)
        .multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P)
    private val SQRT_M1: BigInteger =
        BigInteger.TWO.modPow(P.subtract(BigInteger.ONE).shiftRight(2), P)

    data class Point(val x: BigInteger, val y: BigInteger)

    val IDENTITY = Point(BigInteger.ZERO, BigInteger.ONE)

    val BASE: Point by lazy {
        val y = BigInteger.valueOf(4)
            .multiply(BigInteger.valueOf(5).modInverse(P)).mod(P)
        Point(recoverX(y, signBit = false)!!, y)
    }

    /** Điểm M của BoringSSL SPAKE2, encoded công khai trong spake25519.cc. */
    val POINT_M: Point by lazy {
        decode(hex("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e"))!!
    }

    /** Điểm N của BoringSSL SPAKE2, encoded công khai trong spake25519.cc. */
    val POINT_N: Point by lazy {
        decode(hex("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778"))!!
    }

    fun add(p1: Point, p2: Point): Point {
        val x1x2 = p1.x.multiply(p2.x).mod(P)
        val y1y2 = p1.y.multiply(p2.y).mod(P)
        val dxxyy = D.multiply(x1x2).multiply(y1y2).mod(P)
        val x3 = p1.x.multiply(p2.y).add(p2.x.multiply(p1.y))
            .multiply(BigInteger.ONE.add(dxxyy).modInverse(P)).mod(P)
        // a=-1: y3 = (y1*y2 + x1*x2) / (1 - d*x1*x2*y1*y2)
        val y3 = y1y2.add(x1x2)
            .multiply(BigInteger.ONE.subtract(dxxyy).mod(P).modInverse(P)).mod(P)
        return Point(x3, y3)
    }

    fun negate(point: Point): Point =
        Point(point.x.negate().mod(P), point.y)

    fun scalarMult(point: Point, scalar: BigInteger): Point {
        var result = IDENTITY
        var addend = point
        var k = scalar
        while (k.signum() > 0) {
            if (k.testBit(0)) result = add(result, addend)
            addend = add(addend, addend)
            k = k.shiftRight(1)
        }
        return result
    }

    fun scalarMultBase(scalar: BigInteger): Point = scalarMult(BASE, scalar)

    fun encode(point: Point): ByteArray {
        val out = toLittleEndian(point.y, 32)
        if (point.x.testBit(0)) {
            out[31] = (out[31].toInt() or 0x80).toByte()
        }
        return out
    }

    fun decode(encoded: ByteArray): Point? {
        if (encoded.size != 32) return null
        val signBit = (encoded[31].toInt() and 0x80) != 0
        val yBytes = encoded.copyOf()
        yBytes[31] = (yBytes[31].toInt() and 0x7f).toByte()
        val y = fromLittleEndian(yBytes)
        if (y >= P) return null
        val x = recoverX(y, signBit) ?: return null
        val point = Point(x, y)
        return if (isOnCurve(point)) point else null
    }

    fun isOnCurve(point: Point): Boolean {
        val x2 = point.x.multiply(point.x).mod(P)
        val y2 = point.y.multiply(point.y).mod(P)
        val left = y2.subtract(x2).mod(P)
        val right = BigInteger.ONE.add(D.multiply(x2).multiply(y2)).mod(P)
        return left == right
    }

    /** x25519_sc_reduce: số little-endian 64 byte rút gọn mod l. */
    fun reduceWide(bytes64: ByteArray): BigInteger {
        require(bytes64.size == 64) { "sc_reduce cần 64 byte" }
        return fromLittleEndian(bytes64).mod(ORDER)
    }

    private fun recoverX(y: BigInteger, signBit: Boolean): BigInteger? {
        val y2 = y.multiply(y).mod(P)
        val u = y2.subtract(BigInteger.ONE).mod(P)
        val v = D.multiply(y2).add(BigInteger.ONE).mod(P)
        if (v.signum() == 0) return null
        val xx = u.multiply(v.modInverse(P)).mod(P)
        // p = 5 (mod 8): x = xx^((p+3)/8), sai dấu thì nhân sqrt(-1).
        var x = xx.modPow(P.add(BigInteger.valueOf(3)).shiftRight(3), P)
        if (x.multiply(x).mod(P) != xx) {
            x = x.multiply(SQRT_M1).mod(P)
        }
        if (x.multiply(x).mod(P) != xx) return null
        if (x.signum() == 0 && signBit) return null
        if (x.testBit(0) != signBit) x = P.subtract(x)
        return x
    }

    private fun fromLittleEndian(bytes: ByteArray): BigInteger {
        var result = BigInteger.ZERO
        for (i in bytes.indices.reversed()) {
            result = result.shiftLeft(8)
                .add(BigInteger.valueOf((bytes[i].toInt() and 0xff).toLong()))
        }
        return result
    }

    private fun toLittleEndian(value: BigInteger, length: Int): ByteArray {
        val out = ByteArray(length)
        var remaining = value
        for (i in 0 until length) {
            out[i] = remaining.and(BigInteger.valueOf(0xff)).toByte()
            remaining = remaining.shiftRight(8)
        }
        return out
    }

    private fun hex(text: String): ByteArray =
        ByteArray(text.length / 2) { i ->
            text.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
}
