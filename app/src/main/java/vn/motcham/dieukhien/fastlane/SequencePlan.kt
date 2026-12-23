package vn.motcham.dieukhien.fastlane

/**
 * Sequence đóng gói tại chỗ: schema + validator + executor thuần logic.
 * Kế hoạch gửi MỘT lần, chạy hết trên máy, không vòng mạng từng bước.
 * Tương thích định dạng sequence hiện có {steps:[{cmd,args}]} và thêm
 * wait_for tổng quát. Executor nối phần cứng qua [StepRunner] —
 * coordinator bọc CommandExecutor/ControlAccessibilityService vào đó,
 * giữ nguyên cổng màn nhạy cảm + pause hiện có ở tầng lệnh.
 */

enum class StepType(val cmd: String, val isTouch: Boolean) {
    TAP_TEXT("tap_text", true),
    TAP_XY("tap_xy", true),
    SWIPE("swipe", true),
    INPUT("input_text", false),
    WAIT_FOR("wait_for", false),
    IF_TEXT("if_text", false),
    SCROLL_UNTIL("scroll_until", true),
    ;

    companion object {
        fun fromCmd(cmd: String): StepType? = entries.firstOrNull { it.cmd == cmd }
    }
}

data class SeqStep(
    val type: StepType,
    val text: String? = null,
    val exact: Boolean = false,
    val x: Int = 0, val y: Int = 0, val x2: Int = 0, val y2: Int = 0,
    val direction: String? = null,
    val durationMs: Long = 0,
    val waitMs: Long = 0,
    val timeoutMs: Long = 10_000,
    val clear: Boolean = false,
    val optional: Boolean = false,
    val pauseAfterMs: Long = 0,
    val maxScrolls: Int = 8,
    val condition: WaitCondition? = null,
    val thenSteps: List<SeqStep> = emptyList(),
    val elseSteps: List<SeqStep> = emptyList(),
)

data class SequencePlan(
    val steps: List<SeqStep>,
    val maxDurationMs: Long = 30_000,
    val maxTouches: Int = 40,
)

object SequenceLimits {
    const val MAX_STEPS_TOTAL = 64
    const val MAX_IF_DEPTH = 2
    const val MAX_COND_DEPTH = 3
    const val MAX_TOUCHES_CAP = 100
    const val MAX_DURATION_CAP_MS = 120_000L
    const val MAX_COORD = 10_000
    const val MAX_INPUT_CHARS = 2_000
    const val MAX_TEXT_CHARS = 200
}

object SequenceValidator {
    /** Danh sách lỗi; rỗng = hợp lệ. Không ném lỗi, để báo hết một lượt. */
    fun validate(plan: SequencePlan): List<String> {
        val errors = ArrayList<String>()
        if (plan.steps.isEmpty()) errors.add("steps rỗng")
        if (plan.maxDurationMs !in 100..SequenceLimits.MAX_DURATION_CAP_MS) {
            errors.add("max_duration_ms ngoài 100..${SequenceLimits.MAX_DURATION_CAP_MS}")
        }
        if (plan.maxTouches !in 1..SequenceLimits.MAX_TOUCHES_CAP) {
            errors.add("max_touches ngoài 1..${SequenceLimits.MAX_TOUCHES_CAP}")
        }
        val total = countSteps(plan.steps)
        if (total > SequenceLimits.MAX_STEPS_TOTAL) {
            errors.add("tổng bước $total > ${SequenceLimits.MAX_STEPS_TOTAL}")
        }
        val touches = estimateTouches(plan.steps)
        if (touches > plan.maxTouches) {
            errors.add("ước chạm $touches > max_touches ${plan.maxTouches}")
        }
        plan.steps.forEachIndexed { i, s -> validateStep(s, "steps[$i]", 0, errors) }
        return errors
    }

    private fun countSteps(steps: List<SeqStep>): Int =
        steps.sumOf { 1 + countSteps(it.thenSteps) + countSteps(it.elseSteps) }

    private fun estimateTouches(steps: List<SeqStep>): Int = steps.sumOf { s ->
        val self = when (s.type) {
            StepType.SCROLL_UNTIL -> s.maxScrolls
            else -> if (s.type.isTouch) 1 else 0
        }
        // if_text chỉ chạy một nhánh: lấy nhánh chạm nhiều hơn.
        self + maxOf(estimateTouches(s.thenSteps), estimateTouches(s.elseSteps))
    }

    private fun validateStep(s: SeqStep, at: String, ifDepth: Int, errors: MutableList<String>) {
        fun needText(max: Int) {
            val t = s.text
            if (t.isNullOrBlank()) errors.add("$at ${s.type.cmd} thiếu text")
            else if (t.length > max) errors.add("$at text dài ${t.length} > $max")
        }
        fun coord(v: Int, name: String) {
            if (v !in 0..SequenceLimits.MAX_COORD) errors.add("$at $name=$v ngoài màn hình")
        }
        if (s.durationMs !in 0..5_000) errors.add("$at duration_ms ngoài 0..5000")
        if (s.waitMs !in 0..60_000) errors.add("$at wait_ms ngoài 0..60000")
        if (s.timeoutMs !in 0..60_000) errors.add("$at timeout_ms ngoài 0..60000")
        if (s.pauseAfterMs !in 0..5_000) errors.add("$at pause_after_ms ngoài 0..5000")
        when (s.type) {
            StepType.TAP_TEXT -> needText(SequenceLimits.MAX_TEXT_CHARS)
            StepType.TAP_XY -> { coord(s.x, "x"); coord(s.y, "y") }
            StepType.SWIPE -> {
                if (s.direction != null) {
                    if (s.direction.lowercase() !in setOf("up", "down", "left", "right")) {
                        errors.add("$at direction không hợp lệ: ${s.direction}")
                    }
                } else {
                    coord(s.x, "x1"); coord(s.y, "y1"); coord(s.x2, "x2"); coord(s.y2, "y2")
                }
            }
            StepType.INPUT -> needText(SequenceLimits.MAX_INPUT_CHARS)
            StepType.WAIT_FOR -> {
                val c = s.condition
                if (c == null) errors.add("$at wait_for thiếu cond")
                else validateCondition(c, "$at.cond", 0, errors)
            }
            StepType.IF_TEXT -> {
                needText(SequenceLimits.MAX_TEXT_CHARS)
                if (ifDepth >= SequenceLimits.MAX_IF_DEPTH) {
                    errors.add("$at if_text lồng quá ${SequenceLimits.MAX_IF_DEPTH} cấp")
                }
                s.thenSteps.forEachIndexed { i, sub ->
                    validateStep(sub, "$at.then[$i]", ifDepth + 1, errors)
                }
                s.elseSteps.forEachIndexed { i, sub ->
                    validateStep(sub, "$at.else[$i]", ifDepth + 1, errors)
                }
            }
            StepType.SCROLL_UNTIL -> {
                needText(SequenceLimits.MAX_TEXT_CHARS)
                if (s.maxScrolls !in 1..20) errors.add("$at max_scrolls ngoài 1..20")
                val d = (s.direction ?: "down").lowercase()
                if (d !in setOf("up", "down", "left", "right")) {
                    errors.add("$at direction không hợp lệ: $d")
                }
            }
        }
    }

    private fun validateCondition(
        c: WaitCondition, at: String, depth: Int, errors: MutableList<String>,
    ) {
        if (depth > SequenceLimits.MAX_COND_DEPTH) {
            errors.add("$at lồng quá sâu"); return
        }
        when (c) {
            is WaitCondition.TextPresent ->
                if (c.text.isBlank() || c.text.length > SequenceLimits.MAX_TEXT_CHARS) {
                    errors.add("$at text_present thiếu/quá dài")
                }
            is WaitCondition.TextAbsent ->
                if (c.text.isBlank() || c.text.length > SequenceLimits.MAX_TEXT_CHARS) {
                    errors.add("$at text_absent thiếu/quá dài")
                }
            is WaitCondition.PackageForeground ->
                if (!c.pkg.matches(Regex("[A-Za-z0-9_.]+"))) {
                    errors.add("$at package không hợp lệ: ${c.pkg}")
                }
            is WaitCondition.ScreenStable ->
                if (c.stableMs !in 0..5_000) errors.add("$at stable_ms ngoài 0..5000")
            is WaitCondition.All -> {
                if (c.parts.isEmpty()) errors.add("$at all rỗng")
                c.parts.forEachIndexed { i, p -> validateCondition(p, "$at.all[$i]", depth + 1, errors) }
            }
            is WaitCondition.Any -> {
                if (c.parts.isEmpty()) errors.add("$at any rỗng")
                c.parts.forEachIndexed { i, p -> validateCondition(p, "$at.any[$i]", depth + 1, errors) }
            }
        }
    }
}

/**
 * Parse từ Map thuần (coordinator chuyển JSONObject -> Map một lần, hoặc
 * test dựng Map tay). Chấp nhận {steps:[{cmd,args,optional?}], 
 * max_duration_ms?, max_touches?}. Lỗi cấu trúc -> IllegalArgumentException
 * kèm đường dẫn; lỗi giá trị để validator bắt.
 */
object SequenceParser {
    fun parse(root: Map<String, Any?>): SequencePlan {
        val stepsRaw = root["steps"] as? List<*>
            ?: throw IllegalArgumentException("thiếu steps (mảng)")
        return SequencePlan(
            steps = stepsRaw.mapIndexed { i, s -> parseStep(s, "steps[$i]") },
            maxDurationMs = longOf(root["max_duration_ms"], 30_000),
            maxTouches = longOf(root["max_touches"], 40).toInt(),
        )
    }

    private fun parseStep(raw: Any?, at: String): SeqStep {
        val m = raw as? Map<*, *> ?: throw IllegalArgumentException("$at phải là object")
        val cmd = (m["cmd"] as? String)?.lowercase()
            ?: throw IllegalArgumentException("$at thiếu cmd")
        val type = StepType.fromCmd(cmd)
            ?: throw IllegalArgumentException(
                "$at cmd không hỗ trợ: $cmd (hợp lệ: " +
                    StepType.entries.joinToString(",") { it.cmd } + ")"
            )
        @Suppress("UNCHECKED_CAST")
        val args = (m["args"] as? Map<String, Any?>) ?: emptyMap()
        fun str(k: String): String? = args[k] as? String
        fun bool(k: String, d: Boolean = false): Boolean = args[k] as? Boolean ?: d
        fun lng(k: String, d: Long): Long = longOf(args[k], d)
        fun int(k: String, d: Int = 0): Int = longOf(args[k], d.toLong()).toInt()
        return SeqStep(
            type = type,
            text = str("text"),
            exact = bool("exact"),
            x = int("x", int("x1")), y = int("y", int("y1")),
            x2 = int("x2"), y2 = int("y2"),
            direction = str("direction"),
            durationMs = lng("ms", lng("duration_ms", 0)),
            waitMs = lng("wait_ms", 0),
            timeoutMs = lng("timeout_ms", 10_000),
            clear = bool("clear"),
            optional = (m["optional"] as? Boolean ?: false) || bool("optional"),
            pauseAfterMs = lng("pause_after_ms", longOf(m["pause_after_ms"], 0)),
            maxScrolls = int("max_scrolls", 8),
            condition = (args["cond"] as? Map<*, *>)?.let { parseCondition(it, "$at.args.cond") },
            thenSteps = parseStepList(args["then"], "$at.args.then"),
            elseSteps = parseStepList(args["else"], "$at.args.else"),
        )
    }

    private fun parseStepList(raw: Any?, at: String): List<SeqStep> {
        if (raw == null) return emptyList()
        val list = raw as? List<*> ?: throw IllegalArgumentException("$at phải là mảng bước")
        return list.mapIndexed { i, s -> parseStep(s, "$at[$i]") }
    }

    /** cond: {kind:"text_present"|"text_absent"|"package"|"stable"|"all"|"any", ...} */
    fun parseCondition(m: Map<*, *>, at: String = "cond"): WaitCondition {
        val kind = (m["kind"] as? String)?.lowercase()
            ?: throw IllegalArgumentException("$at thiếu kind")
        fun parts(): List<WaitCondition> {
            val list = m["parts"] as? List<*>
                ?: throw IllegalArgumentException("$at.$kind thiếu parts")
            return list.mapIndexed { i, p ->
                val pm = p as? Map<*, *>
                    ?: throw IllegalArgumentException("$at.parts[$i] phải là object")
                parseCondition(pm, "$at.parts[$i]")
            }
        }
        return when (kind) {
            "text_present" -> WaitCondition.TextPresent(
                m["text"] as? String ?: throw IllegalArgumentException("$at thiếu text"),
                m["exact"] as? Boolean ?: false,
            )
            "text_absent" -> WaitCondition.TextAbsent(
                m["text"] as? String ?: throw IllegalArgumentException("$at thiếu text"),
                m["exact"] as? Boolean ?: false,
            )
            "package" -> WaitCondition.PackageForeground(
                m["package"] as? String ?: throw IllegalArgumentException("$at thiếu package"),
                m["prefix"] as? Boolean ?: false,
            )
            "stable" -> WaitCondition.ScreenStable(longOf(m["stable_ms"], 400))
            "all" -> WaitCondition.All(parts())
            "any" -> WaitCondition.Any(parts())
            else -> throw IllegalArgumentException("$at kind không hỗ trợ: $kind")
        }
    }

    private fun longOf(v: Any?, default: Long): Long = when (v) {
        is Number -> v.toLong()
        is String -> v.toLongOrNull() ?: default
        else -> default
    }
}

/** Phần cứng thật do coordinator nối. Ném Exception khi bước không làm được. */
interface StepRunner {
    val probe: ScreenProbe
    val events: EventSource?
    fun tapText(text: String, exact: Boolean)
    fun tapXY(x: Int, y: Int, durationMs: Long)
    fun swipeCoords(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long)
    fun swipeDirection(direction: String, durationMs: Long)
    /** Không được ghi text vào log/kết quả (có thể là mật khẩu/mã). */
    fun input(text: String, clear: Boolean)
    /** Một lần cuộn theo hướng xem nội dung (down = vuốt lên). */
    fun scrollOnce(direction: String)
}

/** Cổng dừng: pause của anh + nút Dừng. Kiểm trước mỗi bước và khi chờ. */
interface ControlGate {
    fun isPaused(): Boolean
    fun isStopRequested(): Boolean
    fun shouldStop(): Boolean = isPaused() || isStopRequested()

    companion object {
        val NONE: ControlGate = object : ControlGate {
            override fun isPaused() = false
            override fun isStopRequested() = false
        }
    }
}

data class StepOutcome(
    val index: Int,
    val cmd: String,
    val ok: Boolean,
    val skipped: Boolean,
    val ms: Long,
    val detail: String = "",
) {
    fun toJson(): String {
        val sb = StringBuilder("{\"i\":$index,\"cmd\":${JsonMini.esc(cmd)},\"ok\":$ok")
        if (skipped) sb.append(",\"skipped\":1")
        sb.append(",\"ms\":").append(ms)
        if (detail.isNotEmpty()) sb.append(",\"detail\":").append(JsonMini.esc(detail.take(160)))
        return sb.append('}').toString()
    }
}

data class SequenceResult(
    val ok: Boolean,
    val outcomes: List<StepOutcome>,
    /** Chỉ số bước kẹt ở cấp gốc; -1 khi chạy hết. */
    val stuckAt: Int,
    val stuckReason: String?,
    val touches: Int,
    val totalMs: Long,
    val timerJson: String,
) {
    fun toJson(): String {
        val sb = StringBuilder("{\"ok\":$ok,\"stuck_at\":$stuckAt")
        stuckReason?.let { sb.append(",\"stuck_reason\":").append(JsonMini.esc(it.take(200))) }
        sb.append(",\"touches\":").append(touches)
        sb.append(",\"total_ms\":").append(totalMs)
        sb.append(",\"timing\":").append(timerJson)
        sb.append(",\"steps\":[")
        outcomes.joinTo(sb, ",") { it.toJson() }
        return sb.append("]}").toString()
    }
}

class SequenceExecutor(
    private val runner: StepRunner,
    private val gate: ControlGate = ControlGate.NONE,
    private val nanoClock: () -> Long = System::nanoTime,
    private val sleeper: (Long) -> Unit = { ms -> if (ms > 0) Thread.sleep(ms) },
) {
    private class Stuck(val reason: String) : Exception(reason)

    fun execute(plan: SequencePlan): SequenceResult {
        val errors = SequenceValidator.validate(plan)
        val timer = StepTimer(nanoClock)
        val startNs = nanoClock()
        if (errors.isNotEmpty()) {
            return SequenceResult(false, emptyList(), 0,
                "Kế hoạch không hợp lệ: ${errors.joinToString("; ")}",
                0, 0, timer.toJson())
        }
        val deadlineNs = startNs + plan.maxDurationMs * 1_000_000
        val state = State(plan, deadlineNs, timer)
        var stuckAt = -1
        var stuckReason: String? = null
        try {
            runSteps(plan.steps, state, depth = 0)
        } catch (e: Stuck) {
            stuckAt = state.currentTopIndex
            stuckReason = e.reason
        }
        val totalMs = (nanoClock() - startNs) / 1_000_000
        return SequenceResult(
            ok = stuckReason == null,
            outcomes = state.outcomes,
            stuckAt = stuckAt,
            stuckReason = stuckReason,
            touches = state.touches,
            totalMs = totalMs,
            timerJson = timer.toJson(),
        )
    }

    private inner class State(
        val plan: SequencePlan,
        val deadlineNs: Long,
        val timer: StepTimer,
    ) {
        val outcomes = ArrayList<StepOutcome>()
        var touches = 0
        var currentTopIndex = 0

        fun remainingMs(): Long = (deadlineNs - nanoClock()) / 1_000_000

        fun touch() {
            touches++
            if (touches > plan.maxTouches) {
                throw Stuck("Vượt trần chạm ${plan.maxTouches}")
            }
        }

        fun checkGateAndDeadline() {
            if (gate.isStopRequested()) throw Stuck("Anh đã bấm Dừng")
            if (gate.isPaused()) throw Stuck("Đang tạm dừng — giữ nguyên, chờ Tiếp tục")
            if (remainingMs() <= 0) throw Stuck("Hết trần thời gian ${plan.maxDurationMs}ms")
        }
    }

    private fun runSteps(steps: List<SeqStep>, state: State, depth: Int) {
        steps.forEachIndexed { i, step ->
            if (depth == 0) state.currentTopIndex = i
            state.checkGateAndDeadline()
            val stepStart = nanoClock()
            try {
                val detail = runStep(step, state, depth)
                state.outcomes.add(StepOutcome(i, step.type.cmd, true, false,
                    (nanoClock() - stepStart) / 1_000_000, detail))
            } catch (e: Stuck) {
                state.outcomes.add(StepOutcome(i, step.type.cmd, false, false,
                    (nanoClock() - stepStart) / 1_000_000, e.reason ?: "kẹt"))
                throw e
            } catch (e: Exception) {
                val reason = e.message ?: e.javaClass.simpleName
                if (step.optional) {
                    state.outcomes.add(StepOutcome(i, step.type.cmd, false, true,
                        (nanoClock() - stepStart) / 1_000_000, reason))
                } else {
                    state.outcomes.add(StepOutcome(i, step.type.cmd, false, false,
                        (nanoClock() - stepStart) / 1_000_000, reason))
                    throw Stuck("Bước $i ${step.type.cmd}: $reason")
                }
            }
            if (step.pauseAfterMs > 0 && i < steps.lastIndex) {
                // Chờ MỘT sự kiện đổi màn hình thay ngủ mù, trần pauseAfterMs:
                // giao diện chuyển xong là đi bước tiếp ngay.
                state.timer.stage(Stage.WAIT) { waitOneEvent(step.pauseAfterMs) }
            }
        }
    }

    private fun runStep(step: SeqStep, state: State, depth: Int): String =
        when (step.type) {
            StepType.TAP_TEXT -> {
                val text = step.text!!
                if (step.waitMs > 0) {
                    val r = awaitCondition(
                        WaitCondition.TextPresent(text, step.exact),
                        minOf(step.waitMs, state.remainingMs()), state,
                    )
                    if (!r.satisfied) throw Stuck("Chờ ${step.waitMs}ms không thấy \"$text\"")
                }
                state.touch()
                state.timer.stage(Stage.GESTURE) { runner.tapText(text, step.exact) }
                "tapped:${text.take(40)}"
            }
            StepType.TAP_XY -> {
                state.touch()
                state.timer.stage(Stage.GESTURE) {
                    runner.tapXY(step.x, step.y, step.durationMs)
                }
                "tapped:${step.x},${step.y}"
            }
            StepType.SWIPE -> {
                state.touch()
                state.timer.stage(Stage.GESTURE) {
                    val dir = step.direction
                    if (dir != null) runner.swipeDirection(dir, step.durationMs)
                    else runner.swipeCoords(step.x, step.y, step.x2, step.y2, step.durationMs)
                }
                "swiped"
            }
            StepType.INPUT -> {
                state.timer.stage(Stage.GESTURE) { runner.input(step.text!!, step.clear) }
                "input_len:${step.text!!.length}" // chỉ độ dài, không nội dung
            }
            StepType.WAIT_FOR -> {
                val cond = step.condition!!
                val r = awaitCondition(
                    cond, minOf(step.timeoutMs, state.remainingMs()), state,
                )
                if (!r.satisfied) {
                    throw Stuck("wait_for hết ${step.timeoutMs}ms: ${cond.describe()}")
                }
                "waited_ms:${r.waitedMs},checks:${r.checks}"
            }
            StepType.IF_TEXT -> {
                val text = step.text!!
                val found = if (step.waitMs > 0) {
                    awaitCondition(
                        WaitCondition.TextPresent(text, step.exact),
                        minOf(step.waitMs, state.remainingMs()), state,
                    ).satisfied
                } else {
                    state.timer.stage(Stage.TREE) { runner.probe.hasText(text, step.exact) }
                }
                val branch = if (found) step.thenSteps else step.elseSteps
                runSteps(branch, state, depth + 1)
                "branch:${if (found) "then" else "else"}"
            }
            StepType.SCROLL_UNTIL -> {
                val text = step.text!!
                val dir = step.direction ?: "down"
                var scrolls = 0
                while (true) {
                    state.checkGateAndDeadline()
                    val found = state.timer.stage(Stage.TREE) {
                        runner.probe.hasText(text, step.exact)
                    }
                    if (found) break
                    if (scrolls >= step.maxScrolls) {
                        throw Stuck("Cuộn ${step.maxScrolls} lần không thấy \"$text\"")
                    }
                    state.touch()
                    state.timer.stage(Stage.GESTURE) { runner.scrollOnce(dir) }
                    scrolls++
                    if (step.pauseAfterMs > 0) sleeper(minOf(step.pauseAfterMs, 1_000))
                }
                "found_after_scrolls:$scrolls"
            }
        }

    private fun waitOneEvent(timeoutMs: Long) {
        val events = runner.events
        if (events == null) {
            sleeper(timeoutMs)
            return
        }
        val latch = java.util.concurrent.CountDownLatch(1)
        val sub = events.subscribe { latch.countDown() }
        try {
            latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        } finally {
            runCatching { sub.close() }
        }
    }

    private fun awaitCondition(
        cond: WaitCondition, timeoutMs: Long, state: State,
    ): WaitResult = state.timer.stage(Stage.WAIT) {
        WaitEngine(runner.probe, runner.events, nanoClock)
            .await(cond, timeoutMs.coerceAtLeast(0)) { gate.shouldStop() }
    }
}
