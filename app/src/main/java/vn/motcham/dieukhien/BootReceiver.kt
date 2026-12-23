package vn.motcham.dieukhien

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Máy khởi động lại / app vừa cập nhật: nếu anh đang để Kết nối thì
 * tự nối lại, anh không phải mở app bấm lại.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (!Prefs.isEnabled(context)) return
        runCatching { ConnectionService.start(context) }
    }
}
