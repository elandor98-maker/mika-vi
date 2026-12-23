package vn.motcham.dieukhien

import android.content.Context
import android.content.SharedPreferences
import java.security.SecureRandom

/**
 * Lưu bền: địa chỉ máy chủ, khóa ghép nối, ý muốn kết nối của anh.
 * Khóa sinh ngẫu nhiên trên máy ở lần đầu, KHÔNG nằm trong mã nguồn/repo.
 * Cài đè bản mới giữ nguyên khóa (SharedPreferences không bị xóa khi cập nhật).
 */
object Prefs {
    /** Relay mặc định từ 1.1: nối thẳng qua Internet, không cần Tailscale. */
    const val DEFAULT_SERVER = "wss://mot-cham-relay.haohao-chat.workers.dev/phone"

    /** Địa chỉ Tailscale của bản 1.0 — chỉ còn là dự phòng trong cài đặt ẩn. */
    const val LEGACY_SERVER = "ws://100.95.177.90:8765"

    private const val FILE = "mot_cham"
    private const val KEY_SERVER = "server_url"
    private const val KEY_PAIRING = "pairing_key"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_INDICATOR = "control_indicator"
    private const val KEY_IND_X = "indicator_x"
    private const val KEY_IND_Y = "indicator_y"
    private const val KEY_IND_POS_V44 = "indicator_pos_v53"
    private const val KEY_IND_EXPANDED = "indicator_expanded"
    private const val KEY_IND_SCALE = "indicator_scale"
    private const val KEY_PAUSED = "control_paused"
    private const val KEY_PAUSED_AT = "control_paused_at_ms"
    private const val KEY_PAUSED_BY = "control_paused_by"
    private const val KEY_PAUSED_LABEL = "control_paused_label"
    private const val KEY_PENDING_WAKE = "pending_wake_event"
    private const val KEY_MIGRATED_V11 = "migrated_v11"

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun serverUrl(context: Context): String {
        val p = prefs(context)
        var stored = p.getString(KEY_SERVER, null)?.trim()?.takeIf { it.isNotEmpty() }
        if (!p.getBoolean(KEY_MIGRATED_V11, false)) {
            // Bản 1.0 đã lưu sẵn địa chỉ Tailscale mặc định vào Prefs, nên chỉ
            // đổi DEFAULT_SERVER là chưa đủ: di trú một lần sang relay. Địa chỉ
            // anh/Muse đã sửa tay khác mặc định cũ thì giữ nguyên. Khóa ghép
            // nối không đụng tới. Sau di trú, anh vẫn tự đặt lại địa chỉ cũ
            // trong cài đặt ẩn làm dự phòng được.
            if (stored == null || stored == LEGACY_SERVER) stored = DEFAULT_SERVER
            p.edit()
                .putString(KEY_SERVER, stored)
                .putBoolean(KEY_MIGRATED_V11, true)
                .apply()
        }
        return stored ?: DEFAULT_SERVER
    }

    fun setServerUrl(context: Context, url: String) {
        prefs(context).edit().putString(KEY_SERVER, url.trim()).apply()
    }

    /**
     * Khóa ghép nối hiện tại; lần đầu tự sinh rồi lưu bền.
     * App cố ý KHÔNG có đường đổi khóa: khóa phải khớp secret relay +
     * khóa phía VM, đổi một phía là mất kết nối.
     */
    fun pairingKey(context: Context): String {
        val p = prefs(context)
        p.getString(KEY_PAIRING, null)?.takeIf { it.isNotBlank() }?.let { return it }
        val key = generateKey()
        p.edit().putString(KEY_PAIRING, key).apply()
        return key
    }

    /**
     * Nạp khóa ghép relay cũ một lần lúc chuyển đổi sang bản gộp Phòng AI (23/12/2026).
     * Chỉ nạp khi chưa có khóa nào; đã có thì bỏ qua, không ghi đè. Trả true nếu đã nạp.
     */
    fun importPairingKeyIfAbsent(context: Context, key: String): Boolean {
        val p = prefs(context)
        if (!p.getString(KEY_PAIRING, null).isNullOrBlank()) return false
        if (key.isBlank()) return false
        p.edit().putString(KEY_PAIRING, key.trim()).apply()
        return true
    }

    /** Đã có khóa ghép relay lưu sẵn chưa (không sinh khóa mới khi kiểm). */
    fun hasPairingKey(context: Context): Boolean =
        !prefs(context).getString(KEY_PAIRING, null).isNullOrBlank()

    /** Anh đã bấm Kết nối hay chưa — dùng để tự nối lại sau khi khởi động lại máy. */
    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    /** Chỉ báo "Muse đang điều khiển" nổi trên màn hình; mặc định bật. */
    fun indicatorEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_INDICATOR, true)

    fun setIndicatorEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_INDICATOR, enabled).apply()
    }

    /** Vị trí viên chỉ báo anh kéo tới — nhớ qua tắt/mở app, cài đè. */
    fun indicatorPos(context: Context): Pair<Int, Int>? {
        val p = prefs(context)
        // 4.4 (anh bat 20:28): bang mac dinh DUOI man hinh khong che
        // chu; vi tri keo cu o tren bi bo qua mot lan, anh keo lai
        // tu 4.4 thi nho vi tri moi.
        if (!p.getBoolean(KEY_IND_POS_V44, false)) return null
        if (!p.contains(KEY_IND_X)) return null
        return p.getInt(KEY_IND_X, 0) to p.getInt(KEY_IND_Y, 0)
    }

    /** Anh mở rộng bảng thì GIỮ mở qua gửi việc/lệnh/cài đè;
     * chỉ anh tự bấm thu mới thu (anh bắt 19:35 13/12: bảng nhắn
     * tự thu nhỏ). */
    fun indicatorExpanded(context: Context): Boolean =
        prefs(context).getBoolean(KEY_IND_EXPANDED, false)

    fun setIndicatorExpanded(context: Context, expanded: Boolean) {
        prefs(context).edit().putBoolean(KEY_IND_EXPANDED, expanded).apply()
    }

    /** Cỡ bảng anh tự thu/to (chạm giữ đổi cỡ, chụm hai ngón):
     * lưu bền, tắt/mở bảng hay cài đè vẫn đúng cỡ anh chọn,
     * Muse không tự đổi cỡ (anh chốt 22:26 13/12/2026). */
    fun indicatorScale(context: Context): Float =
        prefs(context).getFloat(KEY_IND_SCALE, 1.0f).coerceIn(0.7f, 1.3f)

    fun setIndicatorScale(context: Context, scale: Float) {
        prefs(context).edit()
            .putFloat(KEY_IND_SCALE, scale.coerceIn(0.7f, 1.3f)).apply()
    }

    fun setIndicatorPos(context: Context, x: Int, y: Int) {
        prefs(context).edit().putInt(KEY_IND_X, x).putInt(KEY_IND_Y, y)
            .putBoolean(KEY_IND_POS_V44, true).apply()
    }

    /**
     * Tạm dừng điều khiển (anh phân biệt 13/12/2026: tạm dừng khác
     * đứng khác). Lưu bền để cài đè/khởi động lại app vẫn giữ nguyên
     * trạng thái + việc đang dở; chỉ bấm Tiếp tục mới chạy tiếp.
     */
    fun controlPaused(context: Context): Boolean =
        prefs(context).getBoolean(KEY_PAUSED, false)

    fun controlPausedAtMs(context: Context): Long =
        prefs(context).getLong(KEY_PAUSED_AT, 0L)

    fun controlPausedBy(context: Context): String =
        prefs(context).getString(KEY_PAUSED_BY, "") ?: ""

    fun controlPausedLabel(context: Context): String =
        prefs(context).getString(KEY_PAUSED_LABEL, "") ?: ""

    fun setControlPaused(
        context: Context, paused: Boolean, atMs: Long,
        by: String, label: String
    ) {
        prefs(context).edit()
            .putBoolean(KEY_PAUSED, paused)
            .putLong(KEY_PAUSED_AT, if (paused) atMs else 0L)
            .putString(KEY_PAUSED_BY, if (paused) by else "")
            .putString(KEY_PAUSED_LABEL, if (paused) label else "")
            .apply()
    }

    /**
     * Sự kiện anh bấm Tạm dừng/Tiếp tục chưa gửi được tới Muse
     * (mất mạng lúc bấm): lưu bền, nối lại là gửi ngay để app tự
     * kêu Muse dậy làm tiếp, anh không phải nhắn.
     */
    fun pendingWakeEvent(context: Context): String? =
        prefs(context).getString(KEY_PENDING_WAKE, null)
            ?.takeIf { it.isNotBlank() }

    fun setPendingWakeEvent(context: Context, json: String?) {
        val edit = prefs(context).edit()
        if (json.isNullOrBlank()) edit.remove(KEY_PENDING_WAKE)
        else edit.putString(KEY_PENDING_WAKE, json)
        edit.apply()
    }

    private fun generateKey(): String {
        // 16 byte ngẫu nhiên = 32 ký tự hex, đủ mạnh cho khóa ghép nối một máy.
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
