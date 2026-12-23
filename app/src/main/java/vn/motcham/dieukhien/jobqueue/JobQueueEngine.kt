package vn.motcham.dieukhien.jobqueue

import java.io.File
import java.util.UUID

/**
 * Adapter thực thi: coordinator đăng ký theo type.
 * - "sequence"   -> CommandExecutor.runSequence (fastlane)
 * - "bgdisplay"  -> BgDisplayManager/helper màn hình ảo
 * - "tcpforward" -> TcpForwardSession
 * Executor chạy trên thread của coordinator, PHẢI kiểm ctx.shouldStop() tại
 * mỗi bước/checkpoint (pause của anh + hủy + timeout đều qua đường này) và
 * gọi ctx.heartbeat()/checkpoint() để watchdog + khôi phục sau process chết.
 */
fun interface JobExecutor {
    fun execute(job: JobRecord, ctx: JobContext): JobOutcome
}

sealed class JobOutcome {
    data class Done(val resultJson: String = "{}", val evidenceJson: String? = null) : JobOutcome()
    /** Hỏng tạm thời (mất mạng giữa chừng, app chưa sẵn sàng): retry theo backoff có trần. */
    data class Retryable(val error: String) : JobOutcome()
    data class Fatal(val error: String) : JobOutcome()
    /** Executor tự dừng tại checkpoint (thường vì ctx.shouldStop() do pause). */
    data class Paused(val checkpointJson: String? = null) : JobOutcome()
}

interface JobContext {
    /** true khi anh pause (theo PausePolicy), bị hủy, hoặc quá timeout. */
    fun shouldStop(): Boolean
    fun stopReason(): String? // "paused" | "cancelled" | "timeout" | null
    fun heartbeat()
    /** Ghi tiến độ + checkpoint bền ngay (sống qua process chết). */
    fun checkpoint(progress: Int, checkpointJson: String?)
}

data class SubmitRequest(
    val type: String,
    val argsJson: String = "{}",
    /** Khóa chống trùng do phía gửi cấp; null -> engine sinh (không chống trùng được). */
    val idempotencyKey: String? = null,
    val priority: Int = 0,
    val heavy: Boolean = true,
    val touchesMainScreen: Boolean = false,
    val deadlineMs: Long = 0,
    val timeoutMs: Long = 0,
    val retry: RetryPolicy = RetryPolicy(),
)

/**
 * Engine hàng đợi bền + outbox. Mọi thao tác synchronized, lưu đĩa sau mỗi
 * thay đổi trạng thái quan trọng. Coordinator vòng lặp:
 *   while (true) { engine.tick(now, userPaused); val ran = engine.runOnce(now, userPaused); if (!ran) sleep }
 * và khi relay nối: drain outbox bằng [peekOutbox]/[markOutboxSent]/[ackOutbox].
 *
 * Khôi phục lúc tạo (app/process chết, reboot): running -> queued chạy lại từ
 * checkpoint (attempt đã đếm, còn trần retry mới chạy; hết trần -> failed),
 * kết quả terminal chưa ack mà thiếu trong outbox -> đưa lại vào outbox.
 * Chống chạy trùng: idempotencyKey + trạng thái cuối không mở lại + ack bền.
 */
class JobQueueEngine(
    dir: File,
    private val executors: Map<String, JobExecutor>,
    private val config: SchedulerConfig = SchedulerConfig(),
    private val outboxLimits: OutboxLimits = OutboxLimits(),
    private val terminalRetentionMs: Long = 7L * 24 * 3600_000,
    private val maxTerminalKept: Int = 1000,
    private val idGen: () -> String = { UUID.randomUUID().toString() },
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val store = JobStore(dir)
    private val state: JobStore.State = store.load()
    /** Cờ dừng hợp tác theo jobId: "paused" | "cancelled" | "timeout". */
    private val stopFlags = mutableMapOf<String, String>()
    val recoveredFromBackup: Boolean get() = store.recoveredFromBackup

    init {
        recover(clock())
    }

    // ---------- khôi phục ----------
    @Synchronized
    private fun recover(nowMs: Long) {
        var changed = false
        for (job in state.jobs) {
            if (job.status == JobStatus.RUNNING) {
                // Process chết giữa chừng: chạy lại từ checkpoint nếu còn trần.
                if (job.attempt < job.retry.maxAttempts) {
                    job.transition(JobStatus.QUEUED, nowMs)
                    job.nextAttemptAtMs = nowMs
                    job.error = "khôi phục sau khi process chết, chạy lại từ checkpoint"
                } else {
                    job.transition(JobStatus.FAILED, nowMs)
                    job.error = "process chết ở lần chạy cuối, hết trần retry"
                    enqueueResultLocked(job, nowMs)
                }
                changed = true
            }
            // Kết quả cuối chưa ack mà outbox thiếu (chết giữa chừng ghi) -> đưa lại.
            if (job.status.isTerminal && !job.resultAcked &&
                state.outbox.none { it.jobId == job.id && it.kind == "job_result" }
            ) {
                enqueueResultLocked(job, nowMs)
                changed = true
            }
        }
        if (changed) persistLocked()
    }

    // ---------- submit / cancel / pause ----------
    /** Gửi việc; trùng idempotencyKey -> trả việc cũ (created=false), không chạy trùng. */
    @Synchronized
    fun submit(req: SubmitRequest, nowMs: Long = clock()): Pair<JobRecord, Boolean> {
        val key = req.idempotencyKey?.takeIf { it.isNotBlank() } ?: idGen()
        state.jobs.firstOrNull { it.idempotencyKey == key }?.let { return it to false }
        val job = JobRecord(
            id = idGen(), idempotencyKey = key, type = req.type,
            argsJson = Redact.json(req.argsJson), priority = req.priority,
            heavy = req.heavy, touchesMainScreen = req.touchesMainScreen,
            createdAtMs = nowMs, deadlineMs = req.deadlineMs,
            timeoutMs = req.timeoutMs, retry = req.retry,
        )
        state.jobs.add(job)
        pruneTerminalLocked(nowMs)
        persistLocked()
        return job to true
    }

    @Synchronized
    fun cancel(jobId: String, nowMs: Long = clock()): JobRecord? {
        val job = byId(jobId) ?: return null
        when (job.status) {
            JobStatus.QUEUED, JobStatus.PAUSED -> {
                job.transition(JobStatus.CANCELLED, nowMs)
                job.error = "đã hủy trước khi chạy"
                enqueueResultLocked(job, nowMs)
                persistLocked()
            }
            JobStatus.RUNNING -> stopFlags[jobId] = "cancelled" // executor dừng hợp tác
            else -> Unit // đã kết thúc: hủy là no-op, giữ nguyên kết quả
        }
        return job
    }

    /** Anh bấm Tiếp tục: việc paused quay lại queued. (Pause vào qua tick/runOnce userPaused.) */
    @Synchronized
    fun resumePaused(nowMs: Long = clock()): Int {
        var n = 0
        for (job in state.jobs) {
            if (job.status == JobStatus.PAUSED) {
                job.transition(JobStatus.QUEUED, nowMs)
                job.nextAttemptAtMs = nowMs
                n++
            }
        }
        if (n > 0) persistLocked()
        return n
    }

    // ---------- vòng chạy ----------
    /**
     * Bảo trì định kỳ: deadline việc chờ, timeout việc chạy, watchdog heartbeat.
     * Coordinator gọi mỗi ~5-10s kể cả khi không có việc mới.
     */
    @Synchronized
    fun tick(nowMs: Long = clock(), userPaused: Boolean = false) {
        var changed = false
        for (job in Scheduler.expiredWaiting(state.jobs, nowMs)) {
            job.transition(JobStatus.FAILED, nowMs)
            job.error = "quá deadline khi đang chờ"
            enqueueResultLocked(job, nowMs)
            changed = true
        }
        for (job in Scheduler.timedOutRunning(state.jobs, nowMs)) {
            if (stopFlags[job.id] == null) stopFlags[job.id] = "timeout"
        }
        if (userPaused) {
            for (job in state.jobs) {
                if (Scheduler.shouldPauseRunning(job, true, config) && stopFlags[job.id] == null) {
                    stopFlags[job.id] = "paused"
                }
            }
        }
        // Watchdog: running mất heartbeat -> coi như treo, retry/failed theo trần.
        // Thread executor thật có thể còn kẹt: coordinator chịu trách nhiệm
        // không chạy trùng type nặng khi thread cũ chưa thoát (xem báo cáo E).
        for (job in Scheduler.staleRunning(state.jobs, nowMs, config)) {
            stopFlags.remove(job.id)
            if (job.attempt < job.retry.maxAttempts) {
                job.transition(JobStatus.QUEUED, nowMs)
                job.nextAttemptAtMs = nowMs + job.retry.delayAfterAttempt(job.id, job.attempt)
                job.error = "watchdog: mất heartbeat, xếp chạy lại"
            } else {
                job.transition(JobStatus.FAILED, nowMs)
                job.error = "watchdog: mất heartbeat ở lần chạy cuối"
                enqueueResultLocked(job, nowMs)
            }
            changed = true
        }
        if (changed) persistLocked()
    }

    /**
     * Chạy MỘT việc được scheduler chọn, đồng bộ trên thread gọi.
     * Trả true nếu có việc đã chạy (coordinator gọi tiếp ngay), false nếu rảnh
     * (coordinator ngủ ngắn rồi tick lại). Muốn song song: nhiều thread cùng
     * gọi runOnce — scheduler + synchronized giữ trần nặng/song song.
     */
    fun runOnce(nowMs: Long = clock(), userPaused: Boolean = false): Boolean {
        val job: JobRecord
        val executor: JobExecutor
        synchronized(this) {
            tick(nowMs, userPaused)
            val picked = Scheduler.pickNext(state.jobs, nowMs, userPaused, config)
                .firstOrNull() ?: return false
            job = picked
            executor = executors[job.type] ?: run {
                job.transition(JobStatus.FAILED, nowMs)
                job.error = "không có executor cho type=${job.type}"
                enqueueResultLocked(job, nowMs)
                persistLocked()
                return true
            }
            job.transition(JobStatus.RUNNING, nowMs)
            job.attempt += 1
            job.startedAtMs = nowMs
            job.lastHeartbeatMs = nowMs
            stopFlags.remove(job.id)
            persistLocked() // bền TRƯỚC khi chạy: chết giữa chừng vẫn khôi phục được
        }

        val ctx = object : JobContext {
            override fun shouldStop(): Boolean = synchronized(this@JobQueueEngine) {
                stopFlags[job.id] != null ||
                    (job.timeoutMs > 0 && clock() - job.startedAtMs > job.timeoutMs)
            }
            override fun stopReason(): String? = synchronized(this@JobQueueEngine) {
                stopFlags[job.id]
                    ?: if (job.timeoutMs > 0 && clock() - job.startedAtMs > job.timeoutMs) "timeout" else null
            }
            override fun heartbeat() {
                synchronized(this@JobQueueEngine) { job.lastHeartbeatMs = clock() }
            }
            override fun checkpoint(progress: Int, checkpointJson: String?) {
                synchronized(this@JobQueueEngine) {
                    job.progress = progress.coerceIn(0, 100)
                    if (checkpointJson != null) job.checkpointJson = Redact.json(checkpointJson)
                    job.lastHeartbeatMs = clock()
                    job.updatedAtMs = clock()
                    persistLocked()
                }
            }
        }

        val outcome = try {
            executor.execute(job, ctx)
        } catch (e: Exception) {
            JobOutcome.Retryable("executor ném lỗi: ${e.javaClass.simpleName}: ${e.message}")
        }

        synchronized(this) {
            val now = clock()
            val stop = stopFlags.remove(job.id)
            // Watchdog có thể đã chuyển trạng thái trong lúc executor kẹt: không ghi đè.
            if (job.status != JobStatus.RUNNING) return true
            when {
                stop == "cancelled" -> {
                    job.transition(JobStatus.CANCELLED, now)
                    job.error = "đã hủy khi đang chạy"
                    enqueueResultLocked(job, now)
                }
                stop == "paused" || outcome is JobOutcome.Paused -> {
                    if (outcome is JobOutcome.Paused && outcome.checkpointJson != null) {
                        job.checkpointJson = Redact.json(outcome.checkpointJson)
                    }
                    job.attempt -= 1 // pause không tính là một lần hỏng
                    job.transition(JobStatus.PAUSED, now)
                }
                stop == "timeout" -> failOrRetryLocked(job, "quá timeout ${job.timeoutMs}ms", now)
                outcome is JobOutcome.Done -> {
                    job.resultJson = Redact.json(outcome.resultJson)
                    job.evidenceJson = outcome.evidenceJson?.let { Redact.json(it) }
                    job.progress = 100
                    job.error = null
                    job.transition(JobStatus.DONE, now)
                    enqueueResultLocked(job, now)
                }
                outcome is JobOutcome.Retryable -> failOrRetryLocked(job, outcome.error, now)
                outcome is JobOutcome.Fatal -> {
                    job.error = Redact.errorText(outcome.error)
                    job.transition(JobStatus.FAILED, now)
                    enqueueResultLocked(job, now)
                }
            }
            persistLocked()
        }
        return true
    }

    private fun failOrRetryLocked(job: JobRecord, error: String, nowMs: Long) {
        job.error = Redact.errorText(error)
        if (job.attempt < job.retry.maxAttempts) {
            job.transition(JobStatus.QUEUED, nowMs)
            job.nextAttemptAtMs = nowMs + job.retry.delayAfterAttempt(job.id, job.attempt)
        } else {
            job.transition(JobStatus.FAILED, nowMs)
            enqueueResultLocked(job, nowMs)
        }
    }

    // ---------- outbox / relay ----------
    private fun enqueueResultLocked(job: JobRecord, nowMs: Long) {
        val payload = MiniJson.write(
            linkedMapOf(
                "jobId" to job.id, "idem" to job.idempotencyKey, "type" to job.type,
                "status" to job.status.wire, "attempt" to job.attempt,
                "progress" to job.progress, "error" to job.error,
                "result" to job.resultJson?.let { runCatching { MiniJson.parse(it) }.getOrNull() },
                "evidence" to job.evidenceJson?.let { runCatching { MiniJson.parse(it) }.getOrNull() },
                "createdAt" to job.createdAtMs, "finishedAt" to job.finishedAtMs,
            )
        )
        val entry = OutboxEntry(
            seq = state.nextSeq++, jobId = job.id, kind = "job_result",
            payloadJson = OutboxLogic.preparePayload(payload, outboxLimits),
            createdAtMs = nowMs,
        )
        OutboxLogic.enqueue(state, entry, outboxLimits, nowMs)
    }

    /** Mục kế cần gửi qua relay (đúng thứ tự). Null = hộp thư trống. */
    @Synchronized
    fun peekOutbox(): OutboxEntry? = OutboxLogic.peek(state)

    @Synchronized
    fun markOutboxSent(seq: Long, nowMs: Long = clock()) {
        state.outbox.firstOrNull { it.seq == seq }?.let {
            it.sendAttempts += 1
            it.lastSentAtMs = nowMs
            persistLocked()
        }
    }

    /** Server ack tích lũy tới seq: xóa khỏi hộp thư, đánh dấu job đã ack (không gửi lại). */
    @Synchronized
    fun ackOutbox(ackSeq: Long): Int {
        val ackedJobIds = OutboxLogic.ack(state, ackSeq)
        for (job in state.jobs) if (job.id in ackedJobIds) job.resultAcked = true
        if (ackedJobIds.isNotEmpty()) persistLocked()
        return ackedJobIds.size
    }

    // ---------- truy vấn ----------
    @Synchronized
    fun byId(jobId: String): JobRecord? = state.jobs.firstOrNull { it.id == jobId }

    @Synchronized
    fun list(status: JobStatus? = null, limit: Int = 100): List<JobRecord> =
        state.jobs.filter { status == null || it.status == status }
            .sortedByDescending { it.createdAtMs }.take(limit.coerceIn(1, 1000))

    @Synchronized
    fun outboxStatus(): Map<String, Any?> = linkedMapOf(
        "pending" to state.outbox.size,
        "bytes" to OutboxLogic.totalBytes(state),
        "oldestSeq" to OutboxLogic.peek(state)?.seq,
        "nextSeq" to state.nextSeq,
        "dropped" to state.droppedOutbox,
        "recoveredFromBackup" to recoveredFromBackup,
    )

    private fun pruneTerminalLocked(nowMs: Long) {
        val terminal = state.jobs.filter { it.status.isTerminal }
            .sortedByDescending { it.finishedAtMs }
        val keep = terminal.filter { nowMs - it.finishedAtMs <= terminalRetentionMs }
            .take(maxTerminalKept).map { it.id }.toSet()
        state.jobs.removeAll { it.status.isTerminal && it.id !in keep }
    }

    private fun persistLocked() = store.save(state)
}
