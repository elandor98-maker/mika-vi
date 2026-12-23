package com.wangzan101.mika.cap.phone.a11y

import android.util.Log

/**
 * Chiến lược quan sát màn hình cho vòng agent (anh chốt 23/12/2026: điều khiển
 * phải nhanh thời gian thực, chụp màn hình đang lâu).
 *
 * Thứ tự ưu tiên, thay chiến lược chỉ sửa ở đây:
 * 1. Cây Trợ năng (node/text/bounds) — quyết định chạm trực tiếp, không ảnh.
 * 2. Chỉ chụp màn hình khi cây không đủ (ít node bấm được, màn hình vẽ canvas/game,
 *    chữ chỉ có trong ảnh) — khi đó crop vùng cần + diff thay vì ảnh full mỗi bước.
 * 3. Cache tọa độ nút quen theo (package, text) để chạm ngay không đọc lại cây.
 *
 * Mọi khâu đo độ trễ ghi log tag [TAG] để biết khâu nào chậm thật.
 */
object ObservationPolicy {
    const val TAG = "PhongAI-Latency"

    /** Cây đủ dùng khi có ít nhất chừng này phần tử bấm được có chữ/mô tả. */
    const val MIN_ACTIONABLE_NODES = 3

    enum class Strategy { AccessibilityTree, ScreenshotCrop }

    fun decide(actionableNodes: Int, hasWindow: Boolean): Strategy =
        if (hasWindow && actionableNodes >= MIN_ACTIONABLE_NODES) Strategy.AccessibilityTree
        else Strategy.ScreenshotCrop

    /** Cache tọa độ nút quen: khóa package|text chuẩn hoá, giá trị tâm nút. */
    private val tapCache = HashMap<String, Pair<Int, Int>>()

    fun cacheTap(packageName: String?, label: String, x: Int, y: Int) {
        if (packageName.isNullOrBlank() || label.isBlank()) return
        if (tapCache.size > 512) tapCache.clear()
        tapCache["$packageName|${label.trim().lowercase()}"] = x to y
    }

    fun cachedTap(packageName: String?, label: String): Pair<Int, Int>? =
        tapCache["$packageName|${label.trim().lowercase()}"]

    inline fun <T> timed(stage: String, block: () -> T): T {
        val start = System.nanoTime()
        try {
            return block()
        } finally {
            Log.i(TAG, "$stage ${(System.nanoTime() - start) / 1_000_000}ms")
        }
    }
}
