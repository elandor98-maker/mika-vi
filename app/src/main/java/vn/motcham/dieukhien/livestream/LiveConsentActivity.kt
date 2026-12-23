package vn.motcham.dieukhien.livestream

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle

/**
 * Màn hình xin phép ghi màn hình (MediaProjection). Android 14+ bắt
 * xin phép lại MỖI phiên và mỗi giấy phép chỉ dùng được một lần —
 * không có đường tắt hợp lệ, nên live_start nào cũng hiện hộp thoại
 * hệ thống này để anh bấm "Bắt đầu ngay" một chạm.
 *
 * Activity trong suốt, không giao diện riêng: mở hộp thoại hệ thống,
 * nhận kết quả, chuyển cho LiveForegroundService rồi tự đóng.
 * Coordinator khai manifest: exported=false, excludeFromRecents=true,
 * theme translucent (giống WakeActivity).
 */
class LiveConsentActivity : Activity() {

    private var launched = false
    private var sessionId: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sessionId = intent?.getStringExtra(EXTRA_SESSION_ID).orEmpty()
        if (savedInstanceState?.getBoolean(STATE_LAUNCHED) == true) {
            // Hệ thống dựng lại activity sau khi hộp thoại đã hiện:
            // không xin phép chồng, chờ kết quả ở onActivityResult.
            launched = true
            return
        }
        requestConsent()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_LAUNCHED, launched)
    }

    private fun requestConsent() {
        if (launched) return
        launched = true
        try {
            val manager = getSystemService(MediaProjectionManager::class.java)
            val captureIntent = if (Build.VERSION.SDK_INT >= 34) {
                // Chỉ ghi toàn bộ màn hình chính, không cho chọn một app
                // lẻ (anh xem màn hình máy, không xem một cửa sổ).
                manager.createScreenCaptureIntent(
                    MediaProjectionConfig.createConfigForDefaultDisplay(),
                )
            } else {
                manager.createScreenCaptureIntent()
            }
            @Suppress("DEPRECATION")
            startActivityForResult(captureIntent, REQUEST_CODE)
        } catch (e: Exception) {
            notifyService(granted = false, resultCode = RESULT_CANCELED, data = null)
            finish()
        }
    }

    @Deprecated("Dùng startActivityForResult để không kéo AndroidX vào app")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_CODE) return
        val granted = resultCode == RESULT_OK && data != null
        notifyService(granted, resultCode, data)
        finish()
    }

    private fun notifyService(granted: Boolean, resultCode: Int, data: Intent?) {
        val intent = Intent(this, LiveForegroundService::class.java).apply {
            action = if (granted) {
                LiveForegroundService.ACTION_GRANTED
            } else {
                LiveForegroundService.ACTION_DENIED
            }
            putExtra(LiveForegroundService.EXTRA_SESSION_ID, sessionId)
            putExtra(LiveForegroundService.EXTRA_RESULT_CODE, resultCode)
            if (data != null) putExtra(LiveForegroundService.EXTRA_PROJECTION_DATA, data)
        }
        try {
            // startForegroundService: service đang FGS thì qua như thường,
            // lỡ bị HyperOS giết giữa lúc xin phép thì dựng lại đúng luật
            // (onStartCommand gọi startForeground ngay).
            startForegroundService(intent)
        } catch (e: Exception) {
            // Service đang chạy foreground nên startService thường qua;
            // nếu bị chặn nền, manager sẽ báo trạng thái chờ qua status.
            LiveStreamManager.noteError("Không chuyển được kết quả xin phép cho dịch vụ: ${e.message}")
        }
    }

    companion object {
        const val EXTRA_SESSION_ID = "session_id"
        private const val REQUEST_CODE = 7411
        private const val STATE_LAUNCHED = "launched"
    }
}
