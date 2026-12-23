package vn.motcham.dieukhien.bgdisplay

import android.util.Base64
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Giao thức app ↔ helper shell.
 *
 * Bắt tay: app sinh bí mật một lần 32 byte + nonce phiên. Nonce đi trên
 * argv (không nhạy cảm), bí mật chỉ đi dòng đầu tiên của stdin. Helper
 * chứng minh đã nhận đúng bí mật bằng HMAC(bí mật, "hello:"+nonce) trong
 * dòng hello đầu tiên trên stdout — app đối chiếu trước khi tin kênh.
 *
 * Sau bắt tay, mọi dòng là phong bì {"mac": "...", "payload": "..."} trong
 * đó payload là chuỗi JSON gốc và mac = HMAC-SHA256(bí mật, payload).
 * Ký trên chuỗi gốc, không ký trên JSON đã parse, nên không cần chuẩn hóa
 * JSON. Mỗi payload có "seq" tăng dần một chiều; seq lặp/lùi bị từ chối
 * (chống phát lại nếu kênh bị chèn dòng).
 *
 * Lệnh nội bộ (không phải lệnh công khai bg_*):
 *  ping | create_display | open_app | screenshot | release_display |
 *  status | shutdown
 * Phản hồi: {"seq":n, "ok":bool, "result":{...}} hoặc
 *           {"seq":n, "ok":false, "error_code":..., "error":..., "suggestion":...}
 */
object BgProtocol {
    const val VERSION = 1
    const val HELLO_PREFIX = "motcham-bg-hello:"
    const val HANDOFF_PREFIX = "motcham-bg-handoff:"

    fun newSecret(): ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) }

    fun newNonce(): String {
        val b = ByteArray(16).also { SecureRandom().nextBytes(it) }
        return Base64.encodeToString(b, Base64.NO_WRAP or Base64.URL_SAFE)
    }

    fun secretToWire(secret: ByteArray): String =
        Base64.encodeToString(secret, Base64.NO_WRAP)

    fun secretFromWire(wire: String): ByteArray? = try {
        Base64.decode(wire.trim(), Base64.NO_WRAP).takeIf { it.size >= 16 }
    } catch (e: Exception) {
        null
    }

    fun hmacHex(secret: ByteArray, data: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        val out = mac.doFinal(data.toByteArray(Charsets.UTF_8))
        return out.joinToString("") { "%02x".format(it) }
    }

    fun helloProof(secret: ByteArray, nonce: String): String =
        hmacHex(secret, HELLO_PREFIX + nonce)

    fun handoffProof(secret: ByteArray, nonce: String): String =
        hmacHex(secret, HANDOFF_PREFIX + nonce)

    fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(
            a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8)
        )

    /** Bọc một payload JSON thành dòng phong bì có MAC. */
    fun seal(secret: ByteArray, payload: JSONObject): String {
        val raw = payload.toString()
        return JSONObject().apply {
            put("mac", hmacHex(secret, raw))
            put("payload", raw)
        }.toString()
    }

    /** Mở phong bì, kiểm MAC hằng-thời-gian. Sai MAC = null (không phân biệt lý do). */
    fun open(secret: ByteArray, line: String): JSONObject? {
        return try {
            val env = JSONObject(line)
            val raw = env.optString("payload", "")
            val mac = env.optString("mac", "")
            if (raw.isEmpty() || mac.isEmpty()) return null
            if (!constantTimeEquals(mac, hmacHex(secret, raw))) return null
            JSONObject(raw)
        } catch (e: Exception) {
            null
        }
    }
}

/** Theo dõi seq một chiều: chỉ chấp nhận tăng dần. */
class SeqGuard {
    @Volatile private var last = 0L

    @Synchronized
    fun accept(seq: Long): Boolean {
        if (seq <= last) return false
        last = seq
        return true
    }

    fun lastSeen(): Long = last
}
