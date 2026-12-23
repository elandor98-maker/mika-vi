package vn.motcham.dieukhien

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArrayList

/** Version thật của bản đang chạy, đọc từ package — không ghi cứng. */
object AppVersion {
    @Volatile private var cached: Pair<String, Long>? = null

    fun get(context: Context): Pair<String, Long> {
        cached?.let { return it }
        val info = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0)
        }.getOrNull()
        val version = (info?.versionName ?: "?") to
            (if (Build.VERSION.SDK_INT >= 28) info?.longVersionCode ?: 0L
             else @Suppress("DEPRECATION") (info?.versionCode?.toLong() ?: 0L))
        cached = version
        return version
    }
}

enum class LinkState { DISCONNECTED, CONNECTING, CONNECTED }

/**
 * Trạng thái kết nối dùng chung giữa dịch vụ nền và màn hình chính.
 * CONNECTED chỉ khi máy chủ đã trả hello_ok (khóa đúng), không phải mới mở socket.
 */
object ConnectionState {
    @Volatile var state: LinkState = LinkState.DISCONNECTED
        private set
    @Volatile var detail: String = "Đang kết nối…"
        private set

    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun update(newState: LinkState, newDetail: String) {
        state = newState
        detail = newDetail
        // Báo cho giao diện trên luồng chính.
        mainHandler.post { listeners.forEach { runCatching { it() } } }
    }

    fun addListener(listener: () -> Unit) { listeners.add(listener) }
    fun removeListener(listener: () -> Unit) { listeners.remove(listener) }
}
