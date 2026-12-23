package vn.motcham.dieukhien

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import org.json.JSONObject

/**
 * Nút tắt/bật Trợ năng nhanh (anh chốt 21:53 12/12): bật Trợ năng thì app
 * ngân hàng không cho vào, nên anh bấm một phát là tắt ngay; xong việc
 * ngân hàng bấm phát nữa là bật lại.
 *
 * - Tắt: luôn làm được một chạm. Có WRITE_SECURE_SETTINGS thì ghi thẳng
 *   Settings.Secure; chưa có thì AccessibilityService.disableSelf().
 * - Bật: Android không cho app thường tự bật Trợ năng. Nếu đã cấp
 *   WRITE_SECURE_SETTINGS một lần qua ADB (pm grant) thì ghi thẳng
 *   enabled_accessibility_services, bật một chạm thật. Chưa cấp thì mở
 *   thẳng màn hình cài đặt Trợ năng để anh gạt một cái.
 * - Mọi đường ghi đều giữ nguyên các dịch vụ Trợ năng khác của anh
 *   (Chặn Quảng Cáo, Phòng AI…): chỉ thêm/bớt đúng component của Một Chạm.
 * - Kết nối relay (ConnectionService) không phụ thuộc Trợ năng: tắt Trợ
 *   năng xong Muse vẫn liên lạc được trạng thái, chỉ không điều khiển được.
 */
object AccessibilityToggle {

    enum class Result { DONE, NEEDS_SETTINGS, FAILED }

    fun component(context: Context): ComponentName =
        ComponentName(context, ControlAccessibilityService::class.java)

    /** Trạng thái thật trong cài đặt hệ thống (không đoán theo tiến trình). */
    fun isEnabledInSettings(context: Context): Boolean {
        val mine = component(context)
        return enabledComponents(context).any { it == mine }
    }

    fun hasWriteSecureSettings(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED

    fun statusJson(context: Context): JSONObject {
        val mine = component(context)
        val others = enabledComponents(context).count { it != mine }
        val mineOff = !ControlAccessibilityService.isRunning() && !isEnabledInSettings(context)
        return JSONObject().apply {
            put("accessibility_running", ControlAccessibilityService.isRunning())
            put("accessibility_enabled_setting", isEnabledInSettings(context))
            put("write_secure_settings", hasWriteSecureSettings(context))
            put("other_accessibility_services_enabled", others)
            // Chỉ "sẵn sàng ngân hàng" khi Một Chạm tắt VÀ không còn dịch vụ
            // Trợ năng nào khác đang bật — ngân hàng quét toàn bộ, không
            // riêng Một Chạm. Tùy chọn nhà phát triển là chốt riêng nữa.
            put("banking_ready", mineOff && others == 0)
        }
    }

    /** Tắt một chạm. Trả DONE khi đã tắt thật (kiểm chứng lại cài đặt). */
    fun disable(context: Context): Result {
        val service = ControlAccessibilityService.instance
        if (service != null) {
            // Ưu tiên disableSelf(): hệ thống tự gỡ đúng component của mình,
            // không ghi đè cả danh sách của dịch vụ khác.
            service.disableSelf()
            return Result.DONE
        }
        if (hasWriteSecureSettings(context)) {
            if (writeEnabled(context, enable = false)) return Result.DONE
        }
        // Không chạy + không quyền ghi: nếu cài đặt vẫn còn bật thì cần
        // anh gạt tay trong màn hình Trợ năng.
        return if (isEnabledInSettings(context)) Result.NEEDS_SETTINGS else Result.DONE
    }

    /** Bật một chạm nếu đã cấp WRITE_SECURE_SETTINGS; chưa thì NEEDS_SETTINGS. */
    fun enable(context: Context): Result {
        if (isEnabledInSettings(context) && ControlAccessibilityService.isRunning()) {
            return Result.DONE
        }
        if (hasWriteSecureSettings(context) && writeEnabled(context, enable = true)) {
            return Result.DONE
        }
        return Result.NEEDS_SETTINGS
    }

    /**
     * Ghi enabled_accessibility_services giữ nguyên dịch vụ khác.
     * Chỉ gọi khi đã có WRITE_SECURE_SETTINGS.
     */
    private fun writeEnabled(context: Context, enable: Boolean): Boolean {
        return try {
            val mine = component(context)
            // Giữ nguyên từng entry gốc của dịch vụ khác, kể cả entry lạ
            // không parse được — chỉ thêm/bớt đúng component của Một Chạm.
            val rawEntries = rawEnabledEntries(context)
            val othersBefore = rawEntries.filter {
                ComponentName.unflattenFromString(it) != mine
            }
            val next = othersBefore.toMutableList()
            if (enable) next.add(mine.flattenToString())
            val resolver = context.contentResolver
            val okList = Settings.Secure.putString(
                resolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                next.joinToString(":")
            )
            val okFlag = Settings.Secure.putInt(
                resolver,
                Settings.Secure.ACCESSIBILITY_ENABLED,
                if (next.isEmpty()) 0 else 1
            )
            // Kiểm chứng: trạng thái của mình đúng ý + dịch vụ khác còn nguyên.
            val othersAfter = rawEnabledEntries(context).filter {
                ComponentName.unflattenFromString(it) != mine
            }
            okList && okFlag &&
                isEnabledInSettings(context) == enable &&
                othersAfter == othersBefore
        } catch (_: Exception) {
            false
        }
    }

    private fun rawEnabledEntries(context: Context): List<String> {
        val raw = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        if (raw.isBlank()) return emptyList()
        return raw.split(':').map { it.trim() }.filter { it.isNotEmpty() }
    }

    private fun enabledComponents(context: Context): List<ComponentName> {
        val raw = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        if (raw.isBlank()) return emptyList()
        return raw.split(':').mapNotNull { entry ->
            ComponentName.unflattenFromString(entry.trim())
        }
    }

    /**
     * Intent mở màn hình Trợ năng: chỉ dùng đường công khai
     * ACTION_ACCESSIBILITY_SETTINGS. Deep-link fragment ẩn chưa kiểm chứng
     * trên HyperOS của anh (có thể mở màn trắng) nên không ship mò.
     */
    fun accessibilitySettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
}
