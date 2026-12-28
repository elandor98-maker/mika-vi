package com.wangzan101.mika.settings

import com.wangzan101.mika.core.model.CallHints
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.HintedChatModel
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.RotatableChatModel
import com.wangzan101.mika.core.model.StreamingChatModel
import com.wangzan101.mika.core.model.ToolSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Chuỗi dự phòng nhiều nhà cung cấp (bản Phòng AI): gọi lần lượt từng mô hình trong [links];
 * khi một nhà sập vì hết hạn mức / quá tải / lỗi máy chủ / mất mạng / key chết / model không còn
 * (xem [isFailoverWorthy]) thì tự chuyển sang nhà kế tiếp ngay trong cùng một lần gọi, thay vì để
 * cả tác vụ chết theo. Nhà nào vừa sập sẽ bị bỏ qua một lúc (bảng [deadUntilMs]) để các bước sau
 * của tác vụ không tốn thời gian gõ lại cánh cửa đã khóa. Lỗi thuộc về nội dung/yêu cầu
 * (mô hình từ chối nội dung...) thì ném ra ngay — nhà khác cũng không cứu được.
 * Với đường truyền dần (streaming): chỉ được chuyển nhà khi CHƯA có chữ nào tới người dùng;
 * đã hiện chữ rồi mà đứt thì ném lỗi ra, tránh in trùng hai câu trả lời.
 *
 * Phòng AI v3.5 thêm ba cơ chế (xem KeyStatus.kt về các bảng dùng chung):
 * - [linkGates]: cổng theo trạng thái key ĐÃ LƯU — mắt xích biết là key chết ([LinkGate.Dead]) bị bỏ qua hẳn,
 *   mắt xích đang cooldown ([LinkGate.Cooling]) chỉ thử sau khi mọi mắt xích sẵn sàng đã trượt;
 *   nhờ vậy lần thử ĐẦU TIÊN của một tác vụ rơi vào key đang sống nếu có key sống.
 * - Đồng hồ key ì: chờ byte/chữ ĐẦU TIÊN tối đa [firstByteTimeoutMs] (180 giây — suy luận mức
 *   tối đa có khi nghĩ lâu mới ra chữ đầu, cắt sớm là giết oan), sau khi đã có chữ thì im lặng
 *   quá [streamIdleTimeoutMs] (30 giây) mới cắt, tính là lỗi hạ tầng rồi chuyển mắt xích khác.
 * - [neverStop] (chỉ chuỗi mô hình chính): mọi mắt xích đều trượt vì lỗi TẠM THỜI (giới hạn theo phút,
 *   máy chủ, mạng, đứt truyền) thì KHÔNG ném lỗi dừng tác vụ — chờ mắt xích sớm nhất mở lại cooldown
 *   rồi vòng lại TỪ MẮT XÍCH ĐẦU. Chỉ dừng khi mọi key đều chết vì xác thực ([ModelError.AllKeysDead])
 *   hoặc mọi key còn lại đều hết lượt ngày ([ModelError.AllDailyQuotaExhausted]).
 */
class FailoverChatModel(
    private val links: List<ChatModel>,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    /**
     * Danh tính từng mắt xích (hãng + số thứ tự key, xem [ServingLink]) để báo trạng thái key (Phòng AI v3.4);
     * không truyền thì không báo gì, hành vi y như cũ. Các [onAttempt]/[onServed]/[onFailed]/[onSwitch]
     * chỉ là chỗ BÁO sự kiện ra ngoài (ProviderStore ghi lại, hiện lên màn hình); logic chuyển nhà không đổi.
     */
    private val linkIds: List<ServingLink> = emptyList(),
    /** Một mắt xích bắt đầu được gọi dùng. */
    private val onAttempt: (ServingLink) -> Unit = {},
    /** Một mắt xích vừa chạy ngon một lần gọi. */
    private val onServed: (ServingLink, Long) -> Unit = { _, _ -> },
    /** Một mắt xích vừa sập vì lỗi đáng chuyển nhà; kèm thời điểm nó hết bị bỏ qua (cooldown). */
    private val onFailed: (ServingLink, ModelError, Long) -> Unit = { _, _, _ -> },
    /** Vừa chuyển từ một mắt xích sang mắt xích KHÁC vì lỗi hết lượt / key chết; lần chọn đầu tiên của một lượt không tính. */
    private val onSwitch: (ServingLink, ServingLink, ModelError) -> Unit = { _, _, _ -> },
    /** Cổng từng mắt xích theo trạng thái key đã lưu (v3.5, xem [LinkGate]); thiếu thì mọi mắt xích đều [LinkGate.Ready]. */
    private val linkGates: List<LinkGate> = emptyList(),
    /**
     * Hạn cooldown ĐÃ LƯU ĐĨA của từng mắt xích (epoch ms, 0 = không): chuỗi dựng lại phải tôn
     * trọng hạn này — key vừa bị giới hạn ở vòng trước không bị gõ lại ngay khi chuỗi mới dựng
     * (Phòng AI 3.12). Phần còn lại bị kẹp trần [MAX_KEY_COOLDOWN_MS] = 5 giây (anh chốt
     * 20:29 23/12/2026: không chờ 1 phút hay lâu hơn) như mọi cooldown.
     */
    private val linkCooldownUntilMs: List<Long> = emptyList(),
    /** Chuỗi mô hình chính: lỗi tạm thời ở mọi mắt xích thì chờ cooldown rồi vòng lại, không dừng (v3.5). */
    private val neverStop: Boolean = false,
    /**
     * Sắp phải chờ cooldown trước vòng thử tiếp theo: báo MỌI lần chờ (kèm số ms) để tầng ngoài
     * nhả slot hàng đợi ngay (waitingCooldown) và hiện câu chờ khi chờ đủ lâu.
     */
    private val onWait: (Long) -> Unit = {},
    /** Chờ hồi âm/chữ đầu tiên tối đa bao lâu thì coi là key ì và cắt (suy luận max: 180 giây). */
    private val firstByteTimeoutMs: Long = DEFAULT_FIRST_BYTE_TIMEOUT_MS,
    /** Đã có chữ rồi mà im lặng quá lâu này thì coi là đứt truyền và cắt (30 giây). */
    private val streamIdleTimeoutMs: Long = DEFAULT_STREAM_IDLE_TIMEOUT_MS,
    /** Chỗ chờ cooldown khi vòng lại (v3.5); tách ra để test đi theo đồng hồ giả. */
    private val delayer: suspend (Long) -> Unit = { delay(it) },
    /** Đua 3 nhà đầu song song (chuỗi chính thật); test/mặc định xoay tuần tự. */
    private val raceProviders: Boolean = false,
    /** Đo từng nhà: (link, firstByteMs -1 nếu chưa, totalMs, có tool-call). */
    private val onTiming: (ServingLink, Long, Long, Boolean) -> Unit = { _, _, _, _ -> },
    /** 3.61: nha nhe nhanh (Groq gpt-oss) chi dua viec don gian muc thap; viec kho khong dung. */
    private val simpleOnlyLinks: Set<Int> = emptySet(),
) : StreamingChatModel, RotatableChatModel, HintedChatModel {
    override var callHints: CallHints = CallHints()
    init {
        require(links.isNotEmpty()) { "Chuỗi dự phòng cần ít nhất một mô hình" }
    }

    override val capabilities: Capabilities get() = links.first().capabilities
    override val name: String get() = links.first().name

    // Khởi tạo từ cooldown đã lưu đĩa, kẹp phần còn lại trong trần 5 giây để một hạn cũ
    // dài bất thường (vd 44 phút ghi từ bản cũ) không treo chuỗi mới.
    private val deadUntilMs = LongArray(links.size) { i ->
        val until = linkCooldownUntilMs.getOrElse(i) { 0L }
        if (until <= 0L) 0L else minOf(until, nowMs() + MAX_KEY_COOLDOWN_MS)
    }

    /** Mắt xích vừa trả lời ngon gần nhất — nhà vừa bỏ cuộc bằng chữ sẽ bị bỏ qua khi xoay. */
    @Volatile private var lastServedIndex = -1
    private val attemptStartMs = java.util.concurrent.ConcurrentHashMap<Int, Long>()
    @Volatile private var passRanks: Map<Int, Int> = emptyMap()
    private fun longLane(i: Int) = callHints.simpleTask && callHints.forceToolCall // 3.60: dua MOI nha muc thap song song, nha ra batch truoc thang, nha cham bi huy
    private val firstByteMs = java.util.concurrent.ConcurrentHashMap<Int, Long>()

    /**
     * Xoay nhà sau khi mô hình bỏ cuộc bằng chữ/chưa hoàn thành (anh chốt 26/12/2026):
     * mắt xích vừa gánh bị cooldown một nhịp tối đa 5 giây, lần gọi kế tiếp trong cùng
     * nhiệm vụ rơi vào nhà/key kế tiếp còn sẵn sàng. Chuỗi một mắt xích thì giữ nguyên
     * (chờ cooldown rồi thử lại chính nó qua cơ chế neverStop, không dừng nhiệm vụ).
     */
    override fun rotateAfterGiveUp() {
        if (links.size < 2) return
        val i = lastServedIndex
        if (i in links.indices) deadUntilMs[i] = nowMs() + MAX_KEY_COOLDOWN_MS
    }

    /** Mắt xích vừa sập vì lỗi đáng thông báo (hết lượt / key chết) và lỗi đó; chờ mắt xích khác chạy ngon thì báo [onSwitch]. */
    private var pendingSwitchFrom = -1
    private var pendingSwitchError: ModelError? = null

    override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply =
        execute { i ->
            attemptStartMs[i] = nowMs(); firstByteMs.remove(i)
            (links[i] as? HintedChatModel)?.callHints = callHints
            linkIds.getOrNull(i)?.let(onAttempt)
            try {
                AttemptResult.Ok(withIdleTimeout(hardCapMs = if (longLane(i)) SIMPLE_LONG_LANE_MS else if (callHints.simpleTask) SIMPLE_STREAM_CAP_MS else if (callHints.fastReasoning && !callHints.forceToolCall) FAST_CHAT_CAP_MS else if (raceProviders) ELITE_RACE_CAP_MS else firstByteTimeoutMs, firstByteMs = if (longLane(i)) SIMPLE_RACE_IDLE_MS else if (callHints.simpleTask) SIMPLE_FIRST_BYTE_MS else if (callHints.fastReasoning && !callHints.forceToolCall) FAST_CHAT_FIRST_BYTE_MS else if (raceProviders) ELITE_FIRST_BYTE_MS else firstByteTimeoutMs, idleMs = if (longLane(i)) SIMPLE_RACE_IDLE_MS else if (callHints.simpleTask) SIMPLE_FIRST_BYTE_MS else if (callHints.fastReasoning && !callHints.forceToolCall) FAST_CHAT_FIRST_BYTE_MS else if (raceProviders) ELITE_STREAM_IDLE_MS else streamIdleTimeoutMs) { links[i].complete(system, messages, tools) })
            } catch (e: IdleTimeoutException) {
                // Key ì: quá lâu không có hồi âm → tính là lỗi hạ tầng (cooldown ngắn), chuyển mắt xích khác.
                AttemptResult.Fail(ModelError.Network(), fatal = false)
            } catch (e: ModelError) {
                AttemptResult.Fail(e, fatal = !e.isFailoverWorthy())
            }
        }

    override suspend fun completeStreaming(
        system: String, messages: List<Message>, tools: List<ToolSpec>, onText: (String) -> Unit,
    ): ModelReply {
        // Đua nhiều nhà: giữ chữ từng nhà riêng, chỉ nhà thắng mới phát ra màn hình.
        val buffered = java.util.concurrent.ConcurrentHashMap<Int, StringBuilder>()
        fun emit(i: Int, text: String) {
            if (!raceProviders) { onText(text); return }
            if (text.isEmpty()) buffered[i]?.setLength(0)
            else buffered.getOrPut(i) { StringBuilder() }.append(text)
        }
        return execute(onWinner = { i -> buffered[i]?.toString()?.takeIf { it.isNotEmpty() }?.let(onText) }) { i ->
        val link = links[i]
        var emitted = false
        attemptStartMs[i] = nowMs(); firstByteMs.remove(i)
        (links[i] as? HintedChatModel)?.callHints = callHints
        linkIds.getOrNull(i)?.let(onAttempt)
        try {
            val reply = withIdleTimeout(hardCapMs = if (longLane(i)) SIMPLE_LONG_LANE_MS else if (callHints.simpleTask) SIMPLE_STREAM_CAP_MS else if (callHints.fastReasoning && !callHints.forceToolCall) FAST_CHAT_CAP_MS else if (raceProviders) ELITE_RACE_CAP_MS else STREAM_PROGRESS_CAP_MS, firstByteMs = if (longLane(i)) SIMPLE_RACE_IDLE_MS else if (callHints.simpleTask) SIMPLE_FIRST_BYTE_MS else if (callHints.fastReasoning && !callHints.forceToolCall) FAST_CHAT_FIRST_BYTE_MS else if (raceProviders) ELITE_FIRST_BYTE_MS else firstByteTimeoutMs, idleMs = if (longLane(i)) SIMPLE_RACE_IDLE_MS else if (callHints.simpleTask) SIMPLE_FIRST_BYTE_MS else if (callHints.fastReasoning && !callHints.forceToolCall) FAST_CHAT_FIRST_BYTE_MS else if (raceProviders) ELITE_STREAM_IDLE_MS else streamIdleTimeoutMs) { bump ->
                if (link is StreamingChatModel) {
                    link.completeStreaming(system, messages, tools) { text ->
                        if (!emitted) firstByteMs[i] = nowMs() - (attemptStartMs[i] ?: nowMs())
                        emitted = true
                        bump()
                        emit(i, text)
                    }
                } else {
                    val r = link.complete(system, messages, tools)
                    r.parts.filterIsInstance<Part.Text>().joinToString("") { it.text }
                        .takeIf { it.isNotEmpty() }?.let { text ->
                            emitted = true
                            bump()
                            emit(i, text)
                        }
                    r
                }
            }
            AttemptResult.Ok(reply)
        } catch (e: IdleTimeoutException) {
            // Đang truyền mà đứng im quá lâu = đứt truyền; chưa ra chữ nào = key ì. Cả hai đều
            // xoay mắt xích khác được: đã phát chữ thì xoá nháp trên màn hình trước (onText rỗng)
            // để câu trả lời của mắt xích kế không chồng lên đoạn dở (anh chốt 23/12/2026:
            // timeout/key lỗi không bao giờ dừng tác vụ chờ bấm tay).
            if (emitted) emit(i, "")
            val err = if (emitted) ModelError.StreamCut() else ModelError.Network()
            AttemptResult.Fail(err, fatal = false)
        } catch (e: ModelError) {
            // Kể cả đã phát chữ: lỗi key/auth/hết lượt/thượng nguồn vẫn xoay key khác + thử lại;
            // xoá nháp dở trước để không in trùng hai câu trả lời.
            val worthy = e.isFailoverWorthy()
            if (emitted && worthy) emit(i, "")
            AttemptResult.Fail(e, fatal = !worthy)
        }
        }
    }

    /** Kết quả một lần thử một mắt xích: [Ok] mang hồi âm về; [Fail.fatal] = ném ra ngay (lỗi không đáng chuyển nhà, hoặc streaming đã phát chữ). */
    private sealed interface AttemptResult {
        data class Ok(val reply: ModelReply) : AttemptResult
        data class Fail(val error: ModelError, val fatal: Boolean) : AttemptResult
    }

    /** Kết luận khi mọi mắt xích đều đã trượt trong lần gọi này (chế độ [neverStop]). */
    private enum class Aggregate { Temporary, AllAuth, AllDaily, Permanent }

    /**
     * Vòng chạy của chuỗi: từng vòng thử các mắt xích chưa chết hẳn (sẵn sàng trước, đang cooldown sau).
     * Chế độ cũ ([neverStop] = false): đúng một vòng rồi ném lỗi cuối như trước nay.
     * Chế độ [neverStop]: vòng lại sau khi chờ cooldown nếu vẫn còn mắt xích chỉ bị chặn tạm thời;
     * chỉ ném lỗi khi mọi key đều chết / hết lượt ngày / lỗi vĩnh viễn khác.
     */
    private suspend fun execute(onWinner: (Int) -> Unit = {}, attempt: suspend (Int) -> AttemptResult): ModelReply {
        // 3.63 log ly do tung nha vang/loai: chuoi that + simpleOnly + cong + cooldown.
        callHints.onProviderTiming?.invoke("CHAIN simple=" + callHints.simpleTask + " forceTool=" + callHints.forceToolCall + " " +
            links.indices.joinToString(",") { i ->
                val id = linkIds.getOrNull(i)
                (id?.providerName ?: links[i].name) + ":" + (id?.model ?: "?") +
                    (if (i in simpleOnlyLinks) "[nhanh]" else "") +
                    (if (gateOf(i) == LinkGate.Dead) "[key-chet]" else if (gateOf(i) == LinkGate.Cooling) "[cooling]" else "") +
                    (if (nowMs() < deadUntilMs[i]) "[cooldown]" else "")
            })
        // 3.71: chat thuong/viec don gian han chot 9 giay tron vong dua, het han nem loi ngay
        // khong vong lai cooldown keo dai >10 giay (do that 3.70 chat thuong 38 giay chua xong).
        val executeStartMs = nowMs()
        val fastDeadlineMs = if ((callHints.fastReasoning && !callHints.forceToolCall) || callHints.simpleTask) FAST_CHAT_CAP_MS else Long.MAX_VALUE
        val lastErrors = arrayOfNulls<ModelError>(links.size)
        val immediateFails = mutableSetOf<Int>() // 3.68 da ghi cooldown ngay, vong sau khong ghi trung
        var last: ModelError? = null
        var failedPasses = 0
        while (true) {
            if (nowMs() - executeStartMs >= fastDeadlineMs) throw last ?: ModelError.Network()
            val order = passOrder()
            // Mọi mắt xích đều đã biết là key chết (cổng Dead từ trạng thái đã lưu): khỏi thử, dừng ngay với tín hiệu rõ ràng.
            if (order.isEmpty()) throw ModelError.AllKeysDead()
            val now = nowMs()
            val due = order.filter { now >= deadUntilMs[it] }
            if (due.isEmpty() && neverStop) {
                // Mắt xích nào cũng đang trong cooldown của chính lần gọi này: chờ mắt xích sớm nhất mở lại rồi vòng tiếp.
                val earliest = order.minOf { deadUntilMs[it] }
                awaitCooldown(earliest - now)
                // Đã chờ đủ phần còn lại (trần chờ 5 giây khớp trần cooldown): mắt xích sớm
                // nhất coi như mở lại, không phụ thuộc đồng hồ có tiến đúng bằng thời gian chờ
                // hay không (test thời gian ảo chờ không tiến đồng hồ thật sẽ quay vòng rỗng).
                order.filter { deadUntilMs[it] <= earliest }.forEach { deadUntilMs[it] = 0L }
                continue
            }
            val pass = if (neverStop) due else due.ifEmpty { order }
            immediateFails.clear()
            passRanks = pass.withIndex().associate { (idx, linkIdx) -> linkIdx to idx }
            // Hedge đua rộng sớm (3.50): mở 3 nhà đầu, cứ 6 giây chưa nhà thắng mở thêm 3 nhà
            // kế (giữ nhà cũ chạy tiếp, không chờ trọn cụm 45s); nhà thắng hủy hết nhà còn lại.
            val resultsAll = coroutineScope {
                val deferred = mutableListOf<kotlinx.coroutines.Deferred<Pair<Int, AttemptResult>>>()
                val starts = mutableMapOf<Int, Long>()
                var nextIdx = 0
                var winner: Pair<Int, AttemptResult.Ok>? = null
                val done = mutableListOf<Pair<Int, AttemptResult>>()
                var lastLaunchMs = 0L
                // 3.68: viec kho/nao dua SONG SONG moi nha elite cung luc, nha dung dau tien thang;
                // nha het luot/loi loai ngay ghi cooldown, khong xoay tuan tu 12-16s/nha.
                fun usable(r: AttemptResult): Boolean {
                    if (r !is AttemptResult.Ok) return false
                    if (callHints.forceToolCall) return r.reply.parts.any { it is Part.ToolCall }
                    if (!raceProviders) return true
                    return r.reply.parts.any { it is Part.ToolCall || (it is Part.Text && it.text.isNotBlank()) }
                }
                while (winner == null) {
                    val canLaunch = nextIdx < pass.size && (deferred.none { it.isActive } || raceProviders)
                    if (canLaunch) {
                        val batch = if (raceProviders) pass.size - nextIdx else 1
                        repeat(minOf(batch, pass.size - nextIdx)) {
                            val i = pass[nextIdx++]; starts[i] = nowMs()
                            deferred += async { i to attempt(i) }
                        }
                        lastLaunchMs = nowMs()
                    }
                    delay(50)
                    deferred.filter { it.isCompleted }.forEach { d ->
                        val r = d.await()
                        if (r !in done) {
                            done += r
                            when {
                                usable(r.second) && winner == null -> winner = r.first to (r.second as AttemptResult.Ok)
                                r.second is AttemptResult.Fail && !(r.second as AttemptResult.Fail).fatal -> {
                                    // Loai ngay + cooldown ngay khi biet het luot, khong cho het vong.
                                    val e = (r.second as AttemptResult.Fail).error
                                    last = e; lastErrors[r.first] = e
                                    // Do truoc, ghi cooldown/xoa key Auth sau: onTiming sau khi xoa
                                    // se tao lai status cho key ke tiep lam lech chi so.
                                    linkIds.getOrNull(r.first)?.let { link ->
                                        onTiming(link, firstByteMs[r.first] ?: -1L, nowMs() - (starts[r.first] ?: nowMs()), false)
                                        callHints.onProviderTiming?.invoke(timingLine(link, firstByteMs[r.first] ?: -1L, nowMs() - (starts[r.first] ?: nowMs()), false, won = false))
                                    }
                                    onFailedLink(r.first, e)
                                    immediateFails += r.first
                                }
                                r.second is AttemptResult.Ok && raceProviders && !callHints.forceToolCall -> {
                                    val e = ModelError.BadResponse("Nhà trả lời rỗng ở lượt đua song song")
                                    last = e; lastErrors[r.first] = e; onFailedLink(r.first, e); immediateFails += r.first
                                }
                            }
                        }
                    }
                    if (nextIdx >= pass.size && deferred.none { it.isActive }) break
                }
                deferred.forEach { if (it.isActive) it.cancel() }
                val ordered = if (winner != null) listOf(winner!!.first to (winner!!.second as AttemptResult)) + done.filter { it.first != winner!!.first } else done
                ordered.map { (i, r) -> Triple(i, r, starts[i] ?: nowMs()) }
            }
            for ((i, r, startMs) in resultsAll.sortedBy { when { it.second is AttemptResult.Fail -> 0; (it.second as AttemptResult.Ok).reply.parts.none { p -> p is Part.ToolCall } -> 1; else -> 2 } }) { // fail/khong-tool truoc thang: ghi do + ha hang roi moi tra nha thang
                when (r) {
                    is AttemptResult.Ok -> {
                        if (i in immediateFails) {
                            val anyUsable = resultsAll.any { (_, rr, _) -> rr is AttemptResult.Ok &&
                                rr.reply.parts.any { it is Part.ToolCall || (it is Part.Text && it.text.isNotBlank()) } }
                            if (anyUsable) continue
                            onServedLink(i, (nowMs() - startMs).coerceAtLeast(0L))
                            return r.reply
                        }
                        if (callHints.forceToolCall && r.reply.parts.none { it is Part.ToolCall }) {
                            // Ép công cụ mà chỉ trả chữ/reasoning: không thắng, hạ nhà này xoay tiếp.
                            linkIds.getOrNull(i)?.let { link ->
                                onTiming(link, firstByteMs[i] ?: -1L, nowMs() - startMs, false)
                                callHints.onProviderTiming?.invoke(timingLine(link, firstByteMs[i] ?: -1L, nowMs() - startMs, false, won = false))
                            }
                            val err = ModelError.BadResponse("Nhà không gọi công cụ ở lượt ép công cụ")
                            last = err; lastErrors[i] = err; onFailedLink(i, err)
                            continue
                        }
                        onWinner(i)
                        linkIds.getOrNull(i)?.let { link ->
                            val hasTool = r.reply.parts.any { part -> part is Part.ToolCall }
                            onTiming(link, firstByteMs[i] ?: -1L, nowMs() - startMs, hasTool)
                            callHints.onProviderTiming?.invoke(timingLine(link, firstByteMs[i] ?: -1L, nowMs() - startMs, hasTool, won = true))
                        }
                        onServedLink(i, (nowMs() - startMs).coerceAtLeast(0L))
                        return r.reply
                    }
                    is AttemptResult.Fail -> {
                        if (i in immediateFails) continue
                        linkIds.getOrNull(i)?.let { link ->
                            onTiming(link, firstByteMs[i] ?: -1L, nowMs() - startMs, false)
                            callHints.onProviderTiming?.invoke(timingLine(link, firstByteMs[i] ?: -1L, nowMs() - startMs, false, won = false))
                        }
                        if (r.fatal && resultsAll.none { it.second is AttemptResult.Ok }) throw r.error // 3.68 nha khac thang thi loi fatal mot nha khong giet vong dua
                        last = r.error
                        lastErrors[i] = r.error
                        onFailedLink(i, r.error)
                    }
                }
            }
            if (!neverStop) throw last ?: ModelError.BadResponse("Tất cả các nhà cung cấp đều đang không dùng được")
            // Mọi mắt xích còn sống đều báo ngữ cảnh quá dài: chờ/xoay key không cứu được,
            // phải trả lỗi lên tầng gọi để nén ngữ cảnh rồi gửi lại (xem ModelCaller).
            val contextOnly = eligibleIndices().all {
                gateOf(it) == LinkGate.Dead || lastErrors[it] is ModelError.ContextTooLong
            } && eligibleIndices().any { lastErrors[it] is ModelError.ContextTooLong }
            if (contextOnly) throw ModelError.ContextTooLong()
            when (aggregate(lastErrors)) {
                Aggregate.Temporary -> {
                    // Trượt trọn mấy vòng liên tiếp: ném tín hiệu dựng lại chuỗi để key/cấu hình
                    // vừa sửa trong lúc chờ được nhặt ngay, thay vì quay mãi trên chuỗi cũ.
                    failedPasses++
                    if (failedPasses >= MAX_FAILED_PASSES_BEFORE_REBUILD) throw ModelError.ChainStale()
                    // Mốc mở lại sớm nhất trong các mắt xích còn cứu được: mắt xích lỗi tạm thời
                    // vòng này, và mắt xích chưa thử vì còn cooldown đĩa (lastErrors còn trống).
                    val earliest = eligibleIndices()
                        .filter {
                            gateOf(it) != LinkGate.Dead &&
                                (lastErrors[it] == null || failureClassOf(lastErrors[it]!!) == FailureClass.Temporary)
                        }
                        .minOf { deadUntilMs[it] }
                    awaitCooldown(earliest - nowMs())
                    // Như trên: đã chờ đủ thì mắt xích tới hạn sớm nhất mở lại ngay vòng sau.
                    eligibleIndices().filter { deadUntilMs[it] in 1..earliest }.forEach { deadUntilMs[it] = 0L }
                }
                Aggregate.AllAuth -> throw ModelError.AllKeysDead()
                Aggregate.AllDaily -> throw ModelError.AllDailyQuotaExhausted()
                // Mọi mắt xích còn lại đều lỗi cấu hình vĩnh viễn (model không tồn tại / mức
                // suy luận bị từ chối): chờ hay dựng lại chuỗi y hệt không hết — ném lỗi gốc
                // rõ ràng thay vì vòng vô hạn (Phòng AI 3.12).
                Aggregate.Permanent -> throw lastErrors.firstOrNull {
                    it != null && failureClassOf(it) == FailureClass.OtherPermanent
                } ?: last ?: ModelError.BadResponse("Tất cả các nhà cung cấp đều đang không dùng được")
            }
        }
    }

    /**
     * Phân loại tổng hợp các lỗi đã gặp trong lần gọi này (mắt xích cổng [LinkGate.Dead] tính là chết vì xác thực):
     * còn mắt xích nào chỉ bị chặn tạm thời → [Aggregate.Temporary]; mọi mắt xích đều chết vì xác thực → [Aggregate.AllAuth];
     * mắt xích còn lại đều hết lượt ngày THẬT của nhà cung cấp → [Aggregate.AllDaily] (chỉ hết ngân sách Token
     * nội bộ theo ngày — DailyBudgetExceeded — thì giữ lỗi gốc như cũ, xem ProviderStore.checkDailyBudget).
     */
    private fun aggregate(lastErrors: Array<ModelError?>): Aggregate {
        var temporary = false
        var daily = false
        var permanent = false
        for (i in eligibleIndices()) {
            val cls = when {
                gateOf(i) == LinkGate.Dead -> FailureClass.AuthDead
                lastErrors[i] != null -> failureClassOf(lastErrors[i]!!)
                // Chưa thử trong vòng này (đang cooldown từ trước): hết cooldown sẽ được thử,
                // nên tính là tạm thời — chờ rồi vòng lại, không kết luận dừng.
                else -> FailureClass.Temporary
            }
            when (cls) {
                FailureClass.Temporary -> temporary = true
                FailureClass.OtherPermanent -> permanent = true
                FailureClass.DailyUsed -> daily = true
                FailureClass.AuthDead -> Unit
            }
        }
        return when {
            temporary -> Aggregate.Temporary
            // Kể cả hết ngân sách Token ngày NỘI BỘ (DailyBudgetExceeded): giữ nhiệm vụ chờ
            // lượt mở lại/key mới như hết lượt ngày của nhà cung cấp, không ném dừng tác vụ.
            // Hết lượt ngày thắng lỗi vĩnh viễn của mắt xích khác: key mới/lượt mở lại vẫn
            // có thể cứu qua mắt xích hết lượt, còn mắt xích vĩnh viễn thì bị bỏ qua.
            daily -> Aggregate.AllDaily
            permanent -> Aggregate.Permanent
            else -> Aggregate.AllAuth
        }
    }

    /** Chờ trước vòng thử tiếp theo: kẹp trong [MIN_WAIT_MS]..[MAX_WAIT_MS] = 0,5–5 giây (anh chốt 20:29 23/12/2026: thử lại ngay vài giây, không chờ 1 phút). */
    private suspend fun awaitCooldown(rawWaitMs: Long) {
        val wait = rawWaitMs.coerceIn(MIN_WAIT_MS, MAX_WAIT_MS)
        // Báo mọi lần chờ, kể cả ngắn: tầng ngoài nhả slot hàng đợi ngay khi bắt đầu chờ
        // (waitingCooldown); câu chờ trên giao diện tự lọc theo ngưỡng ở nơi nhận.
        onWait(wait)
        delayer(wait)
    }

    private fun eligibleIndices(): List<Int> = links.indices.filter { callHints.simpleTask || callHints.fastReasoning || it !in simpleOnlyLinks } // 3.68 chat thuong Groq nhanh dua cung elite

    private fun gateOf(i: Int): LinkGate = linkGates.getOrNull(i) ?: LinkGate.Ready

    /**
     * Thứ tự thử trong một vòng: mắt xích sẵn sàng (không cổng [LinkGate.Cooling], không cooldown nội bộ) trước,
     * đang cooldown sau; mắt xích [LinkGate.Dead] bị loại hẳn. Thứ tự gốc được giữ trong từng nhóm.
     */
    private fun passOrder(): List<Int> {
        val now = nowMs()
        val ready = mutableListOf<Int>()
        val cooling = mutableListOf<Int>()
        for (i in links.indices) {
            if (i in simpleOnlyLinks && !callHints.simpleTask && !callHints.fastReasoning) continue
            if (gateOf(i) == LinkGate.Dead) continue
            if (gateOf(i) == LinkGate.Ready && now >= deadUntilMs[i]) ready += i else cooling += i
        }
        // 3.64: viec don gian chi dua nha nhanh truoc; elite chi vao khi khong co nha nhanh san sang.
        val simpleReady = ready.filter { it in simpleOnlyLinks }
        val ordered = if (callHints.simpleTask && simpleReady.isNotEmpty()) simpleReady + cooling.filter { it in simpleOnlyLinks }
            else if (callHints.simpleTask) ready + cooling else ready + cooling
        // Nhà thắng lượt trước giữ đầu hàng lượt sau (3.50), trừ khi đang cooldown/dead.
        return if (!callHints.simpleTask && lastServedIndex in ready) listOf(lastServedIndex) + ordered.filter { it != lastServedIndex } else ordered // 3.62 viec don gian nha nhe nhanh giu dau hang
    }

    /** Tín hiệu «quá lâu không có hồi âm» của chó canh; phân biệt với hủy từ bên ngoài bằng cờ riêng, không lộ ra ngoài lớp này. */
    private class IdleTimeoutException : Exception()

    /**
     * Chạy [block] với một «chó canh» hai ngưỡng (Phòng AI 3.12): chưa có hoạt động nào (chưa ra
     * chữ đầu tiên / chưa có hồi âm) thì chờ tối đa [firstByteTimeoutMs] — suy luận mức tối đa
     * nghĩ lâu trước chữ đầu là bình thường, không cắt oan ở 60 giây như trước; đã có hoạt động
     * (block gọi [bump] mỗi lần có chữ mới) thì im lặng quá [streamIdleTimeoutMs] mới cắt.
     * Gọi không streaming không bao giờ bump nên hưởng trọn ngưỡng byte đầu tiên.
     * Thời gian ì đo bằng chính đồng hồ [nowMs] của chuỗi (cùng đồng hồ với cooldown) nên ở máy
     * thật nó là thời gian thật, còn test thời gian ảo lái được bằng đồng hồ giả.
     * Hủy từ bên ngoài vẫn ném CancellationException như thường.
     */
    private suspend fun <T> withIdleTimeout(hardCapMs: Long = Long.MAX_VALUE, firstByteMs: Long = firstByteTimeoutMs, idleMs: Long = streamIdleTimeoutMs, block: suspend (bump: () -> Unit) -> T): T {
        val startedMs = nowMs()
        val lastActivityMs = AtomicLong(startedMs)
        val gotActivity = AtomicBoolean(false)
        val timedOut = AtomicBoolean(false)
        return coroutineScope {
            val work = async {
                block {
                    gotActivity.set(true)
                    lastActivityMs.set(nowMs())
                }
            }
            val dog = async {
                while (work.isActive) {
                    delay(WATCH_POLL_MS)
                    if (!work.isActive) break
                    // Trần cứng: chữ lắt nhắt không reset vô hạn; quá firstByte mà chưa xong
                    // một lượt gọi dùng được thì xoay nhà (đo thật 27/12: ~30s/nhà).
                    val elapsed = nowMs() - startedMs
                    // Chưa tiến triển: cắt 12s. Đã stream tiến triển: thêm thời gian tới trần rõ 45s,
                    // nhưng im lặng 12s vẫn cắt. Nhà thắng đua được giữ trọn lượt này.
                    val hardExceeded = elapsed >= hardCapMs
                    val idleExceeded = if (gotActivity.get()) nowMs() - lastActivityMs.get() >= idleMs
                        else elapsed >= firstByteMs
                    if (hardExceeded || idleExceeded) {
                        timedOut.set(true)
                        work.cancel()
                        break
                    }
                }
            }
            try {
                work.await()
            } catch (e: CancellationException) {
                if (timedOut.get()) throw IdleTimeoutException()
                throw e
            } finally {
                dog.cancel()
            }
        }
    }

    /** Mắt xích [i] vừa chạy ngon: báo [onServed], và nếu trước đó có mắt xích KHÁC sập vì hết lượt / key chết thì báo [onSwitch]. */
    private fun onServedLink(i: Int, latencyMs: Long) {
        lastServedIndex = i
        linkIds.getOrNull(i)?.let { onServed(it, latencyMs) }
        val from = pendingSwitchFrom
        val error = pendingSwitchError
        pendingSwitchFrom = -1
        pendingSwitchError = null
        if (from < 0 || from == i || error == null) return
        val f = linkIds.getOrNull(from) ?: return
        val t = linkIds.getOrNull(i) ?: return
        onSwitch(f, t, error)
    }

    /** Mắt xích [i] vừa sập: đánh dấu bỏ qua một lúc, báo [onFailed]; lỗi thuộc nhóm hết lượt / key chết thì nhớ lại chờ báo chuyển nhà. */
    private fun onFailedLink(i: Int, e: ModelError) {
        val until = markDead(i, e)
        linkIds.getOrNull(i)?.let { onFailed(it, e, until) }
        when (keyErrorKind(e)) {
            "RateLimited", "QuotaExceeded", "DailyBudgetExceeded", "ChatGptLimitReached", "Auth", "SignInExpired" -> {
                pendingSwitchFrom = i
                pendingSwitchError = e
            }
        }
    }

    /** Đánh dấu mắt xích [index] là "sập" một lúc theo loại lỗi (bảng [keyCooldownMs]); trả về thời điểm nó được thử lại. */
    private fun markDead(index: Int, e: ModelError): Long {
        val until = nowMs() + keyCooldownMs(e)
        deadUntilMs[index] = until
        return until
    }

    /** Dòng đo từng nhà cho Diễn biến: chữ đầu/tổng/có gọi công cụ hay không, thắng hay bị cắt. */
    private fun timingLine(link: ServingLink, firstByte: Long, totalMs: Long, hasTool: Boolean, won: Boolean): String {
        fun sec(ms: Long) = if (ms < 0) "chưa ra chữ" else "%.1f giây".format(java.util.Locale.US, ms / 1000.0).replace('.', ',')
        return "Nhà ${link.providerName} (${link.model}): chữ đầu ${sec(firstByte)} · tổng ${sec(totalMs)} · " +
            (if (hasTool) "có gọi công cụ" else "không gọi công cụ") + if (won) " · nhà thắng giữ đầu hàng" else " · đã xoay nhà khác"
    }

    companion object {
        /** Việc đơn giản: stream suy luận giữ quá trần này không ra tool-call thì cắt xoay nhà (3.51). */
        const val SIMPLE_STREAM_CAP_MS = 9_000L // 3.70 viec thuong <10s gui->xong
        /** Việc đơn giản: hedge mở thêm cụm nhà sau chừng này chưa nhà thắng. */
        const val SIMPLE_HEDGE_MS = 1_000L
        /** Việc đơn giản: 7 giây không chữ/tool thì cắt (reasoning stream không tính tiến triển). */
        const val SIMPLE_FIRST_BYTE_MS = 4_000L // 3.70 nha cham 4s khong chu dau loai khoi hang chinh
        /** 3.60: đua MỌI nhà mức thấp song song tới trần này, nhà ra batch/tool-call trước thắng, nhà chậm bị hủy ngay khi có nhà thắng. */
        const val SIMPLE_LONG_LANE_MS = 9_000L // 3.62: tran dua viec don gian 30s, khong giu nha cham 120s
        /** 3.60: nhà đua im lặng quá lâu này (không chữ đầu/không tiến triển) thì cắt, không giữ nhà chết. */
        const val SIMPLE_RACE_IDLE_MS = 3_500L // 3.62: nha dua im 12s cat xoay, khong cho 60s
        /** Nghẽn 35 giây chưa có hồi âm là đổi nhà/key ngay, không ngồi chờ một đường ì. */
        const val DEFAULT_FIRST_BYTE_TIMEOUT_MS = 12_000L
        /** Đã có chữ rồi im lặng 12 giây là đứt truyền, đổi đường ngay. */
        const val DEFAULT_STREAM_IDLE_TIMEOUT_MS = 12_000L
        /** Lượt công cụ đã stream tiến triển được chạy tới trần này; chưa tiến triển vẫn cắt 12 giây. */
        const val STREAM_PROGRESS_CAP_MS = 45_000L
        /** Mỗi lần chờ khi vòng lại: 0,5–5 giây, xoay key ngay, hết key vòng tiếp. */
        const val MIN_WAIT_MS = 500L
        const val MAX_WAIT_MS = MAX_KEY_COOLDOWN_MS
        /** Chờ từ mức này mới báo ra giao diện (khớp ngưỡng ModelCaller.RETRY_WAIT_NOTE_MIN_MS ở :core). */
        const val WAIT_NOTE_MIN_MS = 4_000L
        /** Nhịp chó canh key ì kiểm tra hoạt động. */
        const val WATCH_POLL_MS = 250L
        const val HEDGE_MS = 6_000L
        /** 3.68 viec kho/nao: elite nghi lau, dua song song nen cho chu dau toi 75s thay vi cat 12s xoay tuan tu. */
        const val FAST_CHAT_FIRST_BYTE_MS = 4_000L // 3.70 chat thuong: 4s khong chu dau cat, dua nha khac
        const val FAST_CHAT_CAP_MS = 9_000L // 3.70 chat thuong xong tron <10s
        const val ELITE_FIRST_BYTE_MS = 30_000L
        const val ELITE_STREAM_IDLE_MS = 30_000L
        const val ELITE_RACE_CAP_MS = 90_000L
        /** Trượt trọn bấy nhiêu vòng liên tiếp (lỗi tạm thời) thì dựng lại chuỗi từ cấu hình mới nhất. */
        const val MAX_FAILED_PASSES_BEFORE_REBUILD = 3
    }
}

/** Lỗi "nhà này đang không dùng được" — nhà kế tiếp trong chuỗi có thể cứu được. */
private fun ModelError.isFailoverWorthy(): Boolean = when (this) {
    is ModelError.QuotaExceeded, is ModelError.RateLimited, is ModelError.DailyBudgetExceeded,
    is ModelError.ChatGptLimitReached, is ModelError.Network, is ModelError.StreamCut, is ModelError.Upstream,
    is ModelError.Auth, is ModelError.SignInExpired, is ModelError.ModelNotFound,
    is ModelError.ModelNotAvailable, is ModelError.ToolsUnsupported,
    is ModelError.ReasoningEffortRejected, is ModelError.ContextTooLong,
    // Phản hồi hỏng/proxy/tài khoản không dùng được giao diện này/model từ chối nội dung:
    // nhà/key khác có thể cứu được — xoay tiếp, không dừng tác vụ (anh chốt 23/12/2026).
    is ModelError.BadResponse, is ModelError.Proxy, is ModelError.ContentRefused,
    is ModelError.ChatGptNotEligible, is ModelError.AccountPlanNotAllowed -> true
    is ModelError.Server -> status == 429 || status >= 500
    else -> false
}

/**
 * Phòng AI (anh chốt 23/12/2026): lớp bọc ngoài chuỗi mô hình CHÍNH. Lỗi tạm thời chuỗi đã tự
 * vòng lại vô hạn bên trong ([FailoverChatModel] neverStop); còn hai lỗi cứng không tự sửa được
 * — mọi key đều chết vì xác thực ([ModelError.AllKeysDead]) hoặc mọi key còn lại đều hết lượt
 * ngày ([ModelError.AllDailyQuotaExhausted]) — thì KHÔNG ném ra làm chết tác vụ và KHÔNG chờ
 * người dùng bấm Tiếp tục/Bắt đầu lại: nhiệm vụ được giữ nguyên tại chỗ (checkpoint trong vòng
 * lặp còn nguyên), chờ [waitMs] rồi DỰNG LẠI chuỗi từ cấu hình/key mới nhất ([build]) và thử
 * tiếp, vô hạn, tới khi có key sống/lượt mở lại hoặc người dùng hủy tác vụ (hủy coroutine đi
 * xuyên qua lớp này như thường). Dựng lại mỗi vòng là điểm mấu chốt: key mới dán vào trong lúc
 * chờ được chuỗi mới nhặt ngay, không phải chờ khởi động lại app.
 * Streaming an toàn: hai lỗi trên chỉ ném ra khi chưa mắt xích nào phát chữ (đã phát chữ mà đứt
 * thì chuỗi ném lỗi gốc, không ném hai lỗi này), nên thử lại không in trùng câu trả lời.
 */
class NeverStopChatModel(
    private val build: () -> ChatModel?,
    private val waitMs: Long = DEFAULT_WAIT_MS,
    private val onWait: (Long) -> Unit = {},
    private val delayer: suspend (Long) -> Unit = { delay(it) },
    /** Đua 3 nhà đầu song song (chuỗi chính thật); test/mặc định xoay tuần tự. */
    private val raceProviders: Boolean = false,
    /** Đo từng nhà: (link, firstByteMs -1 nếu chưa, totalMs, có tool-call). */
    private val onTiming: (ServingLink, Long, Long, Boolean) -> Unit = { _, _, _, _ -> },
) : StreamingChatModel, RotatableChatModel, HintedChatModel {
    override var callHints: CallHints = CallHints()
    /** Xoay nhà sau bỏ cuộc bằng chữ: chuyển thẳng xuống chuỗi đang chạy, không dựng lại chuỗi. */
    override fun rotateAfterGiveUp() {
        (current as? RotatableChatModel)?.rotateAfterGiveUp()
    }

    // Dựng chuỗi đầu tiên ngay khi bọc (như hành vi modelFor cũ: mắt xích được dựng tại chỗ),
    // các vòng chờ key mới mới dựng lại.
    @Volatile private var current: ChatModel? = runCatching { build() }.getOrNull()

    private fun chain(): ChatModel = build() ?: throw ModelError.AllKeysDead()

    // Chưa dựng được chuỗi (chưa cấu hình/key đang sửa dở): trả giá trị giữ chỗ thay vì ném lỗi
    // làm chết tác vụ ngay ở bước ghi tên model — vòng lặp bên dưới sẽ chờ và dựng lại.
    override val capabilities: Capabilities
        get() = (current ?: runCatching { chain() }.getOrNull()?.also { current = it })?.capabilities
            ?: Capabilities(toolCalls = true, vision = true, contextTokens = 128_000, reasoning = true)
    override val name: String
        get() = (current ?: runCatching { chain() }.getOrNull()?.also { current = it })?.name ?: "Phòng AI"

    override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply =
        loop { it.complete(system, messages, tools) }

    override suspend fun completeStreaming(
        system: String, messages: List<Message>, tools: List<ToolSpec>, onText: (String) -> Unit,
    ): ModelReply = loop { model ->
        if (model is StreamingChatModel) model.completeStreaming(system, messages, tools, onText)
        else model.complete(system, messages, tools).also { reply ->
            reply.parts.filterIsInstance<Part.Text>().joinToString("") { it.text }
                .takeIf { it.isNotEmpty() }?.let(onText)
        }
    }

    private suspend fun loop(call: suspend (ChatModel) -> ModelReply): ModelReply {
        while (true) {
            try {
                val model = current ?: chain().also { current = it }
                (model as? HintedChatModel)?.callHints = callHints
                return call(model)
            } catch (e: ModelError.AllKeysDead) {
                current = null
                awaitNewKey()
            } catch (e: ModelError.AllDailyQuotaExhausted) {
                current = null
                awaitNewKey()
            } catch (e: ModelError.ChainStale) {
                // Chuỗi cũ trượt trọn mấy vòng: dựng lại ngay từ cấu hình/key mới nhất rồi thử tiếp.
                current = null
                onWait(REBUILD_WAIT_MS)
                delayer(REBUILD_WAIT_MS)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Dựng chuỗi lỗi (cấu hình đang sửa dở, key vừa bị xoá...): chờ rồi dựng lại vô hạn,
                // không ném ra làm chết tác vụ. Lỗi gọi model thật đã được chuỗi xử lý bên trong;
                // tới đây chỉ còn lỗi dựng/cấu hình.
                if (e is ModelError) throw e
                current = null
                awaitNewKey()
            }
        }
    }

    /** Chờ key mới/lượt mở lại: báo ra giao diện là đang chờ (không phải treo), hủy tác vụ cắt ngay tại đây. */
    private suspend fun awaitNewKey() {
        onWait(waitMs)
        delayer(waitMs)
    }

    companion object {
        /** Nhịp kiểm lại key/lượt: 3 giây (anh chốt 20:29 23/12/2026: không chờ 1 phút). */
        const val DEFAULT_WAIT_MS = 3_000L
        /** Chờ ngắn trước khi dựng lại chuỗi sau mấy vòng trượt trọn (key mới nhặt gần như ngay). */
        const val REBUILD_WAIT_MS = 1_000L
    }
}
