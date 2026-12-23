package vn.motcham.dieukhien.jobqueue

/**
 * API JSON-friendly cho coordinator nối vào CommandExecutor/WsClient:
 * nhận (cmd, argsJsonText) trả JSON text. Coordinator chỉ cần
 * JSONObject(args.toString()) <-> chuỗi, không phải biết schema nội bộ.
 *
 * Lệnh:
 * - job_submit {type, args:{...}, idempotency_key, priority, heavy,
 *               touches_main_screen, deadline_ms, timeout_ms,
 *               max_attempts, base_delay_ms, max_delay_ms}
 *     -> {ok, created, job:{...}}  (created=false = trùng khóa, việc cũ)
 * - job_status {job_id} hoặc {idempotency_key} -> {ok, job} | {ok:false,error}
 * - job_cancel {job_id} -> {ok, job}
 * - job_list   {status?, limit?} -> {ok, jobs:[...]}
 * - job_resume {} -> {ok, resumed}   (anh bấm Tiếp tục)
 * - outbox_status {} -> {ok, pending, bytes, oldestSeq, nextSeq, dropped,...}
 * - outbox_peek {} -> {ok, entry:{seq,jobId,kind,payload,createdAt}|null}
 * - outbox_ack {ack_seq} -> {ok, acked}
 * Payload job không chứa args thô đã redact? Có chứa args ĐÃ redact để phía
 * server đối chiếu; không bao giờ chứa PIN/password/token (Redact lúc submit).
 */
class JobApi(private val engine: JobQueueEngine) {

    fun handle(cmd: String, argsJson: String): String {
        val args = runCatching { MiniJson.parseObject(argsJson) }.getOrElse { emptyMap() }
        val out: Map<String, Any?> = try {
            when (cmd) {
                "job_submit" -> submit(args)
                "job_status" -> status(args)
                "job_cancel" -> cancel(args)
                "job_list" -> list(args)
                "job_resume" -> linkedMapOf("ok" to true, "resumed" to engine.resumePaused())
                "outbox_status" -> linkedMapOf("ok" to true) + engine.outboxStatus()
                "outbox_peek" -> peek()
                "outbox_ack" -> linkedMapOf(
                    "ok" to true,
                    "acked" to engine.ackOutbox(args.long("ack_seq") ?: 0),
                )
                else -> linkedMapOf("ok" to false, "error" to "lệnh jobqueue lạ: $cmd")
            }
        } catch (e: Exception) {
            linkedMapOf("ok" to false, "error" to Redact.errorText("${e.javaClass.simpleName}: ${e.message}"))
        }
        return MiniJson.write(out)
    }

    private fun submit(args: Map<String, Any?>): Map<String, Any?> {
        val type = args.str("type") ?: return err("thiếu type")
        val jobArgs = args["args"]?.let { MiniJson.write(it) } ?: "{}"
        val retry = RetryPolicy(
            maxAttempts = (args.int("max_attempts") ?: 3).coerceIn(1, 20),
            baseDelayMs = (args.long("base_delay_ms") ?: 5_000).coerceIn(0, 60_000),
            maxDelayMs = (args.long("max_delay_ms") ?: 300_000).coerceIn(0, 3_600_000),
        )
        val (job, created) = engine.submit(
            SubmitRequest(
                type = type, argsJson = jobArgs,
                idempotencyKey = args.str("idempotency_key"),
                priority = args.int("priority") ?: 0,
                heavy = args.bool("heavy") ?: true,
                touchesMainScreen = args.bool("touches_main_screen") ?: false,
                deadlineMs = args.long("deadline_ms") ?: 0,
                timeoutMs = args.long("timeout_ms") ?: 0,
                retry = retry,
            )
        )
        return linkedMapOf("ok" to true, "created" to created, "job" to jobView(job))
    }

    private fun status(args: Map<String, Any?>): Map<String, Any?> {
        val job = args.str("job_id")?.let { engine.byId(it) }
            ?: args.str("idempotency_key")?.let { key ->
                engine.list(limit = 1000).firstOrNull { it.idempotencyKey == key }
            }
            ?: return err("không thấy việc")
        return linkedMapOf("ok" to true, "job" to jobView(job))
    }

    private fun cancel(args: Map<String, Any?>): Map<String, Any?> {
        val id = args.str("job_id") ?: return err("thiếu job_id")
        val job = engine.cancel(id) ?: return err("không thấy việc $id")
        return linkedMapOf("ok" to true, "job" to jobView(job))
    }

    private fun list(args: Map<String, Any?>): Map<String, Any?> {
        val status = args.str("status")?.let { s ->
            JobStatus.entries.firstOrNull { it.wire == s }
        }
        return linkedMapOf(
            "ok" to true,
            "jobs" to engine.list(status, args.int("limit") ?: 100).map { jobView(it) },
        )
    }

    private fun peek(): Map<String, Any?> {
        val e = engine.peekOutbox() ?: return linkedMapOf("ok" to true, "entry" to null)
        return linkedMapOf(
            "ok" to true,
            "entry" to linkedMapOf(
                "seq" to e.seq, "jobId" to e.jobId, "kind" to e.kind,
                "payload" to runCatching { MiniJson.parse(e.payloadJson) }.getOrNull(),
                "createdAt" to e.createdAtMs, "sendAttempts" to e.sendAttempts,
            ),
        )
    }

    private fun err(m: String): Map<String, Any?> = linkedMapOf("ok" to false, "error" to m)

    companion object {
        /** Góc nhìn ra ngoài của một việc (args/result đã redact từ lúc lưu). */
        fun jobView(job: JobRecord): Map<String, Any?> = linkedMapOf(
            "job_id" to job.id, "idempotency_key" to job.idempotencyKey,
            "type" to job.type, "status" to job.status.wire,
            "priority" to job.priority, "heavy" to job.heavy,
            "touches_main_screen" to job.touchesMainScreen,
            "attempt" to job.attempt, "max_attempts" to job.retry.maxAttempts,
            "progress" to job.progress, "error" to job.error,
            "created_at" to job.createdAtMs, "updated_at" to job.updatedAtMs,
            "started_at" to job.startedAtMs, "finished_at" to job.finishedAtMs,
            "deadline_ms" to job.deadlineMs, "next_attempt_at" to job.nextAttemptAtMs,
            "result_acked" to job.resultAcked,
            "args" to runCatching { MiniJson.parse(job.argsJson) }.getOrNull(),
            "checkpoint" to job.checkpointJson?.let { runCatching { MiniJson.parse(it) }.getOrNull() },
            "result" to job.resultJson?.let { runCatching { MiniJson.parse(it) }.getOrNull() },
            "evidence" to job.evidenceJson?.let { runCatching { MiniJson.parse(it) }.getOrNull() },
        )
    }
}
