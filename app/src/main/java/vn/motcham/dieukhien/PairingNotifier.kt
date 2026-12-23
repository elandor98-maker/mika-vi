package vn.motcham.dieukhien

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.Toast
import vn.motcham.dieukhien.bgdisplay.BgWirelessBootstrap

/**
 * Ghép kiểu Mika (anh chốt 07:23 ngày 18/12/2026): thông báo có ô
 * nhập mã ngay trên thông báo. Anh mở hộp Ghép bằng mã trong Gỡ lỗi
 * Wi-Fi, lướt xuống nhập 6 số vào thông báo là ghép, không cần mở
 * app, không nhập cổng (app tự tìm cổng). Mã chỉ xử lý nội bộ máy:
 * không log, không lưu, không relay/chat.
 */
object PairingNotifier {
    private const val CHANNEL_ID = "motcham_pairing"
    private const val NOTIF_ID = 6601
    const val KEY_CODE = "pairing_code"
    const val ACTION = "vn.motcham.dieukhien.PAIR_CODE"

    fun show(context: Context) {
        val ctx = context.applicationContext
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID, "Ghép chạy ẩn",
                    NotificationManager.IMPORTANCE_HIGH
                )
            )
        }
        val intent = Intent(ctx, PairingCodeReceiver::class.java).setAction(ACTION)
        val pending = PendingIntent.getBroadcast(
            ctx, 6601, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        )
        val remoteInput = RemoteInput.Builder(KEY_CODE)
            .setLabel("Nhập mã 6 số")
            .build()
        val action = Notification.Action.Builder(null, "Nhập mã ghép", pending)
            .addRemoteInput(remoteInput)
            .build()
        val notif = Notification.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Ghép chạy ẩn")
            .setContentText("Lướt xuống, nhập mã 6 số là xong")
            .setOngoing(true)
            .addAction(action)
            .build()
        nm.notify(NOTIF_ID, notif)
    }

    /** Kết quả ghép một dòng rõ ràng, giữ trên thông báo cho anh thấy. */
    fun showResult(context: Context, text: String) {
        val ctx = context.applicationContext
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID, "Ghép chạy ẩn",
                    NotificationManager.IMPORTANCE_HIGH
                )
            )
        }
        nm.notify(
            NOTIF_ID + 1,
            Notification.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle("Ghép chạy ẩn")
                .setContentText(text)
                .setAutoCancel(true)
                .build()
        )
    }

    fun dismiss(context: Context) {
        val nm = context.applicationContext
            .getSystemService(NotificationManager::class.java)
        nm?.cancel(NOTIF_ID)
        nm?.cancel(NOTIF_ID + 1)
    }
}

class PairingCodeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val code = RemoteInput.getResultsFromIntent(intent)
            ?.getCharSequence(PairingNotifier.KEY_CODE)?.toString()?.trim()
        PairingNotifier.dismiss(context)
        if (code.isNullOrEmpty() || code.length != 6 || !code.all { it.isDigit() }) {
            Toast.makeText(context, "Mã chưa đúng, anh nhập lại", Toast.LENGTH_LONG).show()
            PairingNotifier.show(context)
            return
        }
        if (!vn.motcham.dieukhien.bgdisplay.BgAdbKey.hasWifi()) {
            PairingNotifier.showResult(context, "Chưa nối Wi-Fi nhà, anh nối Wi-Fi rồi ghép lại")
            PairingNotifier.show(context)
            return
        }
        PairingNotifier.showResult(context, "Đang ghép…")
        val app = context.applicationContext
        Thread {
            val result = runCatching {
                val bootstrap = BgWirelessBootstrap(app)
                bootstrap.pairManualOnDevice(code, null)
                bootstrap.grantWriteSecureSettingsViaAdb()
                bootstrap.turnOffAndVerify()
            }
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                result.onSuccess {
                    PairingNotifier.dismiss(app)
                }.onFailure { e ->
                    PairingNotifier.showResult(app, friendlyBgError(e))
                    PairingNotifier.show(app)
                }
            }
        }.apply { isDaemon = true; start() }
    }
}
