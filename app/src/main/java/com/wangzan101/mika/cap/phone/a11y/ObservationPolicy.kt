package com.wangzan101.mika.cap.phone.a11y

import android.util.Log
import java.util.concurrent.ConcurrentHashMap

/**
 * Chiến lược quan sát màn hình cho vòng agent (anh chốt 23/12/2026: điều khiển
 * phải nhanh thời gian thực, chụp màn hình đang lâu; quy trình Astra 23/12:
 * đọc dữ liệu cấu trúc trước, nhìn ảnh sau, sự kiện đẩy thay hỏi vòng).
 *
 * Thứ tự ưu tiên, thay chiến lược chỉ sửa ở đây:
 * 1. Cây Trợ năng (node/text/bounds) — quyết định chạm trực tiếp, không ảnh.
 * 2. Chỉ chụp màn hình khi cây không đủ (ít node bấm được có chữ, màn hình vẽ
 *    canvas/game, chữ chỉ có trong ảnh) hoặc caller ép ([decide] force=true) —
 *    khi đó crop vùng cần + nén JPEG thay vì ảnh full mỗi bước.
 * 3. Cache tọa độ nút quen theo (package, text): chỉ dùng lại khi phần tử còn
 *    khớp cây hiện tại (nhãn trùng và điểm cache nằm trong bounds hiện tại),
 *    tuyệt đối không chạm dự đoán mù theo tọa độ cũ.
 *
 * Mọi khâu đo độ trễ ghi log tag [TAG] để biết khâu nào chậm thật.
 */
object ObservationPolicy {
    const val TAG = "PhongAI-Latency"

    /** Cây đủ dùng khi có ít nhất chừng này phần tử bấm được có chữ/mô tả. */
    const val MIN_ACTIONABLE_NODES = 3

    /** Gộp sự kiện dày: chỉ kiểm lại cây khi màn yên ngắn chừng này (ms). */
    const val EVENT_DEBOUNCE_MS = 100L

    /** Trần gộp sự kiện: màn động liên tục vẫn phải kiểm lại sau chừng này (ms). */
    const val EVENT_DEBOUNCE_CAP_MS = 400L

    enum class Strategy { AccessibilityTree, ScreenshotCrop }

    fun decide(actionableNodes: Int, hasWindow: Boolean): Strategy =
        decide(actionableNodes, hasWindow, force = false)

    /** [force]=true là caller ép chụp (vd model bấm tool screenshot, vision locator). */
    fun decide(actionableNodes: Int, hasWindow: Boolean, force: Boolean): Strategy =
        if (!force && hasWindow && actionableNodes >= MIN_ACTIONABLE_NODES) Strategy.AccessibilityTree
        else Strategy.ScreenshotCrop

    /** Ghi quyết định quan sát để đo tỷ lệ bỏ chụp thật trên máy. */
    fun logDecision(strategy: Strategy, actionableNodes: Int, hasWindow: Boolean, force: Boolean) {
        Log.i(TAG, "observe strategy=$strategy actionable=$actionableNodes hasWindow=$hasWindow force=$force")
    }

    /** Cache tọa độ nút quen: khóa package|text chuẩn hoá, giá trị tâm nút. */
    private val tapCache = ConcurrentHashMap<String, Pair<Int, Int>>()

    private fun key(packageName: String?, label: String) = "$packageName|${label.trim().lowercase()}"

    fun cacheTap(packageName: String?, label: String, x: Int, y: Int) {
        if (packageName.isNullOrBlank() || label.isBlank()) return
        if (tapCache.size > 512) tapCache.clear()
        tapCache[key(packageName, label)] = x to y
    }

    fun cachedTap(packageName: String?, label: String): Pair<Int, Int>? =
        if (packageName.isNullOrBlank() || label.isBlank()) null else tapCache[key(packageName, label)]

    fun invalidateTap(packageName: String?, label: String) {
        if (!packageName.isNullOrBlank() && label.isNotBlank()) tapCache.remove(key(packageName, label))
    }

    /**
     * Điểm cache còn khớp phần tử hiện tại không: nằm trong bounds hiện tại của
     * phần tử (nới [slackPx] mỗi phía cho layout xê dịch nhẹ). Ngoài bounds là
     * layout đã đổi — không được chạm theo tọa độ cũ.
     */
    fun cachedMatches(
        cached: Pair<Int, Int>,
        left: Int, top: Int, right: Int, bottom: Int,
        slackPx: Int = 8,
    ): Boolean =
        cached.first in (left - slackPx)..(right + slackPx) &&
            cached.second in (top - slackPx)..(bottom + slackPx)

    inline fun <T> timed(stage: String, block: () -> T): T {
        val start = System.nanoTime()
        try {
            return block()
        } finally {
            Log.i(TAG, "$stage ${(System.nanoTime() - start) / 1_000_000}ms")
        }
    }
}
