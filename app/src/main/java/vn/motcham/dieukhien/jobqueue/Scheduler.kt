package vn.motcham.dieukhien.jobqueue

/**
 * Scheduler logic thuần: chọn việc kế, xử lý pause/deadline/timeout/watchdog.
 * Không thread, không Android — engine gọi với nowMs tường minh, test tất định.
 *
 * LUẬT PAUSE (cổng cứng của anh, chốt 22:01): anh bấm Tạm dừng là không chạm
 * thêm. Mặc định [PausePolicy.PAUSE_ALL]: không khởi động việc mới nào, việc
 * đang chạy được yêu cầu dừng hợp tác tại checkpoint kế (executor kiểm
 * ctx.shouldStop()), trạng thái -> paused, anh bấm Tiếp tục mới chạy tiếp.
 * [PausePolicy.BACKGROUND_CONTINUES] chỉ tồn tại để coordinator đổi bằng một
 * dòng nếu anh chốt khác cho việc màn hình ảo; mặc định KHÔNG bật.
 */
enum class PausePolicy { PAUSE_ALL, BACKGROUND_CONTINUES }

data class SchedulerConfig(
    val maxParallel: Int = 2,
    val pausePolicy: PausePolicy = PausePolicy.PAUSE_ALL,
    /** Running mà heartbeat cũ hơn ngưỡng này -> watchdog coi là treo. */
    val heartbeatStaleMs: Long = 120_000,
)

object Scheduler {

    /**
     * Việc được phép khởi động ngay: queued, tới giờ retry, chưa quá deadline,
     * tôn trọng pause + trần song song + một việc nặng tại một thời điểm.
     * Sắp xếp: priority giảm dần, createdAt tăng dần (cũ trước, chống đói việc).
     */
    fun pickNext(
        jobs: List<JobRecord>,
        nowMs: Long,
        userPaused: Boolean,
        config: SchedulerConfig = SchedulerConfig(),
    ): List<JobRecord> {
        val running = jobs.filter { it.status == JobStatus.RUNNING }
        var slots = (config.maxParallel - running.size).coerceAtLeast(0)
        if (slots == 0) return emptyList()
        var heavyBusy = running.any { it.heavy }

        val candidates = jobs
            .filter { it.status == JobStatus.QUEUED }
            .filter { it.nextAttemptAtMs <= nowMs }
            .filter { it.deadlineMs == 0L || nowMs <= it.deadlineMs }
            .filter { !blockedByPause(it, userPaused, config) }
            .sortedWith(compareByDescending<JobRecord> { it.priority }.thenBy { it.createdAtMs })

        val picked = mutableListOf<JobRecord>()
        for (job in candidates) {
            if (slots == 0) break
            if (job.heavy && heavyBusy) continue // việc nhẹ vẫn được chen, việc nặng chờ
            picked.add(job)
            slots--
            if (job.heavy) heavyBusy = true
        }
        return picked
    }

    fun blockedByPause(job: JobRecord, userPaused: Boolean, config: SchedulerConfig): Boolean {
        if (!userPaused) return false
        return when (config.pausePolicy) {
            PausePolicy.PAUSE_ALL -> true
            PausePolicy.BACKGROUND_CONTINUES -> job.touchesMainScreen
        }
    }

    /** Việc đang chạy phải dừng hợp tác vì anh pause (theo cùng luật trên). */
    fun shouldPauseRunning(job: JobRecord, userPaused: Boolean, config: SchedulerConfig): Boolean =
        job.status == JobStatus.RUNNING && blockedByPause(job, userPaused, config)

    /** Queued/paused quá deadline -> failed, không chạy nữa. */
    fun expiredWaiting(jobs: List<JobRecord>, nowMs: Long): List<JobRecord> =
        jobs.filter {
            (it.status == JobStatus.QUEUED || it.status == JobStatus.PAUSED) &&
                it.deadlineMs != 0L && nowMs > it.deadlineMs
        }

    /** Running quá timeout của lần chạy này -> yêu cầu dừng; watchdog xử lý nếu không dừng. */
    fun timedOutRunning(jobs: List<JobRecord>, nowMs: Long): List<JobRecord> =
        jobs.filter {
            it.status == JobStatus.RUNNING && it.timeoutMs > 0 &&
                it.startedAtMs > 0 && nowMs - it.startedAtMs > it.timeoutMs
        }

    /** Running mất heartbeat -> treo (executor chết/kẹt). Engine retry hoặc failed theo trần. */
    fun staleRunning(jobs: List<JobRecord>, nowMs: Long, config: SchedulerConfig): List<JobRecord> =
        jobs.filter {
            it.status == JobStatus.RUNNING &&
                nowMs - maxOf(it.lastHeartbeatMs, it.startedAtMs) > config.heartbeatStaleMs
        }
}
