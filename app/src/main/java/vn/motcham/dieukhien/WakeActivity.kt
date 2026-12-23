package vn.motcham.dieukhien

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager

/**
 * Màn hình trong suốt chỉ để BẬT SÁNG màn hình khi máy đang tắt đen:
 * setTurnScreenOn + setShowWhenLocked làm Android bật màn hình khóa lên.
 * Hiện xong tự đóng ngay để không che màn hình khóa — bước vuốt mở khóa
 * trong lệnh wake_unlock chạy ngay sau đó trên màn hình khóa thật.
 * Không nhập/đoán mã khóa bảo mật: máy đòi mã/vân tay thì dừng ở đó.
 */
class WakeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        @Suppress("DEPRECATION")
        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
        )
        // Đóng sau 400ms: đủ để hệ thống bật sáng màn hình, không ở lại
        // che màn hình khóa làm vuốt mở khóa không ăn.
        Handler(Looper.getMainLooper()).postDelayed({ finish() }, 400)
    }
}
