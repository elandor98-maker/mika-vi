package com.wangzan101.mika.core.perf

import kotlin.math.ceil

/**
 * Đo độ trễ tách theo khâu (stage) tại máy, thuần Kotlin, không phụ thuộc Android.
 *
 * Theo quy trình điều khiển nhanh rút từ Astra: tách thời gian từng khâu
 * (tree-read, diff, screenshot, tap, settle...) và báo p50/p95/max/count
 * trước khi tối ưu tiếp, thay vì đoán nút thắt.
 *
 * Giới hạn bộ nhớ: mỗi stage giữ tối đa [capacityPerStage] mẫu gần nhất
 * (ring buffer, mẫu cũ nhất bị đẩy ra), tối đa [maxStages] stage; stage mới
 * vượt trần bị bỏ qua. An toàn đa luồng: mọi truy cập qua một khóa.
 */
class LatencyStats(
    private val capacityPerStage: Int = DEFAULT_CAPACITY_PER_STAGE,
    private val maxStages: Int = DEFAULT_MAX_STAGES,
) {
    init {
        require(capacityPerStage > 0) { "capacityPerStage phải > 0" }
        require(maxStages > 0) { "maxStages phải > 0" }
    }

    /** Thống kê một stage tại thời điểm chụp snapshot; đơn vị ms. */
    data class StageStats(
        val stage: String,
        val count: Int,
        val p50Ms: Double,
        val p95Ms: Double,
        val maxMs: Double,
        val lastMs: Double,
    )

    private val lock = Any()
    private val samples = LinkedHashMap<String, ArrayDeque<Double>>()

    /** Ghi một mẫu [ms] cho [stage]. Mẫu âm/NaN/vô cực bị bỏ qua. */
    fun record(stage: String, ms: Double) {
        if (stage.isEmpty() || !ms.isFinite() || ms < 0.0) return
        synchronized(lock) {
            val ring = samples[stage] ?: run {
                if (samples.size >= maxStages) return
                ArrayDeque<Double>().also { samples[stage] = it }
            }
            ring.addLast(ms)
            while (ring.size > capacityPerStage) ring.removeFirst()
        }
    }

    /** Ghi mẫu từ khoảng [nanos] đo bằng System.nanoTime(). */
    fun recordNanos(stage: String, nanos: Long) = record(stage, nanos / 1_000_000.0)

    /** Chạy [block], ghi thời gian của nó vào [stage] (kể cả khi ném lỗi), trả kết quả của block. */
    suspend fun <T> measure(stage: String, block: suspend () -> T): T = timed(stage, block).first

    /** Như [measure] nhưng trả kèm số ms nguyên của lần chạy này, để gắn vào kết quả của lần gọi đó. */
    suspend fun <T> timed(stage: String, block: suspend () -> T): Pair<T, Long> {
        val start = System.nanoTime()
        try {
            return block() to elapsedMs(stage, start)
        } catch (e: Throwable) {
            elapsedMs(stage, start)
            throw e
        }
    }

    private fun elapsedMs(stage: String, startNanos: Long): Long {
        val nanos = System.nanoTime() - startNanos
        recordNanos(stage, nanos)
        return nanos / 1_000_000
    }

    /** Thống kê của một stage, null khi chưa có mẫu nào. */
    fun stats(stage: String): StageStats? = synchronized(lock) {
        samples[stage]?.takeIf { it.isNotEmpty() }?.let { summarize(stage, it) }
    }

    /** Thống kê mọi stage đã có mẫu, theo thứ tự stage xuất hiện lần đầu. */
    fun snapshot(): List<StageStats> = synchronized(lock) {
        samples.entries.filter { it.value.isNotEmpty() }.map { (stage, ring) -> summarize(stage, ring) }
    }

    /** Snapshot dạng text gọn, mỗi stage một dòng: `tree-read count=12 p50=8.0ms p95=21.0ms max=30.0ms`. */
    fun snapshotText(): String = snapshot().joinToString("\n") { s ->
        "${s.stage} count=${s.count} p50=${fmt(s.p50Ms)}ms p95=${fmt(s.p95Ms)}ms max=${fmt(s.maxMs)}ms"
    }

    /** Snapshot dạng JSON gọn một dòng, tự dựng chuỗi để không kéo thêm phụ thuộc. */
    fun snapshotJson(): String = snapshot().joinToString(",", prefix = "[", postfix = "]") { s ->
        "{\"stage\":${jsonString(s.stage)},\"count\":${s.count}," +
            "\"p50Ms\":${fmt(s.p50Ms)},\"p95Ms\":${fmt(s.p95Ms)},\"maxMs\":${fmt(s.maxMs)},\"lastMs\":${fmt(s.lastMs)}}"
    }

    fun clear() = synchronized(lock) { samples.clear() }

    private fun summarize(stage: String, ring: ArrayDeque<Double>): StageStats {
        val sorted = ring.sorted()
        return StageStats(
            stage = stage,
            count = sorted.size,
            p50Ms = percentile(sorted, 50.0),
            p95Ms = percentile(sorted, 95.0),
            maxMs = sorted.last(),
            lastMs = ring.last(),
        )
    }

    companion object {
        const val DEFAULT_CAPACITY_PER_STAGE = 256
        const val DEFAULT_MAX_STAGES = 32

        /** Percentile nearest-rank trên danh sách đã sắp xếp tăng dần: p50 của 1..100 là 50, p95 là 95. */
        internal fun percentile(sorted: List<Double>, p: Double): Double {
            require(sorted.isNotEmpty()) { "percentile cần ít nhất một mẫu" }
            val rank = ceil(p / 100.0 * sorted.size).toInt().coerceIn(1, sorted.size)
            return sorted[rank - 1]
        }

        private fun fmt(v: Double): String = "%.1f".format(java.util.Locale.US, v)

        private fun jsonString(s: String): String = buildString {
            append('"')
            for (c in s) when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
            }
            append('"')
        }
    }
}
