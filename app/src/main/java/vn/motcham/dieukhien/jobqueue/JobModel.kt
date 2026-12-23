package vn.motcham.dieukhien.jobqueue

/**
 * Mô hình việc bền trên máy (tiêu chí 6: mất mạng việc đã giao vẫn tự chạy,
 * có mạng báo kết quả). Thuần JVM, không import Android: coordinator truyền
 * thư mục filesDir vào [JobQueueEngine].
 *
 * Bất biến:
 * - [JobRecord.idempotencyKey] duy nhất trong cửa sổ lưu trữ: gửi lại cùng
 *   khóa (reconnect, relay gửi trùng) trả việc cũ, không chạy trùng.
 * - Chuyển trạng thái chỉ qua [JobStatus.canGoTo]; trạng thái cuối không mở lại.
 * - Args/kết quả đã qua [Redact] trước khi chạm đĩa/log: không PIN/password/token.
 */

enum class JobStatus(val wire: String) {
    QUEUED("queued"), RUNNING("running"), PAUSED("paused"),
    DONE("done"), FAILED("failed"), CANCELLED("cancelled");

    val isTerminal: Boolean get() = this == DONE || this == FAILED || this == CANCELLED

    fun canGoTo(next: JobStatus): Boolean = when (this) {
        QUEUED -> next in setOf(RUNNING, PAUSED, CANCELLED, FAILED) // FAILED: hết deadline khi chờ
        RUNNING -> next in setOf(QUEUED, PAUSED, DONE, FAILED, CANCELLED) // QUEUED: retry/khôi phục
        PAUSED -> next in setOf(QUEUED, CANCELLED, FAILED)
        DONE, FAILED, CANCELLED -> false
    }

    companion object {
        fun fromWire(s: String?): JobStatus =
            entries.firstOrNull { it.wire == s } ?: QUEUED
    }
}

/** Retry có trần: backoff mũ + jitter tất định theo (id, attempt) để test được. */
data class RetryPolicy(
    val maxAttempts: Int = 3,
    val baseDelayMs: Long = 5_000,
    val maxDelayMs: Long = 5 * 60_000,
) {
    init {
        require(maxAttempts in 1..20) { "maxAttempts ngoài trần" }
        require(baseDelayMs in 0..60_000 && maxDelayMs in baseDelayMs..60 * 60_000L) { "delay ngoài trần" }
    }

    /** attempt = lần vừa hỏng (1-based). Trả ms chờ trước lần kế, luôn <= maxDelayMs. */
    fun delayAfterAttempt(jobId: String, attempt: Int): Long {
        var d = baseDelayMs
        repeat((attempt - 1).coerceIn(0, 30)) { d = minOf(maxDelayMs, d * 2) }
        val jitter = if (d == 0L) 0 else (fnv("$jobId#$attempt") % (d / 4 + 1))
        return minOf(maxDelayMs, d + jitter)
    }

    private fun fnv(s: String): Long {
        var h = -3750763034362895579L
        for (c in s) { h = h xor c.code.toLong(); h *= 1099511628211L }
        return h and Long.MAX_VALUE
    }
}

data class JobRecord(
    val id: String,
    val idempotencyKey: String,
    /** Loại việc coordinator đăng ký executor: "sequence" | "bgdisplay" | "tcpforward" | ... */
    val type: String,
    /** Args JSON (đã redact). Executor tự parse theo type. */
    val argsJson: String,
    var status: JobStatus = JobStatus.QUEUED,
    /** Ưu tiên cao chạy trước; hòa thì việc cũ trước (createdAt). */
    val priority: Int = 0,
    /** Việc nặng (màn hình ảo, live...): tối đa 1 việc nặng chạy cùng lúc. */
    val heavy: Boolean = true,
    /** true = chạm màn hình chính của anh; pause của anh chặn cứng loại này. */
    val touchesMainScreen: Boolean = false,
    val createdAtMs: Long,
    var updatedAtMs: Long = createdAtMs,
    /** Hạn chót tuyệt đối; quá hạn khi còn queued/paused -> failed(deadline). 0 = không hạn. */
    val deadlineMs: Long = 0,
    /** Trần thời gian một lần chạy; quá -> yêu cầu dừng hợp tác + watchdog. 0 = không trần. */
    val timeoutMs: Long = 0,
    val retry: RetryPolicy = RetryPolicy(),
    var attempt: Int = 0,
    var nextAttemptAtMs: Long = 0,
    var startedAtMs: Long = 0,
    var finishedAtMs: Long = 0,
    var lastHeartbeatMs: Long = 0,
    /** 0..100, -1 = chưa biết. */
    var progress: Int = -1,
    /** Checkpoint JSON do executor ghi để chạy tiếp sau khi process chết. */
    var checkpointJson: String? = null,
    var resultJson: String? = null,
    /** Metadata bằng chứng: [{kind,path,sha256,size}] — không chứa byte ảnh. */
    var evidenceJson: String? = null,
    var error: String? = null,
    /** Kết quả đã được relay ack (qua outbox) -> không gửi lại sau khôi phục. */
    var resultAcked: Boolean = false,
) {
    fun transition(next: JobStatus, nowMs: Long) {
        require(status.canGoTo(next)) { "chuyển trạng thái trái luật: ${status.wire} -> ${next.wire} (job $id)" }
        status = next
        updatedAtMs = nowMs
        if (next.isTerminal) finishedAtMs = nowMs
    }

    /** Dòng log an toàn: chỉ id/loại/trạng thái, tuyệt đối không args/kết quả. */
    fun logLine(): String = "job $id type=$type status=${status.wire} attempt=$attempt progress=$progress"

    fun toMap(): Map<String, Any?> = linkedMapOf(
        "id" to id, "idem" to idempotencyKey, "type" to type, "args" to argsJson,
        "status" to status.wire, "priority" to priority, "heavy" to heavy,
        "main" to touchesMainScreen, "created" to createdAtMs, "updated" to updatedAtMs,
        "deadline" to deadlineMs, "timeout" to timeoutMs,
        "maxAttempts" to retry.maxAttempts, "baseDelay" to retry.baseDelayMs,
        "maxDelay" to retry.maxDelayMs, "attempt" to attempt,
        "nextAttempt" to nextAttemptAtMs, "started" to startedAtMs,
        "finished" to finishedAtMs, "heartbeat" to lastHeartbeatMs,
        "progress" to progress, "checkpoint" to checkpointJson,
        "result" to resultJson, "evidence" to evidenceJson,
        "error" to error, "acked" to resultAcked,
    )

    companion object {
        fun fromMap(m: Map<String, Any?>): JobRecord = JobRecord(
            id = m.str("id") ?: throw IllegalArgumentException("job thiếu id"),
            idempotencyKey = m.str("idem") ?: m.str("id")!!,
            type = m.str("type") ?: "unknown",
            argsJson = m.str("args") ?: "{}",
            status = JobStatus.fromWire(m.str("status")),
            priority = m.int("priority") ?: 0,
            heavy = m.bool("heavy") ?: true,
            touchesMainScreen = m.bool("main") ?: false,
            createdAtMs = m.long("created") ?: 0,
            updatedAtMs = m.long("updated") ?: 0,
            deadlineMs = m.long("deadline") ?: 0,
            timeoutMs = m.long("timeout") ?: 0,
            retry = RetryPolicy(
                maxAttempts = (m.int("maxAttempts") ?: 3).coerceIn(1, 20),
                baseDelayMs = (m.long("baseDelay") ?: 5_000).coerceIn(0, 60_000),
                maxDelayMs = (m.long("maxDelay") ?: 300_000).coerceIn(0, 3_600_000),
            ),
            attempt = m.int("attempt") ?: 0,
            nextAttemptAtMs = m.long("nextAttempt") ?: 0,
            startedAtMs = m.long("started") ?: 0,
            finishedAtMs = m.long("finished") ?: 0,
            lastHeartbeatMs = m.long("heartbeat") ?: 0,
            progress = m.int("progress") ?: -1,
            checkpointJson = m.str("checkpoint"),
            resultJson = m.str("result"),
            evidenceJson = m.str("evidence"),
            error = m.str("error"),
            resultAcked = m.bool("acked") ?: false,
        )
    }
}

/** Che khóa nhạy cảm trước khi lưu đĩa/log. Đệ quy qua object/array. */
object Redact {
    private val SENSITIVE = Regex(
        "(?i)(pin|password|passwd|pwd|token|secret|otp|pattern|credential|api[_-]?key|authorization|cookie|session)"
    )
    const val MASK = "***"

    /** Nhận JSON text, trả JSON text đã che. JSON hỏng -> trả "{}" (không lưu thô). */
    fun json(text: String): String = try {
        MiniJson.write(walk(MiniJson.parse(text)))
    } catch (e: Exception) {
        "{}"
    }

    fun walk(v: Any?): Any? = when (v) {
        is Map<*, *> -> v.entries.associate { (k, value) ->
            val key = k.toString()
            key to if (SENSITIVE.containsMatchIn(key)) MASK else walk(value)
        }
        is List<*> -> v.map { walk(it) }
        else -> v
    }

    /** Cắt chuỗi lỗi dài + bỏ đoạn trông giống token dài. */
    fun errorText(s: String?): String? = s
        ?.replace(Regex("[A-Za-z0-9_\\-]{32,}"), MASK)
        ?.take(500)
}
