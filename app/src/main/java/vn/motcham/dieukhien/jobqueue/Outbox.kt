package vn.motcham.dieukhien.jobqueue

/**
 * Hộp thư kết quả offline: việc xong lúc mất mạng -> kết quả nằm đây (bền),
 * relay nối lại thì gửi theo thứ tự seq, server ack tới đâu xóa tới đó.
 * Trần dung lượng/tuổi: quá trần bỏ mục cũ nhất và đếm [JobStore.State.droppedOutbox]
 * để báo thật, không âm thầm mất. Payload đã redact + cắt trần kích thước.
 */
data class OutboxEntry(
    val seq: Long,
    val jobId: String,
    /** "job_result" | "job_progress" | ... coordinator mở rộng được. */
    val kind: String,
    val payloadJson: String,
    val createdAtMs: Long,
    var sendAttempts: Int = 0,
    var lastSentAtMs: Long = 0,
) {
    fun toMap(): Map<String, Any?> = linkedMapOf(
        "seq" to seq, "jobId" to jobId, "kind" to kind, "payload" to payloadJson,
        "created" to createdAtMs, "attempts" to sendAttempts, "lastSent" to lastSentAtMs,
    )

    companion object {
        fun fromMap(m: Map<String, Any?>): OutboxEntry = OutboxEntry(
            seq = m.long("seq") ?: throw IllegalArgumentException("outbox thiếu seq"),
            jobId = m.str("jobId") ?: "",
            kind = m.str("kind") ?: "job_result",
            payloadJson = m.str("payload") ?: "{}",
            createdAtMs = m.long("created") ?: 0,
            sendAttempts = m.int("attempts") ?: 0,
            lastSentAtMs = m.long("lastSent") ?: 0,
        )
    }
}

data class OutboxLimits(
    val maxEntries: Int = 500,
    val maxTotalBytes: Int = 2 * 1024 * 1024,
    val maxAgeMs: Long = 7L * 24 * 3600_000,
    val maxPayloadBytes: Int = 64 * 1024,
)

/** Logic thuần trên danh sách entry (engine giữ state + lưu đĩa). */
object OutboxLogic {

    /** Chuẩn bị payload: redact + cắt trần (cắt ở mức JSON string, đánh dấu truncated). */
    fun preparePayload(payloadJson: String, limits: OutboxLimits): String {
        val clean = Redact.json(payloadJson)
        if (clean.toByteArray(Charsets.UTF_8).size <= limits.maxPayloadBytes) return clean
        return MiniJson.write(
            linkedMapOf(
                "truncated" to true,
                "note" to "kết quả vượt trần ${limits.maxPayloadBytes} byte, xem evidence/job_status trên máy",
            )
        )
    }

    /**
     * Thêm entry, áp trần tuổi/số lượng/dung lượng. Trả số mục bị bỏ do trần.
     * Không bao giờ bỏ chính entry vừa thêm trừ khi nó một mình vượt trần byte
     * (payload đã bị cắt trước nên thực tế không xảy ra).
     */
    fun enqueue(state: JobStore.State, entry: OutboxEntry, limits: OutboxLimits, nowMs: Long): Int {
        state.outbox.add(entry)
        var dropped = 0
        // Tuổi: bỏ mục quá hạn (trừ mục vừa thêm).
        val it = state.outbox.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.seq != entry.seq && nowMs - e.createdAtMs > limits.maxAgeMs) { it.remove(); dropped++ }
        }
        while (state.outbox.size > limits.maxEntries) {
            val oldest = state.outbox.firstOrNull { e -> e.seq != entry.seq } ?: break
            state.outbox.remove(oldest); dropped++
        }
        while (totalBytes(state) > limits.maxTotalBytes) {
            val oldest = state.outbox.firstOrNull { e -> e.seq != entry.seq } ?: break
            state.outbox.remove(oldest); dropped++
        }
        state.droppedOutbox += dropped
        return dropped
    }

    fun totalBytes(state: JobStore.State): Int =
        state.outbox.sumOf { it.payloadJson.toByteArray(Charsets.UTF_8).size + 64 }

    /** Mục kế tiếp cần gửi, đúng thứ tự seq. */
    fun peek(state: JobStore.State): OutboxEntry? = state.outbox.minByOrNull { it.seq }

    /** Ack tích lũy: xóa mọi mục seq <= ackSeq. Trả các jobId đã ack (để đánh dấu resultAcked). */
    fun ack(state: JobStore.State, ackSeq: Long): List<String> {
        val acked = state.outbox.filter { it.seq <= ackSeq }.map { it.jobId }
        state.outbox.removeAll { it.seq <= ackSeq }
        return acked
    }
}
