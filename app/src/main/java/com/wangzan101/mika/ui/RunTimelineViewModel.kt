package com.wangzan101.mika.ui

import com.wangzan101.mika.R
import com.wangzan101.mika.i18n.tr
import com.wangzan101.mika.core.record.RunEvent
import com.wangzan101.mika.core.record.RunMetrics
import com.wangzan101.mika.record.RunStore
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File
import com.wangzan101.mika.core.assembly.knownTools

enum class TagTone { Ok, Warn, Bad }

/** 时间线上的标签:守卫、核查、确认、接管、障碍的结论。 */
data class Tag(val text: String, val tone: TagTone)

/** 实际执行入口报出的活动;连续的读取可以合在一行,动作保持逐条可见。 */
data class TimelineActivity(
    val kind: String,
    val label: String,
    val target: String?,
    val effect: String?,
    val count: Int = 1,
    val obsIds: List<Int> = emptyList(),
)

/** 已记录的耗时。批量/脚本的子动作包含在外层工具耗时里，只计一次。 */
data class StepTiming(
    val modelMs: Long? = null,
    val toolMs: Long? = null,
    val retryMs: Long = 0,
) {
    val totalMs: Long? get() = if (modelMs != null && toolMs != null) modelMs + toolMs else null
}

/**
 * 时间线的一行。[said] 是模型这一步说的话(截到 80 字),[tool] 是工具的中文说法,
 * [detail] 是参数里最能说明对象的那一个(记录里已脱敏,原样显示),[screenshotId] 是这一步存下的画面。
 */
enum class TimelineStepState { Current, Paused, Done, Failed }

data class TimelineStep(
    val step: Int,
    val said: String,
    val tool: String?,
    val detail: String?,
    val result: String?,
    val tags: List<Tag>,
    val screenshotId: Int?,
    val activities: List<TimelineActivity> = emptyList(),
    val timing: StepTiming = StepTiming(),
    val saidFull: String = said,
    val detailFull: String? = detail,
    val resultFull: String? = null,
    val notes: List<String> = emptyList(),
    val state: TimelineStepState = TimelineStepState.Done,
    val phase: String? = null,
    /** Model that carried this step. */
    val model: String? = null,
    /** Mốc sự kiện cuối của bước; bước đang chạy lấy now-last để hiện giờ kẹt từng bước. */
    val lastEventAtMs: Long = 0L,
    val stuckMs: Long = 0L,
)

data class TimelineHeader(
    val goal: String,
    val criteria: List<String>,
    val outcome: String,
    /** 这次运行还没结束:结局、核查、统计都还没写齐,页面按秒接着读(见 [RunTimelineScreen])。 */
    val running: Boolean = false,
    val verdict: String,
    val duration: String?,
    val modelCalls: Int,
    /** 这次运行的步数上限;不限制或旧记录为 null。 */
    val stepLimit: Int? = null,
    /** 用了几步(和 [stepLimit] 一起显示);步数用完后的最后一轮收尾记作第上限加一步,不算一步,所以不超过上限。 */
    val stepsUsed: Int = 0,
    /** 整个运行共享的已报告 Token 预算；旧记录或不限制为 null。 */
    val tokenBudget: Long? = null,
    /** 全部计量调用的已报告输入加输出；运行中尚无总计事件时先显示主循环用量。 */
    val tokensUsed: Long = 0,
    val usedMemory: List<String> = emptyList(),
    /** 这次运行的小结;记录里没有开始事件时为 null(只显示用时)。 */
    val metrics: RunMetrics? = null,
    /** Plain line at the end of the job: which model(s) carried it. */
    val modelLine: String = "",
)

sealed interface TimelineUi {
    data object Loading : TimelineUi
    /** 记录已被清理(只保留最近 30 次)或编号不对。 */
    data object Expired : TimelineUi
    data class Ready(val header: TimelineHeader, val steps: List<TimelineStep>) : TimelineUi

    companion object {
        val EXPIRED_TEXT: String get() = tr(R.string.timeline_expired)
    }
}

/** 一次运行的只读时间线。[load] 读盘,要在后台线程调。 */
class RunTimelineViewModel(
    private val store: RunStore, val runId: String,
    private val toolLabels: ToolLabels = ToolLabels(knownTools()),
    private val resolveMemory: (List<String>) -> List<String> = { emptyList() },
    /**
     * 这次运行的任务此刻还在跑。没有结束记录、任务也不在了(进程被杀、记录写到一半)的运行算已结束,
     * 页面不为它一直按秒重读。
     */
    private val alive: (runId: String) -> Boolean = { false },
) {
    fun load(): TimelineUi {
        val summary = store.list().firstOrNull { it.id == runId }
        val events = store.events(runId)
        if (summary == null && events.isEmpty()) return TimelineUi.Expired
        val started = events.filterIsInstance<RunEvent.TaskStarted>().firstOrNull()
        val ended = events.filterIsInstance<RunEvent.TaskEnded>().lastOrNull()
        val startMs = summary?.startedAtMs ?: events.first().atMs
        val endMs = summary?.endedAtMs ?: ended?.atMs
        val metrics = RunMetrics.of(events, runId)
        val header = TimelineHeader(
            goal = summary?.goal ?: started?.goal.orEmpty(),
            criteria = summary?.criteria?.takeIf { it.isNotEmpty() }
                ?: events.filterIsInstance<RunEvent.Criteria>().lastOrNull()?.criteria.orEmpty(),
            outcome = outcomeLabel(summary?.outcome ?: ended?.outcome,
                summary?.judged ?: events.filterIsInstance<RunEvent.OutcomeJudged>().lastOrNull()?.outcome),
            // 结束事件或结束时间只要有一个就算跑完了;都没有时还要任务真在跑,界面据此决定要不要按秒重读
            running = ended == null && summary?.endedAtMs == null && alive(runId),
            verdict = verdictLabel(summary?.verdict ?: events.filterIsInstance<RunEvent.Verifier>().lastOrNull()?.verdict),
            duration = endMs?.let { duration(it - startMs) },
            modelCalls = events.count { it is RunEvent.ModelReply },
            stepLimit = started?.stepLimit,
            stepsUsed = metrics?.steps?.let { n -> started?.stepLimit?.let { minOf(n, it) } ?: n } ?: 0,
            tokenBudget = started?.tokenBudget,
            tokensUsed = metrics?.let { m ->
                if (m.allInputTokens != null || m.allOutputTokens != null) (m.allInputTokens ?: 0) + (m.allOutputTokens ?: 0) else m.tokens
            } ?: 0,
            usedMemory = resolveMemory(events.filterIsInstance<RunEvent.MemoryUsed>().lastOrNull()?.ids.orEmpty()),
            metrics = metrics,
            modelLine = modelLineOf(events, summary?.model ?: started?.model),
        )
        return TimelineUi.Ready(header, steps(events, toolLabels::label, header.running))
    }

    fun screen(screenshotId: Int): File? = store.screen(runId, screenshotId)

    fun usageLog(): String = store.usageLog(runId)

    companion object {
        const val SAID_MAX = 80
        private val MEANINGFUL_STATES = setOf("tools_escalated", "foreground_unknown_recovery", "network_recovery", "tool_call_as_text", "provider_timing", "simple_overhead", "reasoning_mode")

        /** 按步号归组;没有步号的事件(核查、确认、接管、障碍)挂在它之前最近的一步上。 */
        /** "Model gánh việc này: A" or "A → B" when the chain rotated mid-job. */
        internal fun modelLineOf(events: List<RunEvent>, startedModel: String?): String {
            val models = events.filterIsInstance<RunEvent.ModelReply>()
                .filter { it.acted }.mapNotNull { it.model?.trim()?.takeIf(String::isNotEmpty) }.distinct()
                // 3.66: chua co ModelReply nao (0 luot goi) thi khong hien nhan model.
                .ifEmpty { if (events.none { it is RunEvent.ModelReply }) emptyList() else listOfNotNull(startedModel?.trim()?.takeIf(String::isNotEmpty)) }
            val mode = events.filterIsInstance<RunEvent.State>().lastOrNull { it.name == "reasoning_mode" }?.detail
            return if (models.isEmpty()) "" else "Model gánh việc này: " + models.joinToString(" → ") + (mode?.let { " · $it" } ?: "")
        }

        internal fun steps(events: List<RunEvent>, toolLabel: (String) -> String = { it }, running: Boolean = false, nowMs: Long = System.currentTimeMillis()): List<TimelineStep> {
            val rows = LinkedHashMap<Int, TimelineStep>()
            val modelTimes = mutableMapOf<Int, Long>()
            val retryTimes = mutableMapOf<Int, Long>()
            val toolTimes = mutableMapOf<Int, MutableList<RunEvent.ToolResult>>()
            var current: Int? = null
            val lastEventAt = mutableMapOf<Int, Long>()
            fun at(step: Int) = rows.getOrPut(step) { TimelineStep(step, "", null, null, null, emptyList(), null) }.also { current = step }
            fun tag(t: Tag) { current?.let { s -> rows[s] = rows.getValue(s).let { it.copy(tags = it.tags + t) } } }
            fun note(text: String, phase: String? = null, paused: Boolean = false) {
                val row = at(current ?: 1)
                rows[row.step] = row.copy(notes = row.notes + text, phase = phase ?: row.phase,
                    state = if (paused) TimelineStepState.Paused else row.state)
            }
            for (e in events) {
                val eventStep = when (e) {
                    is RunEvent.ModelReply -> e.step
                    is RunEvent.ToolResult -> e.step
                    is RunEvent.Media -> e.step
                    is RunEvent.Activity -> e.step
                    else -> current
                }
                if (eventStep != null) lastEventAt[eventStep] = maxOf(lastEventAt[eventStep] ?: 0L, e.atMs)
                when (e) {
                // 改派掉的轻量模型回复没执行,不进步骤;调用次数照算
                is RunEvent.ModelReply -> {
                    val elapsed = e.latencyMs.coerceAtLeast(0) + e.retryWaitMs.coerceAtLeast(0)
                    if (elapsed > 0) modelTimes[e.step] = modelTimes.getOrDefault(e.step, 0) + elapsed
                    if (e.retryWaitMs > 0) retryTimes[e.step] = retryTimes.getOrDefault(e.step, 0) + e.retryWaitMs
                    if (e.acted) {
                        val row = at(e.step)
                        val said = listOf(row.said, e.text.trim()).filter { it.isNotEmpty() }.joinToString(" ")
                        rows[e.step] = row.copy(
                            said = said, saidFull = said,
                            tool = e.tool?.let(toolLabel) ?: row.tool,
                            detail = e.argsJson?.let(::detailOf) ?: row.detail,
                            detailFull = e.argsJson?.let(::humanDetail) ?: row.detailFull,
                            phase = e.tool?.let { tr(R.string.timeline_phase_tool, toolLabel(it)) } ?: row.phase,
                            model = e.model?.trim()?.takeIf(String::isNotEmpty) ?: row.model,
                        )
                    }
                }
                is RunEvent.ToolResult -> {
                    toolTimes.getOrPut(e.step) { mutableListOf() } += e
                    val row = at(e.step)
                    rows[e.step] = row.copy(
                        result = resultLabel(e.resultJson, e.changed),
                        resultFull = humanDetail(e.resultJson),
                        tags = row.tags + guardTags(e.resultJson),
                        screenshotId = row.screenshotId ?: e.screenshotId,
                    )
                }
                is RunEvent.Media -> at(e.step).let { rows[e.step] = it.copy(screenshotId = it.screenshotId ?: e.mediaId) }
                is RunEvent.Activity -> {
                    val row = at(e.step)
                    val next = TimelineActivity(e.kind, toolLabel(e.label), e.target, e.effect, obsIds = e.obsIds)
                    val last = row.activities.lastOrNull()
                    val activities = if (e.kind == "observe" && last?.kind == "observe" && last.target == e.target) {
                        row.activities.dropLast(1) + last.copy(count = last.count + 1, obsIds = (last.obsIds + e.obsIds).distinct())
                    } else row.activities + next
                    rows[e.step] = row.copy(activities = activities)
                }
                is RunEvent.Verifier -> tag(verifierTag(e.verdict))
                is RunEvent.Confirmation -> { if (e.decision == null) note(tr(R.string.timeline_note_waiting_you), tr(R.string.timeline_phase_paused), paused = true); tag(
                    when (e.decision) {
                        "approved" -> Tag(tr(R.string.tag_approved), TagTone.Ok)
                        "declined", "declined_before" -> Tag(tr(R.string.tag_declined), TagTone.Bad)
                        else -> Tag(tr(R.string.tag_needs_ok), TagTone.Warn)
                    },
                ) }
                is RunEvent.Takeover -> { tag(Tag(tr(R.string.tag_takeover), TagTone.Warn)); note(tr(R.string.timeline_note_takeover, e.reason), tr(R.string.timeline_phase_paused), paused = true) }
                is RunEvent.Barrier -> { tag(Tag(tr(R.string.tag_barrier), TagTone.Warn)); note(tr(R.string.timeline_note_barrier, e.kind), tr(R.string.timeline_phase_paused), paused = true) }
                is RunEvent.TaskStarted -> note("Bắt đầu việc", tr(R.string.timeline_phase_waiting_model))
                is RunEvent.Criteria -> Unit // điều kiện xong việc đã hiện ở đầu trang, không lặp trong bước
                is RunEvent.MemoryUsed -> Unit // ký ức đã dùng nằm ở Thêm chi tiết, không làm rác bước
                is RunEvent.SkillUsed -> note(tr(R.string.timeline_note_skill, skillLabel(e.name)), tr(R.string.timeline_phase_preparing))
                is RunEvent.MemorySaved -> note(tr(R.string.timeline_note_memory_saved, memoryKindLabel(e.kind), memoryStatusLabel(e.status)))
                is RunEvent.State -> if (e.name in MEANINGFUL_STATES) note(stateNote(e.name, e.detail), statePhase(e.name, e.detail)) else Unit
                is RunEvent.Compressed -> Unit
                is RunEvent.TaskEnded -> Unit // câu trả lời đã ở trong chat
                else -> Unit
                }
            }
            if (running && rows.isEmpty()) at(1).let { rows[1] = it.copy(phase = tr(R.string.timeline_phase_waiting_model), notes = listOf(tr(R.string.timeline_note_waiting_model))) }
            val lastStep = rows.keys.maxOrNull()
            return rows.values.map { row ->
                val results = toolTimes[row.step].orEmpty()
                // do_steps 和复合工具也会记子动作;外层的 durationMs 已包含它们。
                val outer = results.filter { it.source == "model" && it.durationMs > 0 }
                val measured = (outer.ifEmpty { results.filter { it.durationMs > 0 } }).sumOf { it.durationMs }
                val failed = row.result?.startsWith(tr(R.string.result_error_prefix)) == true
                row.copy(
                    said = clipSaid(humanSaid(row.said)),
                    saidFull = humanSaid(row.saidFull),
                    state = when {
                        failed -> TimelineStepState.Failed
                        running && row.step == lastStep && row.state == TimelineStepState.Paused -> TimelineStepState.Paused
                        running && row.step == lastStep -> TimelineStepState.Current
                        else -> TimelineStepState.Done
                    },
                    phase = if (running && row.step == lastStep && row.phase == null) tr(R.string.timeline_phase_waiting_model) else row.phase,
                    timing = StepTiming(modelTimes[row.step], measured.takeIf { it > 0 }, retryTimes[row.step] ?: 0),
                    lastEventAtMs = lastEventAt[row.step] ?: 0L,
                    stuckMs = if (running && row.step == lastStep) (nowMs - (lastEventAt[row.step] ?: nowMs)).coerceAtLeast(0L) else 0L,
                )
            }
        }

        internal fun timingLabel(t: StepTiming): String {
            val total = t.totalMs ?: t.modelMs ?: t.toolMs ?: return tr(R.string.timing_unrecorded)
            val base = "Mất khoảng " + shortDuration(total)
            return if (t.retryMs > 0) base + " (gồm thử lại " + shortDuration(t.retryMs) + ")" else base
        }

        internal fun stuckLabel(step: TimelineStep): String? =
            if (step.stuckMs >= 5_000L) "Đang kẹt ở bước này " + shortDuration(step.stuckMs) + " · nghẽn là tự đổi đường" else null


        // ===== Hiển thị full tiếng Việt (anh chốt 25/12/2026): không đổ JSON/tiếng Anh/tiếng Trung thô =====
        internal fun humanSaid(s: String): String = when (s.trim()) {
            "Discuss" -> "Đang trao đổi, chưa hành động"
            "Read" -> "Đang đọc thông tin"
            "Act" -> "Đang hành động"
            else -> s
        }

        internal fun skillLabel(name: String): String = when (name.removePrefix("skill:")) {
            "skill-authoring" -> "Kỹ năng viết kỹ năng"
            "configure-mika" -> "Kỹ năng cài đặt Phòng AI"
            "content-transcribe" -> "Kỹ năng chép nội dung"
            "documents" -> "Kỹ năng tài liệu"
            "info-research" -> "Kỹ năng tra cứu thông tin"
            "messaging" -> "Kỹ năng nhắn tin"
            else -> name.removePrefix("skill:").replace('-', ' ').replace('_', ' ')
        }

        private fun memoryKindLabel(kind: String) = when (kind) {
            "fact" -> "thông tin"; "preference" -> "sở thích"; "skill" -> "kỹ năng"
            else -> kind.replace('_', ' ')
        }

        private fun memoryStatusLabel(status: String) = when (status) {
            "saved", "ok", "stored" -> "đã lưu"; "pending" -> "đang chờ duyệt"
            "rejected" -> "chưa lưu được"; else -> status.replace('_', ' ')
        }

        internal fun stateNote(name: String, detail: String): String = when (name) {
            "intent_gate" -> "Phân loại ý định: " + when (detail) {
                "Discuss" -> "đang trao đổi, chưa hành động"
                "Read" -> "đọc thông tin"
                "Act" -> "hành động trên máy"
                else -> "chưa phân loại được, mô hình tự quyết"
            }
            "tools_preloaded" -> "Đã nạp sẵn công cụ"
            "tools_opened" -> "Đã mở thêm công cụ: " + when (detail) {
                "sandbox" -> "hộp cát phụ"; "phone" -> "điều khiển điện thoại"
                "web" -> "web"; "root" -> "quyền hệ thống sâu"; else -> detail.replace('_', ' ')
            }
            "tools_escalated" -> "Đã mở đủ công cụ điện thoại và hộp cát phụ để làm tiếp"
            "foreground_unknown_recovery" -> "Chưa rõ ứng dụng phía trước: đang tự phục hồi, không dừng việc"
            "network_recovery" -> "Mạng chập chờn: đang làm tiếp trong môi trường phụ và thử lại đường mạng khác, không dừng việc"
            "unfinished_recovery" -> "Việc chưa xong mà mô hình định dừng: đã chặn, bắt làm tiếp tới đạt điều kiện"
            "tool_call_as_text" -> "Mô hình lỡ viết lệnh dạng chữ: đã nhắc gọi lại đúng cách"
            "task_progress_invalid" -> "Bản ghi tiến độ chưa hợp lệ: đã bỏ qua, việc vẫn chạy tiếp"
            "conversation_intent" -> "Đang trao đổi trực tiếp"
            "provider_timing" -> detail
            "reasoning_mode" -> "Mức suy luận tự chọn: $detail"
            "simple_overhead" -> "Việc đơn giản: " + detail.replace("tools=", "số công cụ ").replace("overheadEstTokens=", "· ngữ cảnh ước ").replace("historyEstTokens=", "· lịch sử ước ").replace("totalEstTokens=", "· tổng ước ") + " token"
            else -> "Trạng thái: " + name.replace('_', ' ') + if (detail.isNotBlank()) " — " + humanSaid(detail) else ""
        }

        private fun statePhase(name: String, detail: String): String = when (name) {
            "intent_gate" -> when (detail) {
                "Discuss" -> "Đang trao đổi"; "Read" -> "Đang đọc thông tin"; "Act" -> "Đang hành động"
                else -> "Đang chuẩn bị"
            }
            "provider_timing" -> "Đo từng nhà"
            "network_recovery" -> "Đang làm trong môi trường phụ, chờ mạng lại"
            "foreground_unknown_recovery" -> "Đang tự phục hồi màn hình"
            "unfinished_recovery" -> "Việc chưa xong, đang làm tiếp"
            else -> "Đang chuẩn bị"
        }

        private val KEY_LABELS = mapOf(
            "ok" to "Kết quả", "name" to "Tên", "kind" to "Loại", "file" to "Tệp",
            "content" to "Nội dung", "command" to "Lệnh đã chạy trong hộp cát phụ",
            "reason" to "Lý do", "exitCode" to "Mã kết thúc", "timedOut" to "Quá thời gian chờ",
            "killedBySystem" to "Bị hệ thống dừng", "durationMs" to "Thời gian chạy (mili giây)",
            "output" to "Kết quả thấy được", "outputTruncated" to "Kết quả có bị cắt ngắn không",
            "network" to "Mạng của hộp cát phụ", "moreTools" to "Công cụ được mở thêm",
            "error" to "Lỗi", "message" to "Thông báo", "query" to "Câu tra cứu",
            "text" to "Nội dung chữ", "package" to "Ứng dụng", "direction" to "Hướng",
            "answer" to "Câu trả lời", "path" to "Đường dẫn", "url" to "Địa chỉ web",
            "changed" to "Màn hình có thay đổi không", "recoverable" to "Có tự sửa tiếp được không",
            "guard" to "Cảnh báo an toàn", "severity" to "Mức cảnh báo", "code" to "Loại cảnh báo", "evidence" to "Bằng chứng",
            "passed" to "Đạt hết chưa", "metCount" to "Điều kiện đã đạt", "totalCount" to "Tổng điều kiện",
            "unmet" to "Chưa đạt", "checkpoint" to "Mốc kiểm chứng", "nextStep" to "Bước tiếp",
            "tokenPercent" to "Token đã dùng (phần trăm ngân sách)",
        )

        /** Khóa kỹ thuật tiếng Anh: bỏ hẳn khỏi phần mở rộng (anh chốt 26/12/2026). */
        private val SKIP_KEYS = setOf(
            "currentApp", "snapshotId", "screenshotId", "screenChangedDuringRead", "foregroundUnknown",
            "hint", "viewport", "elements", "truncated", "latencyMs", "durationMs", "moreTools",
            "kind", "file", "guard", "ref", "refs", "bounds", "x", "y", "width", "height",
            "obsId", "obsIds", "mediaId", "runId", "step", "source", "changed",
        )

        /** Dòng kỹ thuật không giúp anh hiểu việc: bỏ hẳn khỏi phần mở rộng.
         *  Chỉ hiện khóa có nhãn tiếng Việt trong [KEY_LABELS]; khóa lạ (tiếng Anh) ẩn luôn. */
        private fun isNoise(key: String, el: kotlinx.serialization.json.JsonElement): Boolean {
            if (key in SKIP_KEYS || key !in KEY_LABELS) return true
            val raw = (el as? JsonPrimitive)?.contentOrNull
            return when (key) {
                "exitCode" -> raw == "0"
                "timedOut", "killedBySystem", "outputTruncated" -> raw == "false"
                "network" -> raw == "on"
                else -> false
            }
        }

        /** JSON thô -> dòng tiếng Việt ngắn, dễ đọc; bỏ phần thừa, không đổ nội dung dài. */
        internal fun humanDetail(json: String): String {
            val obj = parse(json) ?: return json.replace("\\n", "\n").take(8000)
            val lines = mutableListOf<String>()
            fun value(key: String, el: kotlinx.serialization.json.JsonElement, indent: String) {
                val label = KEY_LABELS[key] ?: key.replace('_', ' ')
                when (el) {
                    is JsonObject -> { val kids = el.filterKeys { !isNoise(it, el[it]!!) }
                        if (kids.isNotEmpty()) { lines += "$indent$label:"; kids.forEach { (k, v) -> value(k, v, "$indent  ") } } }
                    is JsonArray -> { val items = el.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.filter { it.isNotBlank() }
                        if (items.isNotEmpty()) lines += "$indent$label: " + items.joinToString("; ") { it.take(120) } }
                    is JsonPrimitive -> {
                        val raw = el.contentOrNull ?: el.toString()
                        when (key) {
                            "content" -> { lines += "${indent}Đã đọc nội dung (${raw.length} ký tự, không đổ ra đây cho đỡ rác)"; return }
                            "command" -> { lines += "${indent}Việc đã làm trong hộp cát phụ: " + raw.replace(Regex("\\s+"), " ").take(140) + if (raw.length > 140) "…" else ""; return }
                            "output" -> { lines += "${indent}Kết quả thấy được:\n" + raw.take(800) + if (raw.length > 800) "\n…(đã rút gọn)" else ""; return }
                        }
                        val shown = when {
                            key == "ok" -> if (raw == "true") "Xong" else "Chưa xong"
                            key == "network" && raw == "off" -> "Hộp cát phụ đang tắt mạng (không phải điện thoại mất mạng, việc vẫn làm tiếp được)"
                            key == "network" && raw == "on" -> "Có mạng"
                            key == "moreTools" -> "Đã mở thêm công cụ hộp cát phụ cho các bước sau"
                            key == "name" -> skillLabel(raw)
                            key == "kind" && raw == "skill" -> "Kỹ năng"
                            key == "error" -> ERROR_LABELS[raw] ?: "lỗi chưa rõ, đang tự đổi cách làm tiếp"
                            key == "code" -> GUARD_LABELS[raw] ?: "cảnh báo khác"
                            key == "severity" && raw == "warn" -> "Nhắc nhở"
                            key == "severity" && raw == "stop" -> "Dừng thao tác này"
                            raw == "true" -> "Có"; raw == "false" -> "Không"
                            else -> raw
                        }
                        lines += "$indent$label: $shown"
                    }
                    else -> lines += "$indent$label: $el"
                }
            }
            obj.forEach { (k, v) -> if (!isNoise(k, v)) value(k, v, "") }
            return lines.joinToString("\n").take(4000)
        }

        private fun shortDuration(ms: Long): String = when {
            ms < 1_000 -> tr(R.string.duration_ms, ms)
            ms < 60_000 -> tr(R.string.duration_seconds_decimal, "%.1f".format(java.util.Locale.ROOT, ms / 1_000.0))
            else -> duration(ms)
        }

        private fun clipSaid(s: String) = if (s.length <= SAID_MAX) s else s.take(SAID_MAX) + "…"

        private val DETAIL_KEYS = listOf("text", "package", "query", "key", "direction", "ref", "answer", "reason")

        private fun detailOf(argsJson: String): String? {
            val o = parse(argsJson) ?: return null
            return DETAIL_KEYS.firstNotNullOfOrNull { k -> (o[k] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } }?.let(::clipSaid)
        }

        // 结果可能被截短成不合法的 JSON:ok / error 只按顶层键的写法找(元素文字里的引号是转义过的,不会误中)
        private val NOT_OK = Regex(""""ok"\s*:\s*false""")
        private val ERROR = Regex(""""error"\s*:\s*"([a-z_]+)"""")

        private fun resultLabel(json: String, changed: Boolean?): String = when {
            NOT_OK.containsMatchIn(json) -> ERROR.find(json)?.groupValues?.get(1)?.let { ERROR_LABELS[it] }?.let { tr(R.string.result_error_detail, it) } ?: tr(R.string.result_error)
            changed == true -> tr(R.string.result_effective)
            changed == false -> tr(R.string.result_unchanged)
            else -> tr(R.string.result_completed)
        }

        private fun guardTags(json: String): List<Tag> = guardObjects(json).mapNotNull { o ->
            val severity = (o["severity"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            val what = (o["code"] as? JsonPrimitive)?.contentOrNull?.let { GUARD_LABELS[it] }
            val head = if (severity == "stop") tr(R.string.guard_stop) else tr(R.string.guard_warn)
            Tag(if (what == null) head else tr(R.string.guard_with_what, head, what), if (severity == "stop") TagTone.Bad else TagTone.Warn)
        }

        /**
         * 结果里 guard 数组的每一项。完整的 JSON 直接解析;被截短时从 `"guard":[` 往后逐个取出完整的对象,
         * 截断处那个不完整的丢掉。
         */
        private fun guardObjects(json: String): List<JsonObject> {
            parse(json)?.let { o -> return (o["guard"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty() }
            val start = GUARD_START.findAll(json).lastOrNull()?.range?.last?.plus(1) ?: return emptyList()
            val out = mutableListOf<JsonObject>()
            var depth = 0
            var inString = false
            var escaped = false
            var from = -1
            for (i in start until json.length) {
                val c = json[i]
                when {
                    escaped -> escaped = false
                    inString -> if (c == '\\') escaped = true else if (c == '"') inString = false
                    c == '"' -> inString = true
                    c == '{' -> { if (depth == 0) from = i; depth++ }
                    c == '}' -> { depth--; if (depth == 0) parse(json.substring(from, i + 1))?.let(out::add) }
                    c == ']' && depth == 0 -> break
                }
            }
            return out
        }

        private val GUARD_START = Regex(""""guard"\s*:\s*\[""")

        private fun parse(s: String): JsonObject? = try {
            Json.parseToJsonElement(s) as? JsonObject
        } catch (e: SerializationException) {
            null
        }

        private val GUARD_LABELS get() = mapOf(
            "repeating_action" to tr(R.string.guard_repeating),
            "no_progress" to tr(R.string.guard_no_progress),
            "too_many_failures" to tr(R.string.guard_failures),
        )

        private val ERROR_LABELS get() = mapOf(
            "ref_expired" to tr(R.string.err_ref_expired),
            "no_app_open" to tr(R.string.err_no_app),
            "invalid_arguments" to tr(R.string.err_invalid_args),
            "operation_failed" to tr(R.string.err_op_failed),
            "unknown_tool" to tr(R.string.err_unknown_tool),
            "protected_content" to tr(R.string.err_protected),
            "confirmation_required" to tr(R.string.err_confirm_required),
            "confirmation_mismatch" to tr(R.string.err_confirm_mismatch),
            "confirmation_declined" to tr(R.string.err_confirm_declined),
            "action_not_applied" to tr(R.string.err_not_applied),
            "verification_failed" to tr(R.string.verify_failed),
            "parallel_tool_call_skipped" to tr(R.string.err_parallel_skipped),
            "screenshot_unavailable" to tr(R.string.err_no_screenshot),
            "display_capture_unavailable" to tr(R.string.err_no_screenshot),
            "vision_unavailable" to tr(R.string.err_vision),
            "payment_requires_takeover" to tr(R.string.err_payment),
            "finish_missing_evidence" to tr(R.string.err_no_evidence),
            "double_click_unsupported" to tr(R.string.err_double_click),
            "app_blocked" to tr(R.string.err_app_blocked),
            "app_access_unverified" to tr(R.string.err_app_unverified),
            "app_access_unavailable" to tr(R.string.err_app_unavailable),
            "app_access_protected" to tr(R.string.err_app_protected),
        )

        private fun verifierTag(verdict: String) = when (verdict) {
            "pass" -> Tag(tr(R.string.verify_passed), TagTone.Ok)
            "fail" -> Tag(tr(R.string.verify_failed), TagTone.Bad)
            else -> Tag(tr(R.string.verify_unverified), TagTone.Warn)
        }

        private fun verdictLabel(verdict: String?) = if (verdict == null) tr(R.string.verify_none) else verifierTag(verdict).text

        /** [judged]:交出回答后判的结局;回答如实说没办成、只办了一部分的按它写。 */
        private fun outcomeLabel(outcome: String?, judged: String?) = when {
            outcome != "succeeded" && outcome != "unverified" -> outcomeLabel(outcome)
            judged == "partial" -> tr(R.string.outcome_partial)
            judged == "not_possible" -> tr(R.string.outcome_not_possible)
            else -> outcomeLabel(outcome)
        }

        private fun outcomeLabel(outcome: String?) = when (outcome) {
            "succeeded" -> tr(R.string.outcome_succeeded)
            "unverified" -> tr(R.string.outcome_unverified)
            "failed" -> tr(R.string.outcome_failed)
            "cancelled" -> tr(R.string.steer_cancelled)
            "error" -> tr(R.string.result_error)
            null -> tr(R.string.outcome_unfinished)
            else -> outcome
        }

        internal fun duration(ms: Long): String {
            val s = (ms / 1000).coerceAtLeast(0)
            return when {
                s < 60 -> tr(R.string.duration_s, s)
                s < 3600 -> tr(R.string.duration_m_s, s / 60, s % 60)
                else -> tr(R.string.duration_h_m_s, s / 3600, s % 3600 / 60, s % 60)
            }
        }
    }
}
