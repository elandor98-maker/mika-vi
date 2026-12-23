package vn.motcham.dieukhien.tcpforward

import org.json.JSONObject
import java.security.MessageDigest
import java.util.Base64

/**
 * Giao thức chuyển tiếp TCP qua relay Một Chạm (phía điện thoại).
 * Khớp 1-1 với tcp_forward.py phía VM — sửa một phía phải sửa cả hai.
 *
 * Frame là message JSON text trên kênh relay hiện có (relay chỉ được
 * chứng minh chuyển tiếp JSON nguyên văn; binary opcode 0x2 chưa kiểm
 * chứng qua relay Cloudflare nên KHÔNG dùng). Dữ liệu nhị phân đi
 * base64 trong trường "b64", tối đa CHUNK byte thô mỗi frame.
 *
 * An toàn: frame "open" KHÔNG mang host/port đích — điện thoại chỉ nối
 * 127.0.0.1 tới đúng cổng của phiên (allowlist 1 cổng do lệnh
 * tcp_forward_start cấp, hoặc cổng Gỡ lỗi Wi-Fi app tự bật/tìm ở chế độ
 * auto). Không có đường nào để frame yêu cầu nối LAN/tùy ý = không biến
 * điện thoại thành proxy.
 */
object TcpForwardProtocol {
    const val TYPE = "tcp_fwd"
    const val VERSION = 1
    const val CHUNK = 32 * 1024
    const val WINDOW = 256 * 1024
    const val MAX_STREAMS_CAP = 16
    const val TTL_CAP_S = 2 * 60 * 60
    const val IDLE_TIMEOUT_MS = 300_000L

    /** b64 của CHUNK byte; dài hơn là frame bất thường, bỏ ngay. */
    val MAX_B64_LEN = ((CHUNK + 2) / 3) * 4

    val OPS_FROM_VM = setOf(
        "open", "data", "eof", "close", "window", "ping", "end",
        "ack", "resume"
    )

    /** Relay rớt/đổi mạng: treo phiên giữ adbd trong grace này; hết
     *  grace mới đóng phiên + tắt Gỡ lỗi Wi-Fi. */
    const val SUSPEND_GRACE_MS = 180_000L

    /** Cổng đích hợp lệ: chỉ cổng ephemeral (>=1024), chặn cổng hệ thống. */
    fun isValidTargetPort(port: Int): Boolean = port in 1024..65535

    fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /** So sánh hằng-thời-gian hai bản băm token (chống timing leak). */
    fun tokenMatches(presentedToken: String, storedHashHex: String): Boolean {
        if (presentedToken.isEmpty() || storedHashHex.isEmpty()) return false
        val presentedHash = sha256Hex(presentedToken)
        return MessageDigest.isEqual(
            presentedHash.toByteArray(Charsets.UTF_8),
            storedHashHex.toByteArray(Charsets.UTF_8)
        )
    }

    fun encodeData(raw: ByteArray, length: Int): String =
        Base64.getEncoder().encodeToString(raw.copyOf(length))

    /** null nếu b64 hỏng/quá dài/chunk quá lớn — caller đóng stream. */
    fun decodeData(b64: String?): ByteArray? {
        if (b64 == null || b64.length > MAX_B64_LEN) return null
        val raw = try {
            Base64.getDecoder().decode(b64)
        } catch (e: IllegalArgumentException) {
            return null
        }
        return if (raw.size <= CHUNK) raw else null
    }

    fun frame(sid: String, op: String): JSONObject = JSONObject()
        .put("type", TYPE)
        .put("v", VERSION)
        .put("sid", sid)
        .put("op", op)

    fun isForwardFrame(message: JSONObject): Boolean =
        message.optString("type") == TYPE
}
