package vn.motcham.dieukhien

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.PowerManager
import android.provider.Settings
import org.json.JSONObject

/**
 * Trạng thái quyền thật của chính Một Chạm (lệnh permissions_status, 2.5).
 * Không cần Trợ năng, chạy cả chế độ ngân hàng. Lấp chỗ check_permission
 * không thấy được: app-op overlay / cài ứng dụng không rõ nguồn gốc,
 * pin không hạn chế, thông báo. Kèm trạng thái Trợ năng + banking_ready
 * sẵn có và kết quả lượt tự cập nhật gần nhất.
 */
object PermissionsStatus {

    fun statusJson(context: Context): JSONObject {
        val power = context.getSystemService(PowerManager::class.java)
        val notifications = context.getSystemService(NotificationManager::class.java)
        val (versionName, versionCode) = AppVersion.get(context)
        return JSONObject().apply {
            put("version", versionName)
            put("version_code", versionCode)
            put("write_secure_settings", AccessibilityToggle.hasWriteSecureSettings(context))
            put("overlay", Settings.canDrawOverlays(context))
            put(
                "battery_unrestricted",
                power?.isIgnoringBatteryOptimizations(context.packageName) == true
            )
            put(
                "notifications",
                notifications?.areNotificationsEnabled() == true &&
                    context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                    PackageManager.PERMISSION_GRANTED
            )
            put(
                "can_request_package_installs",
                context.packageManager.canRequestPackageInstalls()
            )
            val accessibility = AccessibilityToggle.statusJson(context)
            put("accessibility_status", accessibility)
            put("banking_ready", accessibility.optBoolean("banking_ready"))
            // Đã dạy hình mở khóa trong app hay chưa (chỉ true/false,
            // hình nằm mã hóa Keystore trong máy, không trả ra ngoài).
            put("pattern_taught", PatternVault.hasPattern(context))
            SelfUpdate.lastResultJson(context)?.let { put("last_update_result", it) }
        }
    }
}
