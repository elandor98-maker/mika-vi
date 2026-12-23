package vn.motcham.dieukhien

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Kho hình mở khóa (2.7): anh dạy hình MỘT LẦN ngay trong app Một Chạm
 * (PatternTeachActivity), hình được mã hóa AES-GCM bằng khóa trong
 * Android Keystore (khóa không rời máy, app khác không đọc được) rồi
 * mới lưu bản mã vào SharedPreferences riêng.
 *
 * Luật cứng:
 * - KHÔNG lệnh relay nào đọc được hình: chỉ có pattern_status trả
 *   has_pattern true/false. Hình chỉ được giải mã tại chỗ trong
 *   wake_unlock_full để vẽ lên lưới khóa của hệ thống.
 * - KHÔNG ghi hình vào log/file/chat/báo cáo ở bất kỳ dạng nào.
 * - Dạy/xóa hình chỉ làm được bằng tay anh trong app, không qua relay.
 */
object PatternVault {

    private const val KEY_ALIAS = "mot_cham_pattern_v1"
    private const val PREFS_FILE = "mot_cham_vault"
    private const val KEY_CIPHER = "pattern_cipher_b64"
    private const val KEY_IV = "pattern_iv_b64"
    private const val KEY_TAUGHT_AT = "pattern_taught_at_ms"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128

    /** Chuẩn hóa hình như Android: nhảy qua ô giữa thì ô giữa tự vào hình. */
    fun normalize(cells: List<Int>): List<Int> {
        val out = ArrayList<Int>()
        for (cell in cells) {
            if (cell !in 0..8 || cell in out) continue
            val last = out.lastOrNull()
            if (last != null) {
                val mid = middleCell(last, cell)
                if (mid != null && mid !in out) out.add(mid)
            }
            out.add(cell)
        }
        return out
    }

    /** Ô nằm giữa hai ô (thẳng hàng/cột/chéo cách 2), không có thì null. */
    fun middleCell(a: Int, b: Int): Int? {
        val ax = a % 3; val ay = a / 3
        val bx = b % 3; val by = b / 3
        val dx = bx - ax; val dy = by - ay
        val straight = (dx == 0 && (dy == 2 || dy == -2)) ||
            (dy == 0 && (dx == 2 || dx == -2)) ||
            ((dx == 2 || dx == -2) && (dy == 2 || dy == -2))
        if (!straight) return null
        return (ay + dy / 2) * 3 + (ax + dx / 2)
    }

    fun isValid(cells: List<Int>): Boolean {
        val normalized = normalize(cells)
        return normalized.size >= 4 && normalized.size == normalized.toSet().size
    }

    fun hasPattern(context: Context): Boolean {
        val p = prefs(context)
        return !p.getString(KEY_CIPHER, null).isNullOrEmpty() &&
            !p.getString(KEY_IV, null).isNullOrEmpty()
    }

    /** Chỉ trạng thái, tuyệt đối không kèm hình/độ dài hình. */
    fun statusJson(context: Context): JSONObject = JSONObject().apply {
        put("has_pattern", hasPattern(context))
        val taughtAt = prefs(context).getLong(KEY_TAUGHT_AT, 0L)
        if (taughtAt > 0) put("taught_at_ms", taughtAt)
        put("storage", "android_keystore_aes_gcm")
    }

    /** Lưu hình anh vừa dạy (đã vẽ 2 lần khớp trong PatternTeachActivity). */
    fun savePattern(context: Context, cells: List<Int>) {
        val normalized = normalize(cells)
        require(normalized.size >= 4) { "Hình phải nối ít nhất 4 điểm" }
        val plain = ByteArray(normalized.size) { normalized[it].toByte() }
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey())
            val encrypted = cipher.doFinal(plain)
            prefs(context).edit()
                .putString(KEY_CIPHER, Base64.encodeToString(encrypted, Base64.NO_WRAP))
                .putString(KEY_IV, Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
                .putLong(KEY_TAUGHT_AT, System.currentTimeMillis())
                .apply()
        } finally {
            plain.fill(0)
        }
    }

    /** Xóa hình đã dạy — chỉ gọi từ tay anh trong app. */
    fun clearPattern(context: Context) {
        prefs(context).edit()
            .remove(KEY_CIPHER)
            .remove(KEY_IV)
            .remove(KEY_TAUGHT_AT)
            .apply()
    }

    /**
     * Giải mã hình tại chỗ cho wake_unlock_full vẽ lên lưới khóa.
     * internal: không lệnh relay nào chạm tới được; kết quả không bao
     * giờ được đưa vào JSON/log. Lỗi giải mã (khóa Keystore mất) trả null.
     */
    internal fun loadPattern(context: Context): List<Int>? {
        val p = prefs(context)
        val cipherB64 = p.getString(KEY_CIPHER, null) ?: return null
        val ivB64 = p.getString(KEY_IV, null) ?: return null
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE, secretKey(),
                GCMParameterSpec(GCM_TAG_BITS, Base64.decode(ivB64, Base64.NO_WRAP))
            )
            val plain = cipher.doFinal(Base64.decode(cipherB64, Base64.NO_WRAP))
            try {
                val cells = plain.map { it.toInt() }
                if (isValid(cells)) normalize(cells) else null
            } finally {
                plain.fill(0)
            }
        }.getOrNull()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let {
            return it.secretKey
        }
        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore"
        )
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                // Không đòi vân tay/khuôn mặt mỗi lần dùng khóa: mục đích
                // là Muse tự mở máy khi anh vắng. Khóa vẫn nằm trong
                // Keystore của riêng app này, app khác không dùng được.
                .setUserAuthenticationRequired(false)
                .build()
        )
        return generator.generateKey()
    }
}
