package vn.motcham.dieukhien

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context

/**
 * Khởi tạo phần Một Chạm khi đã gộp vào Phòng AI (anh chốt 23/12/2026: một app,
 * hai công tắc riêng + nút tổng). MikaApp gọi [init] trong onCreate; logic lấy
 * nguyên từ App.kt của Một Chạm cũ, bỏ sinh khóa tự động lần đầu — khóa ghép
 * relay phải giữ nguyên khóa cũ của anh (nạp một lần lúc chuyển đổi), sinh khóa
 * mới là Muse mất kết nối.
 */
object MotChamInit {
    fun init(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            ConnectionService.CHANNEL_ID,
            "Kết nối Một Chạm",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Hiện khi Muse đang nối được điện thoại này"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
        runCatching { vn.motcham.dieukhien.bgdisplay.BgAdbKey.init(context) }
        // Đang để bật thì tự nối lại sau khi app bị hệ thống giết/mở lại.
        if (Prefs.isEnabled(context)) runCatching { ConnectionService.start(context) }
    }
}
