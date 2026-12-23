package vn.motcham.dieukhien

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * Viên chỉ báo gọn (anh chốt 23:41 12/12): mặc định THU NHỎ một dòng.
 * Anh tự bấm mở rộng thì GIỮ mở, chỉ thu khi anh bấm lại hoặc vuốt
 * xuống nhanh; kéo chậm là di chuyển khắp màn hình nhớ vị trí.
 * Bảng mở rộng chỉ hiện cái hữu ích: việc vừa xong kèm mili-giây
 * thật ở trên, việc đang làm, bước tiếp theo ở dưới (anh chốt
 * 23:51 12/12: bỏ dòng Relay/vòng và Muse/nhịp).
 * 13/12/2026 anh phân biệt rõ: TẠM DỪNG khác ĐỨNG khác — bảng có
 * nút Tạm dừng/Tiếp tục: tạm dừng giữ nguyên ván/việc, Muse không
 * chạm thêm; bấm Tiếp tục mới chạy tiếp đúng chỗ. Không phải nút
 * Dừng hủy việc.
 */
object ControlIndicator {

    private const val REFRESH_MS = 1000L
    /** 5.9 (anh hỏi 20:57 14/12 đếm im mãi có nặng máy không):
     * trạng thái tĩnh giãn nhịp vẽ 1s -> 10s cho nhẹ máy/pin;
     * đang làm/tạm dừng/đang dậy/xong <60s giữ 1s. */
    private const val REFRESH_STATIC_MS = 10_000L
    /** Anh chốt 00:20 13/12: bảng kích thước CỐ ĐỊNH, chữ dài ngắn
     * không tự thu phóng; Tiếp theo giữ hiện tối thiểu 8 giây cho
     * anh kịp đọc, không vụt tắt khi lệnh xong nhanh. */
    private const val FIXED_WIDTH_DP = 252
    private const val COLLAPSED_HEIGHT_DP = 48
    // 6.16 (anh 10:14 18/12): bang mo rong cao co dinh 128dp de
    // du cho tieu de 2 dong + Vua xong/Tiep theo moi dong toi 2
    // dong, chu khong bi cat/che o day bang nhu 104dp cu.
    private const val EXPANDED_HEIGHT_DP = 128
    private const val IDLE_EXPANDED_HEIGHT_DP = 128
    private const val NEXT_HOLD_MS = 8_000L
    private const val PAUSE_EXPIRE_MS = 60_000L

    private val handler = Handler(Looper.getMainLooper())
    private var container: LinearLayout? = null
    private var titleView: TextView? = null
    private var pauseButton: TextView? = null
    private var detailView: TextView? = null
    private var actionRow: LinearLayout? = null
    private var inputRow: LinearLayout? = null
    private var taskInput: EditText? = null
    private var params: WindowManager.LayoutParams? = null
    private var windowManager: WindowManager? = null
    @Volatile private var visible = false
    @Volatile private var expanded = false
    /** Cỡ bảng anh chọn (0.7–1.3), lưu bền qua tắt/mở/cài đè. */
    @Volatile private var scale = 1.0f
    private var cachedScale = -1f
    @Volatile private var currentLabel: String? = null
    @Volatile private var nextLabel: String? = null
    @Volatile private var planLabel: String? = null
    @Volatile private var lastLabel: String? = null
    @Volatile private var lastAtMs: Long = 0L
    @Volatile private var lastMs: Long = -1L
    /** Tiếp theo đang hiện + giữ tới lúc nào (đủ lâu anh kịp đọc). */
    /** Kế hoạch Muse khai kèm giây dự kiến (announce, anh chốt
     * 13/12/2026 09:54): còn announce thì bảng KHÔNG BAO GIỜ về
     * "Muse chờ lệnh" giữa các lệnh — đếm ngược thật, quá dự kiến
     * vẫn hiện đang chạy. Chỉ announce done/clear mới về chờ lệnh. */
    @Volatile private var announcedPlan: String? = null
    @Volatile private var announcedNext: String? = null
    @Volatile private var announceDeadlineMs: Long = 0L
    /** Đếm giây nhiệm vụ từ đầu tới cuối (anh chốt 22:16 13/12):
     * mốc bắt đầu = lúc anh nhắn/giao việc (started_ago_ms), bảng
     * đếm lên mỗi giây; xong việc chốt tổng giây rồi RESET về 0,
     * nhiệm vụ kế đếm lại từ đầu. Khai mốc mới cùng việc không
     * reset. Cờ: canh từ lúc anh nhắn tới xong trận. */
    @Volatile private var taskStartedAtMs: Long = 0L
    @Volatile private var taskTimerLabel: String? = null
    @Volatile private var doneTotalSeconds: Long = -1L

    private fun startTaskTimer(label: String, startedAgoMs: Long = 0L) {
        val now = System.currentTimeMillis()
        val candidate = now - startedAgoMs.coerceAtLeast(0L)
        val phaseLabel = label.startsWith("Đang suy nghĩ") ||
            label.startsWith("Đang chạm") || label.startsWith("Đang chờ") ||
            label.startsWith("Đang mở")
        if (startedAgoMs > 0) {
            // Mốc anh nhắn là mốc gốc: đổi pha suy nghĩ/chạm không reset.
            taskStartedAtMs = candidate
            taskTimerLabel = label
            doneTotalSeconds = -1L
        } else if (taskStartedAtMs == 0L || (taskTimerLabel != label && !phaseLabel)) {
            taskStartedAtMs = candidate
            taskTimerLabel = label
            doneTotalSeconds = -1L
        } else if (startedAgoMs > 0 && candidate < taskStartedAtMs) {
            // Mốc anh nhắn sớm hơn mốc khai việc: lùi đồng hồ về
            // đúng lúc anh nhắn, đếm đủ đầu-cuối.
            taskStartedAtMs = candidate
        }
    }

    /** Gio dong ho luc viec vua xong (HH:mm:ss gio may anh). */
    private fun clock(atMs: Long): String =
        if (atMs > 0) SimpleDateFormat("HH:mm:ss", Locale("vi"))
            .format(Date(atMs)) else "--:--:--"

    private fun taskElapsedSeconds(): Long =
        if (taskStartedAtMs > 0)
            ((System.currentTimeMillis() - taskStartedAtMs) / 1000)
                .coerceAtLeast(0)
        else 0L
    @Volatile private var displayNext: String? = null
    @Volatile private var nextHoldUntilMs: Long = 0L
    /** Lịch sử vài việc gần nhất, mới nhất trước. */
    private val history = ArrayDeque<String>()
    /** Nhịp tim cuối: mọi tin nhận được từ phía Muse/relay. */
    @Volatile private var lastHeartbeatAtMs: Long = 0L
    /** Vòng kết nối đo thật: điện thoại gửi ping, phía Muse trả pong. */
    @Volatile private var lastRttMs: Long = -1L
    /** Nhịp tim riêng phía Muse (bridge gửi mỗi 5s), khác nối relay. */
    @Volatile private var lastClaudeHeartbeatAtMs: Long = 0L
    @Volatile private var connectedAtMs: Long = 0L
    /** Đứng im/chờ lệnh từ lúc nào. */
    @Volatile private var idleSinceMs: Long = 0L
    /** Xong việc rõ ràng (anh bắt 15:22 13/12 bảng toàn Chờ lệnh,
     * không biết Muse sống/làm thật/kết thúc): giữ nhãn + giờ xong
     * tới lệnh kế, tiêu đề hiện ✓ Xong kèm giây đã trôi. */
    @Volatile private var doneLabel: String? = null
    @Volatile private var doneAtMs: Long = 0L
    /** Hoạt động việc thật cuối (lệnh/announce), khác nhịp tim cầu
     * nối: bảng hiện Muse im bao lâu tính từ mốc này. */
    @Volatile private var lastWorkAtMs: Long = 0L
    /** Anh vừa bấm Tiếp tục, chờ Muse dậy thật (lệnh/announce đầu
     * tiên từ phía Muse mới tắt cờ này). */
    @Volatile private var wakingSinceMs: Long = 0L
    /** Anh bấm Dừng: chuỗi đang chạy kiểm tra cờ này giữa các bước. */
    @Volatile var stopRequested = false
        private set
    /** Tạm dừng: giữ nguyên việc, cổng lệnh chặn mọi lệnh chạm mới
     * cho tới khi anh bấm Tiếp tục. Lưu bền qua Prefs (cài đè vẫn giữ). */
    @Volatile var paused = false
        private set
    @Volatile private var pauseStateLoaded = false
    @Volatile private var pausedAtMs: Long = 0L
    @Volatile private var pausedBy: String = ""
    @Volatile private var pausedLabel: String? = null
    /** Đếm ngược announce còn lại lúc tạm dừng, để Tiếp tục nối đúng
     * mốc thay vì báo quá dự kiến oan trong lúc anh giữ việc. */
    @Volatile private var announceRemainingAtPauseMs: Long = 0L
    @Volatile private var announcedPlanAtPause: String? = null
    /** WsClient đăng ký để gửi sự kiện anh bấm Tạm dừng/Tiếp tục về
     * Muse ngay; mất mạng thì sự kiện nằm trong Prefs chờ nối lại. */
    @Volatile var wakeEventListener: ((JSONObject) -> Boolean)? = null
    private var listening = false
    // Cache ve bang: refresh 500ms khong tao drawable/dat text lai
    // khi khong doi, tranh do lag luc anh go (anh bat 20:13 13/12).
    private var cachedTitle: String? = null
    private var cachedColor: String? = null
    private var cachedDetail: String? = null
    private var cachedPaused: Boolean? = null
    private var cachedExpanded: Boolean? = null

    private val refreshRunnable = object : Runnable {
        override fun run() {
            // Bảng lỗi một nhịp không được giết cả app (hộp "tiếp
            // tục dừng" 19:19 13/12): nuốt lỗi, nhịp sau tự sửa.
            runCatching { refresh() }
            handler.postDelayed(this, nextRefreshMs())
        }
    }
    private val stateListener: () -> Unit = { runCatching { refresh() } }

    fun ensureShown(context: Context) {
        val appContext = context.applicationContext
        loadPauseState(appContext)
        // Anh bấm ✕ tắt bảng thì bảng tắt hẳn, việc vẫn chạy bình
        // thường (anh chốt 13:28 13/12) — lệnh/announce của Muse
        // không tự hiện lại bảng. Hiện lại qua "Hiện bảng" trên
        // thông báo/mở app/Tiếp tục — các đường đó gọi show() ép hiện.
        if (!Prefs.indicatorEnabled(appContext)) return
        if (!Settings.canDrawOverlays(appContext)) return
        handler.post { runCatching { showInternal(appContext) } }
    }

    /** Nạp trạng thái tạm dừng đã lưu (một lần mỗi tiến trình). */
    fun loadPauseState(context: Context) {
        if (pauseStateLoaded) return
        val appContext = context.applicationContext
        paused = Prefs.controlPaused(appContext)
        pausedAtMs = Prefs.controlPausedAtMs(appContext)
        pausedBy = Prefs.controlPausedBy(appContext)
        pausedLabel = Prefs.controlPausedLabel(appContext)
            .takeIf { it.isNotBlank() }
        pauseStateLoaded = true
    }

    fun isPaused(context: Context): Boolean {
        loadPauseState(context)
        expirePauseIfNeeded(context)
        return paused
    }

    /** Anh chốt 14/12/2026: tạm dừng quá 1 phút không bấm Tiếp tục
     * thì dừng hẳn, bảng về chờ lệnh, không đếm giây mãi. */
    fun expirePauseIfNeeded(context: Context): Boolean {
        loadPauseState(context)
        if (!paused || pausedAtMs <= 0L) return false
        if (System.currentTimeMillis() - pausedAtMs < PAUSE_EXPIRE_MS) return false
        val appContext = context.applicationContext
        paused = false; pausedAtMs = 0L; pausedBy = ""; pausedLabel = null
        announcedPlanAtPause = null; announceRemainingAtPauseMs = 0L
        stopRequested = true
        announcedPlan = null; announcedNext = null; announceDeadlineMs = 0L
        currentLabel = null; nextLabel = null; planLabel = null
        displayNext = null; nextHoldUntilMs = 0L
        taskStartedAtMs = 0L; taskTimerLabel = null; doneTotalSeconds = -1L
        doneLabel = null; wakingSinceMs = 0L
        idleSinceMs = System.currentTimeMillis(); lastWorkAtMs = idleSinceMs
        Prefs.setControlPaused(appContext, false, 0L, "", "")
        val event = JSONObject().apply {
            put("type", "control_stopped"); put("by", "timeout")
            put("label", "Tạm dừng quá 1 phút, đã dừng hẳn")
            put("at_ms", System.currentTimeMillis())
        }
        Prefs.setPendingWakeEvent(appContext, event.toString())
        val sent = runCatching { wakeEventListener?.invoke(event) == true }.getOrDefault(false)
        if (sent) Prefs.setPendingWakeEvent(appContext, null)
        handler.post { runCatching { refresh() } }
        return true
    }

    fun pausedByUser(): Boolean = paused && pausedBy == "user"

    /**
     * Bật/tắt tạm dừng. by="user" khi anh bấm nút trên bảng: chỉ anh
     * bấm Tiếp tục mới mở lại, lệnh từ xa không tự mở. by="remote"
     * khi Muse tự tạm dừng: anh hoặc Muse đều tiếp tục được.
     * Trả false nếu bị từ chối (từ xa đòi mở lúc anh đang giữ).
     */
    fun setPaused(context: Context, wantPaused: Boolean, by: String): Boolean {
        val appContext = context.applicationContext
        loadPauseState(appContext)
        if (!wantPaused && paused && pausedBy == "user" && by != "user") {
            return false
        }
        if (wantPaused == paused) {
            // Anh bấm Tạm dừng lúc Muse đã tạm dừng từ xa: chuyển
            // quyền giữ sang anh, từ xa không tự mở được nữa.
            if (wantPaused && by == "user" && pausedBy != "user") {
                pausedBy = "user"
                Prefs.setControlPaused(
                    appContext, true, pausedAtMs, pausedBy,
                    pausedLabel ?: ""
                )
                handler.post { runCatching { refresh() } }
            }
            return true
        }
        val heldLabel = pausedLabel ?: announcedPlan ?: currentLabel
            ?: planLabel ?: "việc đang làm"
        val pausedForMs = if (!wantPaused && pausedAtMs > 0)
            System.currentTimeMillis() - pausedAtMs else 0L
        if (wantPaused) {
            paused = true
            pausedAtMs = System.currentTimeMillis()
            pausedBy = by
            pausedLabel = heldLabel
            announcedPlanAtPause = announcedPlan
            announceRemainingAtPauseMs =
                (announceDeadlineMs - pausedAtMs).coerceAtLeast(0L)
            // Bảng phải hiện để anh thấy nút Tiếp tục.
            Prefs.setIndicatorEnabled(appContext, true)
        } else {
            paused = false
            // Nối đếm ngược đúng chỗ nếu vẫn là kế hoạch lúc tạm dừng;
            // kế hoạch mới khai trong lúc tạm dừng thì giữ mốc của nó.
            if (announcedPlan != null &&
                announcedPlan == announcedPlanAtPause &&
                announceRemainingAtPauseMs > 0
            ) {
                announceDeadlineMs = System.currentTimeMillis() +
                    announceRemainingAtPauseMs
                nextHoldUntilMs = maxOf(nextHoldUntilMs, announceDeadlineMs)
            }
            pausedAtMs = 0L
            pausedBy = ""
            pausedLabel = null
            announcedPlanAtPause = null
            announceRemainingAtPauseMs = 0L
        }
        Prefs.setControlPaused(
            appContext, paused, pausedAtMs, pausedBy, pausedLabel ?: ""
        )
        // Anh bấm nút trên bảng = app tự kêu Muse dậy (anh chốt
        // 12:56 13/12, áp mọi việc dang dở): Tiếp tục thì Muse tự
        // làm tiếp đúng chỗ, anh không phải nhắn. Gửi ngay qua relay;
        // mất mạng thì lưu bền, nối lại WsClient gửi bù.
        if (by == "user") {
            val event = JSONObject().apply {
                put(
                    "type",
                    if (wantPaused) "control_paused" else "control_resumed"
                )
                put("by", "user")
                put("label", heldLabel)
                put("at_ms", System.currentTimeMillis())
                if (!wantPaused) put("paused_for_ms", pausedForMs)
                announcedNext?.let { put("next", it) }
            }
            Prefs.setPendingWakeEvent(appContext, event.toString())
            val sent = runCatching {
                wakeEventListener?.invoke(event) == true
            }.getOrDefault(false)
            if (sent) Prefs.setPendingWakeEvent(appContext, null)
        }
        // Bấm Tiếp tục là bảng hiện lại ngay "Đang làm" cho anh thấy
        // Muse dậy làm thật, kể cả trước đó anh bấm ✕ tắt bảng.
        // 3.3 (anh bắt 15:20 13/12): kế hoạch cũ đã done/xóa thì tự
        // dựng announce 30s ngay tại máy, không chờ bridge/hook/thợ
        // dậy mới đổi trạng thái — bấm là thấy Đang làm tức thì.
        if (!wantPaused) {
            Prefs.setIndicatorEnabled(appContext, true)
            if (by == "user" && announcedPlan == null) {
                // Anh bắt 17:52 13/12: không tự dựng Đang làm giả tại
                // máy khi không có việc cụ thể. Chỉ hiện đang dậy;
                // cầu nối khai việc thật hoặc đưa về Chờ lệnh ngay.
                wakingSinceMs = System.currentTimeMillis()
                if (heldLabel.lowercase() !in setOf(
                        "việc đang làm", "việc dang dở",
                        "việc dang dở của anh", "muse đang dậy",
                        "em đã dậy")) {
                    announcedPlan = heldLabel
                    planLabel = heldLabel
                    announceDeadlineMs =
                        System.currentTimeMillis() + 30_000L
                    nextHoldUntilMs = announceDeadlineMs
                }
            }
        }
        ensureShown(appContext)
        handler.post { runCatching { refresh() } }
        return true
    }

    /** Đổi mở/thu bảng: lưu bền, chỉ anh tự bấm mới đổi. Gửi
     * việc, lệnh Muse, hiện lại bảng KHÔNG tự thu nhỏ nữa. */
    fun setExpanded(context: Context, value: Boolean) {
        if (!value) handler.post { taskInput?.clearFocus() }
        expanded = value
        Prefs.setIndicatorExpanded(context, value)
        handler.post { runCatching { refresh() } }
    }

    /** Anh chạm giữ bảng: đổi cỡ vòng nhỏ-vừa-lớn, lưu bền. */
    fun cycleScale(context: Context) {
        val sizes = listOf(0.8f, 1.0f, 1.2f)
        val idx = sizes.indices.minByOrNull { kotlin.math.abs(sizes[it] - scale) } ?: 1
        setScale(context, sizes[(idx + 1) % sizes.size])
    }

    fun setScale(context: Context, value: Float) {
        scale = value.coerceIn(0.7f, 1.3f)
        Prefs.setIndicatorScale(context, scale)
        handler.post { runCatching { refresh() } }
    }

    fun togglePaused(context: Context) {
        setPaused(context, !isPaused(context), by = "user")
    }

    /** Nút việc nhanh khi chờ lệnh (anh bắt 18:40 13/12: gọi dậy
     * chờ lệnh không được gì, sao không có nút để bấm). Bấm là giao
     * việc CỤ THỂ qua cùng đường Tiếp tục: bridge khai bảng ngay,
     * thợ chờ/hook dậy làm việc đó, anh không phải vào chat nhắn. */
    fun emitQuickAction(context: Context, action: String, label: String, next: String, task: String? = null) {
        val appContext = context.applicationContext
        if (isPaused(appContext)) setPaused(appContext, false, by = "user")
        val event = JSONObject().apply {
            put("type", "control_resumed")
            put("by", "user")
            put("action", action)
            put("label", label)
            put("next", next)
            if (!task.isNullOrBlank()) put("task", task)
            put("at_ms", System.currentTimeMillis())
        }
        Prefs.setPendingWakeEvent(appContext, event.toString())
        val sent = runCatching {
            wakeEventListener?.invoke(event) == true
        }.getOrDefault(false)
        if (sent) Prefs.setPendingWakeEvent(appContext, null)
        announcedPlan = label
        announcedNext = next
        startTaskTimer(label)
        lastLabel = "Đã nhận: $label"
        lastAtMs = System.currentTimeMillis()
        lastMs = 0L
        planLabel = label
        doneLabel = null
        wakingSinceMs = 0L
        lastWorkAtMs = System.currentTimeMillis()
        announceDeadlineMs = System.currentTimeMillis() + 60_000L
        displayNext = next
        nextHoldUntilMs = announceDeadlineMs
        // Cỡ/mở-thu là của anh chọn, cố định qua mọi việc: giao
        // việc không tự thu/mở bảng nữa (anh chốt 22:26 13/12).
        ensureShown(appContext)
        handler.post { runCatching { refresh() } }
    }

    private fun openClaudeChat(context: Context) {
        val intent = context.packageManager
            .getLaunchIntentForPackage("com.facebook.aura")
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (intent != null) runCatching { context.startActivity(intent) }
    }

    /** Anh vuốt xuống bấm Ngắt kết nối = ngắt hẳn (khác ✕ tạm dừng).
     * Báo Muse một tiếng trước khi đóng socket; việc dang dở vẫn
     * nằm trong sổ, nối lại + bấm Tiếp tục là làm tiếp. */
    fun emitDisconnected(context: Context) {
        loadPauseState(context)
        val event = JSONObject().apply {
            put("type", "control_disconnected")
            put("by", "user")
            put("label", pausedLabel ?: announcedPlan ?: currentLabel
                ?: planLabel ?: "việc đang làm")
            put("paused", paused)
            put("at_ms", System.currentTimeMillis())
        }
        runCatching { wakeEventListener?.invoke(event) }
    }

    /** Bắt đầu một lệnh/bước: hiện việc đang làm + bước tiếp theo ngay. */
    fun onCommandStart(
        context: Context, label: String,
        next: String? = null, plan: String? = null
    ) {
        lastWorkAtMs = System.currentTimeMillis()
        wakingSinceMs = 0L
        doneLabel = null
        currentLabel = label
        nextLabel = next
        if (plan != null) planLabel = plan
        startTaskTimer(plan ?: announcedPlan ?: label)
        val shown = next ?: plan
        if (shown != null) {
            displayNext = shown
            nextHoldUntilMs = System.currentTimeMillis() + NEXT_HOLD_MS
        }
        ensureShown(context)
        handler.post { runCatching { refresh() } }
    }

    /** Muse khai kế hoạch kèm giây dự kiến trước việc dài. Gọi lại
     * mỗi lệnh/mốc mới để cập nhật đếm ngược, không để bảng đứng im. */
    fun onAnnounce(context: Context, plan: String, next: String?, seconds: Long, startedAgoMs: Long = 0L) {
        lastWorkAtMs = System.currentTimeMillis()
        wakingSinceMs = 0L
        doneLabel = null
        announcedPlan = plan
        announcedNext = next
        planLabel = plan
        startTaskTimer(plan, startedAgoMs)
        if (next != null) {
            nextLabel = next
            displayNext = next
            // Tiếp theo giữ tối thiểu 8 giây, và suốt thời gian announce.
            nextHoldUntilMs = maxOf(
                System.currentTimeMillis() + NEXT_HOLD_MS,
                System.currentTimeMillis() + seconds.coerceAtLeast(1) * 1000
            )
        }
        announceDeadlineMs = System.currentTimeMillis() +
            seconds.coerceAtLeast(1) * 1000
        // Khong tu mo rong khi Muse khai viec: bang giu co anh chon,
        // mac dinh vien nho mot dong khong chan cham man hinh.
        ensureShown(context)
        handler.post { runCatching { refresh() } }
    }

    /** Chỉ announce done/clear rõ ràng mới về "Muse chờ lệnh". */
    fun onAnnounceDone(label: String? = null) {
        // Chốt tổng giây đầu-cuối rồi reset đồng hồ về 0 cho
        // nhiệm vụ kế (anh chốt 22:16 13/12).
        doneTotalSeconds =
            if (taskStartedAtMs > 0) taskElapsedSeconds() else -1L
        taskStartedAtMs = 0L
        taskTimerLabel = null
        announcedPlan = null
        announcedNext = null
        announceDeadlineMs = 0L
        currentLabel = null
        nextLabel = null
        planLabel = null
        // 6.17: xong viec thi xoa ca Tiep theo cu, bang chi hien
        // viec tiep theo THAT; khong con viec thi "cho lenh moi".
        displayNext = null
        nextHoldUntilMs = 0L
        idleSinceMs = System.currentTimeMillis()
        lastWorkAtMs = idleSinceMs
        wakingSinceMs = 0L
        doneLabel = label?.takeIf { it.isNotBlank() } ?: "Việc đã xong"
        doneAtMs = idleSinceMs
        if (!label.isNullOrBlank()) {
            lastLabel = label
            lastAtMs = System.currentTimeMillis()
            pushHistory(label, -1L)
        }
        handler.post { runCatching { refresh() } }
    }

    /** Không có việc cụ thể: về Chờ lệnh thật, cấm Xong ảo. */
    fun onAnnounceIdle() {
        taskStartedAtMs = 0L; taskTimerLabel = null
        doneTotalSeconds = -1L
        announcedPlan = null; announcedNext = null
        announceDeadlineMs = 0L; currentLabel = null
        nextLabel = null; planLabel = null; doneLabel = null
        idleSinceMs = System.currentTimeMillis()
        lastWorkAtMs = idleSinceMs; wakingSinceMs = 0L
        handler.post { runCatching { refresh() } }
    }

    fun announceActive(): Boolean = announcedPlan != null

    private fun pushHistory(label: String, ms: Long) {
        val took = if (ms >= 0)
            " (${String.format(Locale("vi"), "%.1f", ms / 1000.0)} giây)" else ""
        synchronized(history) {
            history.addFirst("$label$took")
            while (history.size > 3) history.removeLast()
        }
    }

    /** Bước trong chuỗi vừa xong: ghi việc + mili-giây thật tại máy. */
    fun onStepEnd(label: String, ms: Long) {
        lastLabel = label
        lastMs = ms
        lastAtMs = System.currentTimeMillis()
        pushHistory(label, ms)
        handler.post { runCatching { refresh() } }
    }

    /** Hết lệnh đơn: ghi việc vừa xong. Đang có announce thì GIỮ kế
     * hoạch + đếm ngược (Muse đang suy nghĩ/chờ phụ giữa các lệnh),
     * không báo "chờ lệnh" láo; chỉ announce done mới về chờ. */
    fun onCommandEnd(label: String, ms: Long = -1L) {
        currentLabel = null
        if (announcedPlan == null) {
            idleSinceMs = System.currentTimeMillis()
            nextLabel = null
            planLabel = null
        } else {
            nextLabel = announcedNext
            planLabel = announcedPlan
        }
        lastLabel = label
        lastMs = ms
        lastAtMs = System.currentTimeMillis()
        pushHistory(label, ms)
        // Tiếp theo KHÔNG xóa ngay: giữ hiện đủ 8 giây anh kịp đọc.
        handler.post { runCatching { refresh() } }
    }

    /** Hết chuỗi: như onCommandEnd — đang announce thì giữ kế hoạch. */
    fun onSequenceEnd() {
        currentLabel = null
        if (announcedPlan == null) {
            idleSinceMs = System.currentTimeMillis()
            nextLabel = null
            planLabel = null
        } else {
            nextLabel = announcedNext
            planLabel = announcedPlan
        }
        handler.post { runCatching { refresh() } }
    }

    /** Có tin từ phía Muse/relay: nhịp tim còn sống. */
    fun noteHeartbeat() {
        lastHeartbeatAtMs = System.currentTimeMillis()
    }

    fun noteConnected() {
        connectedAtMs = System.currentTimeMillis()
        if (idleSinceMs == 0L) idleSinceMs = connectedAtMs
        noteHeartbeat()
    }

    fun noteClaudeHeartbeat() {
        lastClaudeHeartbeatAtMs = System.currentTimeMillis()
        noteHeartbeat()
    }

    /** Muse còn sống không: nhịp riêng quá 15s là không phản hồi. */
    fun claudeSilentSeconds(): Long {
        if (ConnectionState.state != LinkState.CONNECTED) return -1L
        val base = maxOf(lastClaudeHeartbeatAtMs, connectedAtMs)
        if (base == 0L) return -1L
        val ageS = (System.currentTimeMillis() - base) / 1000
        return if (ageS > 15) ageS else -1L
    }

    /** Pong về: vòng kết nối đo thật (mili-giây). */
    fun noteRtt(ms: Long) {
        lastRttMs = ms
        noteHeartbeat()
        handler.post { runCatching { refresh() } }
    }

    /** Hiện lại bảng theo ý anh (mở app/bấm thông báo): ép bật kể cả
     * trước đó anh bấm ✕ tắt bảng lúc tạm dừng. */
    fun show(context: Context) {
        Prefs.setIndicatorEnabled(context.applicationContext, true)
        ensureShown(context)
    }

    /** Nối lại thành công: xóa cờ dừng cũ. */
    fun resetStop() { stopRequested = false }

    /** Anh bấm Ngắt trong app: chuỗi đang chạy dừng ở bước kế. */
    fun requestStop() {
        stopRequested = true; currentLabel = null; nextLabel = null
        announcedPlan = null; announcedNext = null; announceDeadlineMs = 0L
        planLabel = null
    }

    fun hide() {
        // ✕ tắt bảng được kể cả đang tạm dừng (anh chốt 13:22 13/12:
        // nút hiện/tắt bảng bấm ✕ không được là chưa đạt). Việc vẫn
        // tạm dừng giữ nguyên; hiện lại qua mở app/bấm thông báo.
        handler.removeCallbacks(refreshRunnable)
        handler.post {
            container?.let { runCatching { windowManager?.removeView(it) } }
            container = null; titleView = null; pauseButton = null
            detailView = null; actionRow = null; inputRow = null; taskInput = null
            params = null
            cachedTitle = null; cachedColor = null; cachedDetail = null
            cachedPaused = null; cachedExpanded = null; cachedScale = -1f
            visible = false // giữ expanded đã lưu, hiện lại đúng cỡ anh chọn
        }
    }

    private fun showInternal(appContext: Context) {
        if (container != null) {
            visible = true
            refresh()
            return
        }
        val wm = appContext.getSystemService(WindowManager::class.java) ?: return
        windowManager = wm
        // View moi: xoa cache ve de refresh ve lai du mau/chu/nut,
        // bat lai bang giu nguyen mau nut kich thuoc vi tri anh chon.
        cachedTitle = null; cachedColor = null; cachedDetail = null
        cachedPaused = null; cachedExpanded = null; cachedScale = -1f
        val density = appContext.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val title = TextView(appContext).apply {
            setTextColor(Color.WHITE); textSize = 13.5f
            setLineSpacing(0f, 1.05f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        // Nút Tạm dừng/Tiếp tục (anh chốt 12:51 13/12: tạm dừng khác
        // đứng khác). Bấm Tạm dừng: giữ nguyên ván/việc, Muse không
        // chạm thêm. Bấm Tiếp tục: chạy tiếp đúng chỗ. Luôn hiện cả
        // khi bảng thu nhỏ một dòng.
        val pauseBtn = TextView(appContext).apply {
            setTextColor(Color.WHITE); textSize = 14f
            gravity = Gravity.CENTER
            minWidth = dp(32); minHeight = dp(34)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            isClickable = true
            isFocusable = true
            setOnClickListener { togglePaused(appContext) }
        }
        // Nút ✕ (anh chốt lại 13:28 13/12): bấm ✕ CHỈ tắt hiện bảng,
        // việc vẫn chạy bình thường, KHÔNG tạm dừng. Bấm nút Tạm dừng
        // mới dừng việc, bấm Tiếp tục tự kêu Muse dậy làm tiếp.
        // Hiện lại bảng: vuốt xuống thông báo bấm "Hiện bảng" hoặc
        // mở app. Ngắt hẳn: "Ngắt kết nối" trên thông báo.
        val close = TextView(appContext).apply {
            text = "✕"
            setTextColor(Color.WHITE); textSize = 14f
            gravity = Gravity.CENTER
            minWidth = dp(28); minHeight = dp(34)
            setPadding(dp(4), dp(2), dp(4), dp(2))
            contentDescription = "Tắt bảng, việc vẫn chạy"
            isClickable = true
            setOnClickListener {
                Prefs.setIndicatorEnabled(appContext, false)
                hide()
            }
        }
        // Nut nho mo thang phien chat Muse (anh hoi 20:12 13/12).
        val chatBtn = TextView(appContext).apply {
            text = "💬"
            setTextColor(Color.WHITE); textSize = 15f
            gravity = Gravity.CENTER
            minWidth = dp(32); minHeight = dp(34)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 999f
                setColor(Color.parseColor("#40FFFFFF"))
                setStroke(dp(1), Color.parseColor("#99FFFFFF"))
            }
            contentDescription = "Vào thẳng phiên chat điều khiển điện thoại"
            isClickable = true
            setOnClickListener {
                emitQuickAction(appContext, "open_chat",
                    "Mở chat điều khiển điện thoại",
                    "Vào đúng phiên chat điều khiển điện thoại")
                openClaudeChat(appContext)
            }
        }
        val header = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // Khong clickable: header la tay keo bang khap man hinh
            // (anh bat 20:12 bang di chuyen khong duoc vi header
            // clickable nuot cham, TouchHandler o box khong nhan).
            addView(
                title,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            addView(chatBtn)
            addView(pauseBtn)
            addView(close)
        }
        val detail = TextView(appContext).apply {
            setTextColor(Color.WHITE); textSize = 12.5f
            setLineSpacing(0f, 1.08f)
            visibility = View.GONE
            // Hai dòng Vừa xong/Tiếp theo, chữ dài tự xuống dòng
            // không bị lấp/cắt (anh bắt 20:42 13/12).
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(4), 0, 0)
        }
        fun actionButton(text: String, desc: String, onClick: () -> Unit) =
            TextView(appContext).apply {
                this.text = text
                contentDescription = desc
                setTextColor(Color.WHITE); textSize = 15f
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(10), dp(10), dp(10))
                isClickable = true; isFocusable = true
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 999f
                    setColor(Color.parseColor("#40FFFFFF"))
                    setStroke(dp(1), Color.parseColor("#99FFFFFF"))
                }
                setOnClickListener { onClick() }
            }
        val actions: LinearLayout? = null
        // 4.3 (anh chot 20:26): BO o viet viec tren bang - o nhan
        // overlay gay lag/do phim, anh bam nut nho vao chat la duoc.
        // Bang chi con trang thai + nut chat/tam dung/tat, keo duoc.
        val box = DragBox(appContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(6), dp(8), dp(6))
            addView(header)
            addView(detail)
        }
        val metrics = appContext.resources.displayMetrics
        val saved = Prefs.indicatorPos(appContext)
        // Kích thước CỐ ĐỊNH (anh chốt 00:20): rộng không đổi theo
        // chữ dài ngắn; cao chỉ đổi khi anh tự mở/thu, không nhảy
        // liên tục theo nội dung.
        scale = Prefs.indicatorScale(appContext)
        expanded = Prefs.indicatorExpanded(appContext)
        val fixedWidth = minOf(
            dp((FIXED_WIDTH_DP * scale).toInt()), metrics.widthPixels - dp(16))
        val lp = WindowManager.LayoutParams(
            fixedWidth,
            dp(((if (expanded) EXPANDED_HEIGHT_DP else COLLAPSED_HEIGHT_DP) * scale).toInt()),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            x = (saved?.first ?: ((metrics.widthPixels - fixedWidth) / 2))
                .coerceIn(0, (metrics.widthPixels - fixedWidth).coerceAtLeast(0))
            y = saved?.second ?: (metrics.heightPixels - dp((EXPANDED_HEIGHT_DP * scale).toInt()) - dp(28))
        }
        val touchHandler = TouchHandler(appContext, wm, lp, density)
        box.touchHandler = touchHandler
        box.setOnTouchListener(touchHandler)
        wm.addView(box, lp)
        container = box; titleView = title; pauseButton = pauseBtn
        detailView = detail; actionRow = null; inputRow = null; taskInput = null
        params = lp
        visible = true
        // Hiện lại đúng cỡ + mở/thu anh đã chọn, không reset.
        if (!listening) {
            ConnectionState.addListener(stateListener)
            listening = true
        }
        handler.removeCallbacks(refreshRunnable)
        handler.postDelayed(refreshRunnable, REFRESH_MS)
        refresh()
    }

    /** Hộp bảng tự chặn chạm khi anh KÉO (anh bắt 20:11 13/12:
     * bảng di chuyển không được). Gốc lỗi: hàng tiêu đề + nút bấm
     * được ăn hết ACTION_DOWN nên OnTouchListener của hộp không
     * bao giờ nhận chạm để kéo, chỉ mép đệm vài dp là kéo được.
     * Chạm nhẹ vẫn để nút/tiêu đề tự xử lý; kéo quá ngưỡng thì
     * hộp giành chạm và di chuyển theo tay. */
    private class DragBox(context: Context) : LinearLayout(context) {
        var touchHandler: TouchHandler? = null
        override fun onInterceptTouchEvent(event: MotionEvent): Boolean =
            touchHandler?.onIntercept(this, event) ?: false
        override fun onTouchEvent(event: MotionEvent): Boolean =
            touchHandler?.onTouch(this, event) ?: super.onTouchEvent(event)
    }

    private class TouchHandler(
        private val context: Context,
        private val wm: WindowManager,
        private val lp: WindowManager.LayoutParams,
        private val density: Float
    ) : View.OnTouchListener {
        private var downRawX = 0f
        private var downRawY = 0f
        private var startX = 0
        private var startY = 0
        private var downAt = 0L
        private var dragged = false
        private var tracking = false
        private var lastDragDrawMs = 0L
        private var pinchStartDist = 0f
        private var pinchStartScale = 1.0f
        private var pinching = false
        private var justPinched = false

        private fun pointerDist(event: MotionEvent): Float {
            if (event.pointerCount < 2) return 0f
            val dx = event.getX(0) - event.getX(1)
            val dy = event.getY(0) - event.getY(1)
            return kotlin.math.sqrt(dx * dx + dy * dy)
        }

        private fun onInputRow(event: MotionEvent): Boolean =
            inputRow?.let {
                it.visibility == View.VISIBLE &&
                    event.y >= it.top && event.y <= it.bottom
            } == true

        private fun recordDown(event: MotionEvent) {
            downRawX = event.rawX; downRawY = event.rawY
            startX = lp.x; startY = lp.y
            downAt = System.currentTimeMillis()
            dragged = false
            tracking = true
        }

        /** Chạm nhẹ: trả false cho nút/tiêu đề tự bấm. Kéo quá
         * ngưỡng: giành chạm về hộp để di chuyển bảng. Ô viết
         * không giành, anh còn chạm đặt con trỏ/gõ chữ. */
        fun onIntercept(view: View, event: MotionEvent): Boolean =
            runCatching {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        if (onInputRow(event)) tracking = false
                        else recordDown(event)
                        false
                    }
                    MotionEvent.ACTION_POINTER_DOWN -> {
                        pinching = true; tracking = false
                        pinchStartDist = pointerDist(event)
                        pinchStartScale = scale
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (pinching) true
                        else if (!tracking) false
                        else {
                            val dx = event.rawX - downRawX
                            val dy = event.rawY - downRawY
                            if (abs(dx) > 8 * density ||
                                abs(dy) > 8 * density) {
                                dragged = true
                                true
                            } else false
                        }
                    }
                    MotionEvent.ACTION_UP,
                    MotionEvent.ACTION_CANCEL -> {
                        tracking = false
                        false
                    }
                    else -> false
                }
            }.getOrDefault(false)

        override fun onTouch(view: View, event: MotionEvent): Boolean =
            runCatching { onTouchInner(view, event) }.getOrDefault(false)

        private fun onTouchInner(view: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_POINTER_DOWN -> {
                    pinching = true; tracking = false; dragged = false
                    pinchStartDist = pointerDist(event)
                    pinchStartScale = scale
                    return true
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    if (pinching) {
                        pinching = false
                        justPinched = true
                        Prefs.setIndicatorScale(context, scale)
                    }
                    return true
                }
                MotionEvent.ACTION_DOWN -> {
                    // Ô viết tự nhận chạm, bảng không giành
                    // (anh bắt 18:59: chạm ô viết bảng thu lại).
                    if (onInputRow(event)) return false
                    recordDown(event)
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    tracking = false
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (pinching) {
                        val d = pointerDist(event)
                        if (pinchStartDist > 0f && d > 0f) {
                            scale = (pinchStartScale * d / pinchStartDist)
                                .coerceIn(0.7f, 1.3f)
                            Prefs.setIndicatorScale(context, scale)
                            runCatching { refresh() }
                        }
                        return true
                    }
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (abs(dx) > 8 * density || abs(dy) > 8 * density) dragged = true
                    if (dragged) {
                        val m = context.resources.displayMetrics
                        lp.x = (startX + dx.toInt())
                            .coerceIn(0, (m.widthPixels - view.width).coerceAtLeast(0))
                        lp.y = (startY + dy.toInt())
                            .coerceIn(0, (m.heightPixels - ((view.parent as? View)?.height ?: view.height)).coerceAtLeast(0))
                        // 4.2: gop ve theo khung hinh, khong updateViewLayout
                        // moi su kien cham 120Hz gay giat.
                        val nowMs = System.currentTimeMillis()
                        if (nowMs - lastDragDrawMs >= 16) {
                            lastDragDrawMs = nowMs
                            runCatching { wm.updateViewLayout(view, lp) }
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    tracking = false
                    // Nhả ngón cuối sau chụm thu/to: KHÔNG tính thêm
                    // chạm/chạm giữ, cỡ anh vừa chọn cố định nguyên
                    // (anh test thật 22:33: thu to nhỏ vẫn không cố).
                    if (justPinched) {
                        justPinched = false
                        Prefs.setIndicatorScale(context, scale)
                        return true
                    }
                    val elapsed = System.currentTimeMillis() - downAt
                    val dy = event.rawY - downRawY
                    val dx = event.rawX - downRawX
                    when {
                        dragged -> {
                            runCatching { wm.updateViewLayout(view, lp) }
                            Prefs.setIndicatorPos(context, lp.x, lp.y)
                        }
                        elapsed >= 500 -> {
                            // Chạm giữ bảng: đổi cỡ nhỏ-vừa-lớn,
                            // lưu bền cố định (anh chốt 22:26).
                            cycleScale(context)
                        }
                        elapsed < 400 &&
                            taskInput?.isFocused != true &&
                            taskInput?.text.isNullOrEmpty() -> {
                            // Anh tự bấm mở thì GIỮ mở; bấm lại mới thu.
                            // Đang gõ/có chữ soạn dở: chạm không thu.
                            setExpanded(context, !expanded)
                        }
                    }
                    return true
                }
            }
            return false
        }
    }

    /** Rút chữ việc thành cụm ngắn dễ hiểu, cắt ở ranh giới từ,
     * không cắt cụt giữa chữ (anh chê bảng dài dòng 13:04 13/12). */
    private fun shortLabel(text: String?, maxChars: Int): String {
        var t = (text ?: "—").trim()
            .substringBefore(" · ").substringBefore(" — ")
            .substringBefore(": ").substringBefore(", ")
            .replace(Regex("\\s+"), " ")
        if (t.length <= maxChars) return t
        val cut = t.take(maxChars)
        val lastSpace = cut.lastIndexOf(' ')
        t = if (lastSpace > maxChars / 2) cut.take(lastSpace) else cut
        return "$t…"
    }

    /** Trạng thái tĩnh (5.9): chữ trên bảng không đổi theo giây
     * nữa thì vẽ lại mỗi 10s thay vì 1s. Đang đếm (làm/tạm dừng/
     * dậy/xong<60s/im<60s) giữ nhịp 1s. */
    private fun nextRefreshMs(): Long {
        if (paused) return REFRESH_MS
        if (ConnectionState.state != LinkState.CONNECTED) return REFRESH_STATIC_MS
        val silentS = claudeSilentSeconds()
        if (silentS >= 60) return REFRESH_STATIC_MS
        if (silentS >= 0) return REFRESH_MS
        if (wakingSinceMs > 0 || currentLabel != null || announcedPlan != null)
            return REFRESH_MS
        val now = System.currentTimeMillis()
        fun agoS(fromMs: Long): Long =
            if (fromMs > 0) ((now - fromMs) / 1000).coerceAtLeast(0) else Long.MAX_VALUE
        if (doneLabel != null && agoS(doneAtMs) < 60) return REFRESH_MS
        if (lastWorkAtMs > 0 && agoS(lastWorkAtMs) < 60) return REFRESH_MS
        return REFRESH_STATIC_MS
    }

    private fun stateLabel(): Pair<String, String> {
        // Bảng trạng thái thật liên tục (anh bắt 15:22 13/12: toàn
        // Chờ lệnh, không biết Muse sống/làm thật/kết thúc). Tiêu đề
        // luôn nói rõ: đang làm việc gì ngắn, đang dậy, tạm dừng việc
        // gì, xong việc gì từ bao lâu, hoặc im bao lâu. Không đứng
        // một chữ Chờ lệnh trống thông tin nữa.
        val now = System.currentTimeMillis()
        fun agoS(fromMs: Long): Long =
            if (fromMs > 0) ((now - fromMs) / 1000).coerceAtLeast(0) else 0
        return when {
            paused -> {
                val held = shortLabel(pausedLabel ?: announcedPlan, (20 * scale).toInt().coerceIn(14, 26))
                "⏸ Tạm dừng · còn ${((PAUSE_EXPIRE_MS - (now - pausedAtMs).coerceAtLeast(0L)) / 1000).coerceIn(0,60)}s" to "#CC8A5A00"
            }
            ConnectionState.state == LinkState.CONNECTED -> {
                val silentS = claudeSilentSeconds()
                when {
                    silentS >= 60 ->
                        "● Muse chưa nối" to "#CCB26A00"
                    silentS >= 0 ->
                        "● Muse im ${silentS}s" to "#CCB26A00"
                    wakingSinceMs > 0 ->
                        "● Muse đang dậy… ${agoS(wakingSinceMs)}s" to "#CCB26A00"
                    currentLabel != null -> {
                        val shown = shortLabel(announcedPlan ?: currentLabel, (20 * scale).toInt().coerceIn(14, 26))
                        val prefix = if (shown.startsWith("Đang ")) "● " else "● Đang làm: "
                        "$prefix$shown · ${taskElapsedSeconds()}s" to "#CC0B7A55"
                    }
                    announcedPlan != null -> {
                        val shown = shortLabel(announcedPlan, (20 * scale).toInt().coerceIn(14, 26))
                        val prefix = if (shown.startsWith("Đang ")) "● " else "● Đang làm: "
                        "$prefix$shown · ${taskElapsedSeconds()}s" to "#CC0B7A55"
                    }
                    doneLabel != null && agoS(doneAtMs) < 60 ->
                        if (doneTotalSeconds >= 0)
                            "✓ Xong ${clock(doneAtMs)}: ${shortLabel(doneLabel, (14 * scale).toInt().coerceIn(10, 18))} · tổng ${doneTotalSeconds}s" to "#CC0B7A55"
                        else
                            "✓ Xong ${clock(doneAtMs)}: ${shortLabel(doneLabel, 14)} · ${agoS(doneAtMs)}s trước" to "#CC0B7A55"
                    lastWorkAtMs > 0 && agoS(lastWorkAtMs) < 60 ->
                        "● Chờ lệnh · im ${agoS(lastWorkAtMs)}s" to "#CC0B7A55"
                    else -> "● Chờ lệnh" to "#CC0B7A55"
                }
            }
            ConnectionState.state == LinkState.CONNECTING ->
                "● Đang nối…" to "#CCB26A00"
            else -> "● Mất kết nối" to "#CCB3261E"
        }
    }

    private fun refresh() {
        container?.context?.let { expirePauseIfNeeded(it) }
        val box = container ?: return
        val title = titleView ?: return
        val detail = detailView ?: return
        // 4.2: dang go thi khong ve lai gi het, phim khong do.
        if (taskInput?.isFocused == true) { visible = true; return }
        val (label, color) = stateLabel()
        if (label != cachedTitle) { title.text = label; cachedTitle = label }
        if (paused != cachedPaused) {
            cachedPaused = paused
            pauseButton?.apply {
                text = if (paused) "▶" else "⏸"
                contentDescription = if (paused)
                    "Tiếp tục điều khiển đúng chỗ đang tạm dừng"
                else "Tạm dừng điều khiển, giữ nguyên việc"
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 999f
                    setColor(Color.parseColor("#33FFFFFF"))
                    setStroke((1 * box.resources.displayMetrics.density).toInt(),
                        Color.parseColor("#99FFFFFF"))
                }
            }
        }
        if (color != cachedColor || expanded != cachedExpanded) {
            cachedColor = color; cachedExpanded = expanded
            box.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = if (expanded) 28f else 999f
                setColor(Color.parseColor(color))
            }
        }
        // Cỡ cố định theo anh chọn (scale lưu bền), không nhảy
        // theo chữ dài ngắn; chữ to nhỏ theo cỡ bảng.
        val density = box.resources.displayMetrics.density
        val metrics = box.resources.displayMetrics
        val wantWidth = minOf(
            ((FIXED_WIDTH_DP * scale) * density).toInt(),
            metrics.widthPixels - (16 * density).toInt())
        val wantHeight = ((when {
            !expanded -> COLLAPSED_HEIGHT_DP
            else -> IDLE_EXPANDED_HEIGHT_DP
        }) * scale * density).toInt()
        if (scale != cachedScale) {
            cachedScale = scale
            title.textSize = 13.5f * scale
            detail.textSize = 12.5f * scale
            cachedTitle = null; cachedDetail = null
        }
        params?.let { lp ->
            var changed = false
            if (lp.width != wantWidth) { lp.width = wantWidth; changed = true }
            if (lp.height != wantHeight) { lp.height = wantHeight; changed = true }
            // Bảng luôn nằm trọn trong màn hình, không tràn che chữ
            // ngoài mép; lớn lên thì neo mép dưới nếu sát đáy.
            val maxX = (metrics.widthPixels - lp.width).coerceAtLeast(0)
            val maxY = (metrics.heightPixels - lp.height).coerceAtLeast(0)
            if (lp.x > maxX) { lp.x = maxX; changed = true }
            if (lp.y > maxY) { lp.y = maxY; changed = true }
            if (lp.x < 0) { lp.x = 0; changed = true }
            if (lp.y < 0) { lp.y = 0; changed = true }
            if (changed) runCatching { windowManager?.updateViewLayout(box, lp) }
        }
        if (expanded) {
            // Tiếp theo giữ hiện tối thiểu 8 giây, xong việc vẫn đọc
            // được rồi mới về —; việc xong nằm ở Vừa xong + lịch sử.
            val now = System.currentTimeMillis()
            if (displayNext != null && now > nextHoldUntilMs &&
                nextLabel == null && planLabel == null &&
                announcedPlan == null) displayNext = null
            val next = announcedNext ?: nextLabel ?: displayNext ?: planLabel
            val hist = synchronized(history) { history.toList() }
            val last = hist.firstOrNull()
            val secondsSuffix = last?.let {
                Regex("""\(([\d.,]+ giây)\)""").find(it)
                    ?.let { m -> " · ${m.groupValues[1]}" } ?: ""
            } ?: ""
            val lastShort = shortLabel(
                last?.replace(Regex("""\s*\([\d.,]+ giây\)"""), ""), 20
            )
            val nextText = when {
                !next.isNullOrBlank() -> shortLabel(next, (42 * scale).toInt().coerceIn(28, 56))
                paused -> "chờ anh bấm ▶ làm tiếp"
                doneLabel != null -> "đã xong việc, chờ lệnh mới"
                else -> "chờ lệnh mới"
            }
            val detailText = if (last == null)
                "Vừa xong: chưa có việc\nTiếp theo: $nextText"
            else
                "Vừa xong ${clock(lastAtMs)}: $lastShort$secondsSuffix\n" +
                    "Tiếp theo: $nextText"
            if (detailText != cachedDetail) { detail.text = detailText; cachedDetail = detailText }
            if (detail.visibility != View.VISIBLE) detail.visibility = View.VISIBLE
            if (actionRow?.visibility != View.VISIBLE) actionRow?.visibility = View.VISIBLE
            if (inputRow?.visibility != View.GONE) inputRow?.visibility = View.GONE
        } else {
            if (detail.visibility != View.GONE) detail.visibility = View.GONE
            if (actionRow?.visibility != View.VISIBLE) actionRow?.visibility = View.VISIBLE
            if (inputRow?.visibility != View.GONE) inputRow?.visibility = View.GONE
        }
        // Ô viết cần nhận phím: chỉ mở focus khi bảng mở rộng lúc
        // chờ lệnh; còn lại không giành phím/màn hình của anh.
        params?.let { lp ->
            val wantFocusable = expanded && taskInput?.isFocused == true
            val isFocusable = (lp.flags and
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) == 0
            if (wantFocusable != isFocusable) {
                lp.flags = if (wantFocusable)
                    lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
                else lp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                runCatching { windowManager?.updateViewLayout(box, lp) }
            }
        }
        visible = true
    }

    fun isVisible(): Boolean = visible

    fun statusJson(context: Context): JSONObject = JSONObject().apply {
        loadPauseState(context); expirePauseIfNeeded(context)
        put("enabled", Prefs.indicatorEnabled(context))
        put("paused", paused)
        if (paused) {
            put("paused_at_ms", pausedAtMs)
            put("paused_for_ms",
                (System.currentTimeMillis() - pausedAtMs).coerceAtLeast(0))
            put("paused_by", pausedBy)
            pausedLabel?.let { put("paused_label", it) }
        }
        put("overlay_granted", Settings.canDrawOverlays(context))
        put("visible", visible)
        put("expanded", expanded)
        put("indicator_scale", scale.toDouble())
        put("quick_actions", org.json.JSONArray(listOf("Nhắn Muse")))
        put("quick_actions_visible", expanded)
        put("free_task_input", false)
        put("state", stateLabel().first.removePrefix("● "))
        put("task_elapsed_seconds", taskElapsedSeconds())
        taskTimerLabel?.let { put("task_timer_label", it) }
        if (doneTotalSeconds >= 0)
            put("done_total_seconds", doneTotalSeconds)
        currentLabel?.let { put("current_command", it) }
        nextLabel?.let { put("next_command", it) }
        displayNext?.let { put("display_next", it) }
        put("next_hold_remaining_ms",
            (nextHoldUntilMs - System.currentTimeMillis()).coerceAtLeast(0))
        synchronized(history) {
            if (history.isNotEmpty())
                put("history", org.json.JSONArray(history.toList()))
        }
        params?.let { put("width_px", it.width); put("height_px", it.height); put("x_px", it.x); put("y_px", it.y) }
        planLabel?.let { put("plan", it) }
        announcedPlan?.let {
            put("announced_plan", it)
            announcedNext?.let { n -> put("announced_next", n) }
            put("announce_remaining_ms",
                announceDeadlineMs - System.currentTimeMillis())
        }
        lastLabel?.let { put("last_command", it) }
        if (lastAtMs > 0) {
            put("last_command_at_ms", lastAtMs)
            put("last_done_clock", clock(lastAtMs))
        }
        (if (doneLabel != null && announcedPlan == null) null
         else announcedNext ?: nextLabel ?: displayNext ?: planLabel)
            ?.let { put("next_job", it) }
        put("panel_expanded_height_dp", EXPANDED_HEIGHT_DP)
        if (lastMs >= 0) put("last_command_ms", lastMs)
        if (lastHeartbeatAtMs > 0)
            put("heartbeat_age_ms", System.currentTimeMillis() - lastHeartbeatAtMs)
        if (lastRttMs >= 0) put("rtt_ms", lastRttMs)
        put("relay_state", ConnectionState.state.name.lowercase())
        if (lastClaudeHeartbeatAtMs > 0) put(
            "claude_heartbeat_age_ms",
            System.currentTimeMillis() - lastClaudeHeartbeatAtMs
        )
        val silentS = claudeSilentSeconds()
        if (silentS >= 0) put("claude_silent_s", silentS)
        if (idleSinceMs > 0) put("idle_since_ms", idleSinceMs)
    }
}
