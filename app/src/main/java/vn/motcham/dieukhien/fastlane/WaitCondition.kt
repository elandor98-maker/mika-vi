package vn.motcham.dieukhien.fastlane

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * wait_for tổng quát, event-driven: chờ sự kiện Trợ năng đánh thức rồi mới
 * kiểm tra lại, không poll mù. Poll chỉ là lưới an toàn thưa (mặc định
 * 250ms) phòng sự kiện bị nuốt — vẫn rẻ hơn vòng 120ms của wait_text cũ
 * khi màn hình đứng yên, và phản ứng ngay khi có sự kiện thật.
 *
 * Coordinator nối: ControlAccessibilityService.onAccessibilityEvent ->
 * AccessibilityEventSource.onEvent() (xem FastlaneAdapters.kt), và
 * ScreenProbe bằng hasText/rootInActiveWindow/package + TreeSnapshot.hash.
 */

/** Điều kiện chờ. All/Any lồng được, độ sâu do validator sequence giới hạn. */
sealed interface WaitCondition {
    data class TextPresent(val text: String, val exact: Boolean = false) : WaitCondition
    data class TextAbsent(val text: String, val exact: Boolean = false) : WaitCondition
    /** package foreground khớp đúng, hoặc tiền tố khi [prefix]=true (com.miui.). */
    data class PackageForeground(val pkg: String, val prefix: Boolean = false) : WaitCondition
    /** Hash cây không đổi liên tục trong [stableMs] (màn hình đã yên). */
    data class ScreenStable(val stableMs: Long = 400) : WaitCondition
    data class All(val parts: List<WaitCondition>) : WaitCondition
    data class Any(val parts: List<WaitCondition>) : WaitCondition

    fun describe(): String = when (this) {
        is TextPresent -> "text_present:${text.take(40)}"
        is TextAbsent -> "text_absent:${text.take(40)}"
        is PackageForeground -> "package:$pkg"
        is ScreenStable -> "stable:${stableMs}ms"
        is All -> "all(${parts.joinToString(",") { it.describe() }})"
        is Any -> "any(${parts.joinToString(",") { it.describe() }})"
    }
}

/** Đọc trạng thái màn hình tại chỗ. Mọi hàm phải rẻ và không ném lỗi. */
interface ScreenProbe {
    fun hasText(text: String, exact: Boolean): Boolean
    fun foregroundPackage(): String?
    /** Hash cây rút gọn hiện tại; null khi không đọc được cửa sổ. */
    fun treeHash(): String?
}

/** Nguồn sự kiện "màn hình có thể đã đổi". subscribe trả tay hủy đăng ký. */
fun interface EventSource {
    fun subscribe(listener: () -> Unit): AutoCloseable
}

data class WaitResult(
    val satisfied: Boolean,
    val waitedMs: Long,
    val checks: Int,
    val condition: String,
    val timedOut: Boolean = !satisfied,
) {
    fun toJson(): String =
        "{\"ok\":$satisfied,\"waited_ms\":$waitedMs,\"checks\":$checks," +
            "\"cond\":${JsonMini.esc(condition)}}"
}

class WaitEngine(
    private val probe: ScreenProbe,
    private val events: EventSource? = null,
    private val nanoClock: () -> Long = System::nanoTime,
    /** Lưới an toàn khi không có sự kiện; 0 = chỉ chờ sự kiện + deadline. */
    private val fallbackPollMs: Long = 250,
) {
    /**
     * Chờ tới khi [condition] đúng hoặc hết [timeoutMs] (kẹp 0..60s).
     * [shouldStop] (pause/dừng) được kiểm mỗi lần thức dậy: true -> trả
     * satisfied=false ngay, không chờ hết timeout.
     */
    fun await(
        condition: WaitCondition,
        timeoutMs: Long,
        shouldStop: () -> Boolean = { false },
    ): WaitResult {
        val timeout = timeoutMs.coerceIn(0, 60_000)
        val startNs = nanoClock()
        val deadlineNs = startNs + timeout * 1_000_000
        val stable = StableTracker()
        var checks = 0

        // Latch một-phát: sự kiện tới là countDown; vòng lặp tạo latch mới
        // mỗi lượt chờ để không lỡ sự kiện giữa kiểm tra và chờ (đăng ký
        // listener TRƯỚC lần kiểm tra đầu tiên).
        val latchRef = java.util.concurrent.atomic.AtomicReference(CountDownLatch(1))
        val subscription = events?.subscribe { latchRef.get().countDown() }
        try {
            while (true) {
                checks++
                if (evaluate(condition, stable, nanoClock())) {
                    return WaitResult(true, elapsedMs(startNs), checks, condition.describe())
                }
                if (shouldStop()) {
                    return WaitResult(false, elapsedMs(startNs), checks, condition.describe())
                }
                val remainingMs = (deadlineNs - nanoClock()) / 1_000_000
                if (remainingMs <= 0) {
                    return WaitResult(false, elapsedMs(startNs), checks, condition.describe())
                }
                // ScreenStable cần thức dậy đúng lúc đủ cửa sổ yên kể cả
                // khi không có sự kiện nào (yên = không sự kiện).
                var waitMs = remainingMs
                if (fallbackPollMs > 0) waitMs = minOf(waitMs, fallbackPollMs)
                stable.msUntilStable(condition, nanoClock())?.let {
                    waitMs = minOf(waitMs, it.coerceAtLeast(1))
                }
                val current = latchRef.get()
                if (current.count == 0L) {
                    // Sự kiện đã tới trong lúc kiểm tra: quay lại kiểm ngay.
                    latchRef.set(CountDownLatch(1))
                    continue
                }
                current.await(waitMs, TimeUnit.MILLISECONDS)
                latchRef.set(CountDownLatch(1))
            }
        } finally {
            runCatching { subscription?.close() }
        }
    }

    private fun elapsedMs(startNs: Long): Long = (nanoClock() - startNs) / 1_000_000

    private fun evaluate(c: WaitCondition, stable: StableTracker, nowNs: Long): Boolean =
        when (c) {
            is WaitCondition.TextPresent -> probe.hasText(c.text, c.exact)
            is WaitCondition.TextAbsent -> !probe.hasText(c.text, c.exact)
            is WaitCondition.PackageForeground -> {
                val fg = probe.foregroundPackage()
                fg != null && if (c.prefix) fg.startsWith(c.pkg) else fg == c.pkg
            }
            is WaitCondition.ScreenStable -> stable.isStable(c.stableMs, probe.treeHash(), nowNs)
            is WaitCondition.All -> c.parts.all { evaluate(it, stable, nowNs) }
            is WaitCondition.Any -> c.parts.any { evaluate(it, stable, nowNs) }
        }

    /** Theo dõi hash cây: đổi hash là đặt lại đồng hồ yên. */
    private class StableTracker {
        private var lastHash: String? = null
        private var sinceNs: Long = 0L
        private var seen: Boolean = false

        fun isStable(stableMs: Long, hash: String?, nowNs: Long): Boolean {
            if (hash == null) { // không đọc được: coi như chưa yên
                seen = false
                lastHash = null
                return false
            }
            if (!seen || hash != lastHash) {
                seen = true
                lastHash = hash
                sinceNs = nowNs
                return stableMs <= 0
            }
            return (nowNs - sinceNs) / 1_000_000 >= stableMs
        }

        /** Ms còn thiếu để yên (chỉ khi điều kiện chứa ScreenStable ở gốc/All). */
        fun msUntilStable(c: WaitCondition, nowNs: Long): Long? {
            val need = when (c) {
                is WaitCondition.ScreenStable -> c.stableMs
                is WaitCondition.All -> c.parts.filterIsInstance<WaitCondition.ScreenStable>()
                    .maxOfOrNull { it.stableMs }
                else -> null
            } ?: return null
            if (!seen) return need
            val elapsed = (nowNs - sinceNs) / 1_000_000
            return (need - elapsed).coerceAtLeast(0)
        }
    }
}
