package vn.motcham.dieukhien

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import vn.motcham.dieukhien.bgdisplay.BgAccessibilityAdapter
import vn.motcham.dieukhien.bgdisplay.BinderHandoffLauncher
import vn.motcham.dieukhien.bgdisplay.BgCommands
import vn.motcham.dieukhien.bgdisplay.BgDisplayManager
import vn.motcham.dieukhien.bgdisplay.BgException
import vn.motcham.dieukhien.bgdisplay.BgWirelessBootstrap
import vn.motcham.dieukhien.bgdisplay.BgWirelessPolicy
import vn.motcham.dieukhien.fastlane.ControlGate
import vn.motcham.dieukhien.fastlane.JsonBridge
import vn.motcham.dieukhien.fastlane.LambdaProbe
import vn.motcham.dieukhien.fastlane.LambdaStepRunner
import vn.motcham.dieukhien.fastlane.SequenceExecutor
import vn.motcham.dieukhien.fastlane.SequenceParser
import vn.motcham.dieukhien.fastlane.Stage
import vn.motcham.dieukhien.fastlane.StepTimer
import vn.motcham.dieukhien.fastlane.WaitEngine
import vn.motcham.dieukhien.jobqueue.JobApi
import vn.motcham.dieukhien.jobqueue.JobContext
import vn.motcham.dieukhien.jobqueue.JobOutcome
import vn.motcham.dieukhien.jobqueue.JobQueueEngine
import vn.motcham.dieukhien.jobqueue.JobRecord
import vn.motcham.dieukhien.livestream.LiveStreamManager
import vn.motcham.dieukhien.tcpforward.TcpForwardSession
import vn.motcham.dieukhien.tcpforward.WirelessDebugLifecycle

/**
 * Thực thi lệnh từ máy chủ theo hợp đồng giao thức.
 * Bộ lệnh nhỏ gọn, định vị theo phần tử — không đoán tọa độ (học AppAgent).
 * Mọi lỗi đều kèm "suggestion" để phía Muse tự sửa cách làm (học adb-claw).
 */
class CommandExecutor(private val appContext: Context) {

    // ---------- Mốc ẩn 2026-12-17: A bgdisplay + B fastlane + D tcpforward + E jobqueue ----------
    // Vòng đời trọn (anh chốt 22:06): bootstrap Gỡ lỗi Wi-Fi một lần, các
    // lần sau app tự lo — có việc nền thì tự bật gỡ lỗi, tự tìm cổng/ghép
    // nội bộ, dựng helper + màn hình ảo, làm việc, release display, tắt
    // gỡ lỗi kiểm chứng. Anh không đụng tay các lần sau. Cổng anh đang
    // dùng máy: chỉ bật gỡ lỗi khi màn tắt/khóa, hoặc coordinator xác
    // nhận máy rảnh rõ ràng (user_idle_confirmed, hạn 5 phút) sau tiền
    // kiểm runbook. Helper đã sống thì việc nền chạy cả khi anh dùng
    // màn chính — đó là mục đích màn hình ảo.
    @Volatile private var userIdleConfirmedUntilMs: Long = 0L

    private fun isUserIdleForBootstrap(): Boolean {
        if (System.currentTimeMillis() < userIdleConfirmedUntilMs) return true
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        val kg = appContext.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        return !pm.isInteractive || kg.isKeyguardLocked
    }

    // Anh chốt 18/12 09:16: đã ghép một lần thì tự kết nối hết,
    // anh không bấm gì nữa. Bật Gỡ lỗi Wi-Fi chỉ ghi setting, không
    // giành màn hình, nên không chờ máy rảnh/khóa nữa; coordinator
    // vẫn thông báo trước 5 giây. Chưa ghép thì bootstrap tự báo
    // một dòng cần ghép lại.
    private val bgBootstrap = BgWirelessBootstrap(
        appContext,
        BgWirelessPolicy(userIdle = { true })
    )
    @Volatile private var bgTransportMode = BgDisplayManager.TRANSPORT_BINDER
    @Volatile private var bgManager = newBgManager(bgTransportMode)

    private fun newBgManager(mode: String) = BgDisplayManager(
        appContext,
        launcher = bgBootstrap.createLauncher(mode),
        accessibility = BgAccessibilityAdapter { ControlAccessibilityService.instance },
        transportMode = mode,
        eventSourceProvider = {
            ControlAccessibilityService.instance?.eventSource
        }
    )

    // Bootstrap ngoài qua máy tính/relay TCP (SPAKE2 chưa có native):
    // coordinator arm -> bg_open_app công bố spec+bí mật một lần qua
    // relay đã xác thực -> coordinator chạy helper bằng adb shell qua
    // tcp_forward (khóa máy tính ghép một lần) -> helper trao Binder
    // về app -> tắt gỡ lỗi kiểm chứng. Anh không đụng tay các lần sau;
    // app tự bật gỡ lỗi bằng WRITE_SECURE_SETTINGS đã cấp một lần.
    @Volatile private var pendingExternalSpec: JSONObject? = null
    @Volatile private var pendingExternalSecret: String? = null
    @Volatile private var pendingExternalExpiresMs: Long = 0L
    @Volatile private var externalLaunchLatch: java.util.concurrent.CountDownLatch? = null

    private fun armExternalBootstrap() {
        bgTransportMode = BgDisplayManager.TRANSPORT_BINDER
        bgManager = BgDisplayManager(
            appContext,
            launcher = BinderHandoffLauncher { spec, secretWire ->
                pendingExternalSpec = JSONObject().apply {
                    put("shell_command", spec.shellCommand())
                    put("nonce", spec.nonce)
                    put("package", spec.packageName)
                    put("apk_path", spec.apkPath)
                }
                pendingExternalSecret = secretWire
                pendingExternalExpiresMs =
                    System.currentTimeMillis() + 90_000L
                val latch = java.util.concurrent.CountDownLatch(1)
                externalLaunchLatch = latch
                Log.i("MotChamBg", "Chờ coordinator chạy helper qua adb shell")
                val launched = latch.await(
                    45, java.util.concurrent.TimeUnit.SECONDS)
                pendingExternalSpec = null
                pendingExternalSecret = null
                if (!launched) {
                    throw BgException(
                        "EXTERNAL_BOOTSTRAP_TIMEOUT",
                        "Coordinator chưa chạy helper qua adb shell trong 45s",
                        "Arm lại rồi bg_open_app, poll bg_bootstrap " +
                            "{action:external_status} lấy shell_command"
                    )
                }
            },
            accessibility = BgAccessibilityAdapter {
                ControlAccessibilityService.instance
            },
            transportMode = BgDisplayManager.TRANSPORT_BINDER,
            eventSourceProvider = {
                ControlAccessibilityService.instance?.eventSource
            }
        )
    }

    // D tcpforward: sender do WsClient gắn (socket hiện hành + queueSize
    // backpressure). Session tạo lười một lần, sống qua các lần relay rớt
    // để treo/resume phiên ADB theo grace của tuyến D.
    @Volatile var relaySender: ((JSONObject) -> Boolean)? = null
    @Volatile private var tcpForward: TcpForwardSession? = null

    fun tcpForwardSession(): TcpForwardSession =
        tcpForward ?: synchronized(this) {
            tcpForward ?: TcpForwardSession(
                sender = { frame -> relaySender?.invoke(frame) ?: false },
                isPaused = { ControlIndicator.isPaused(appContext) },
                announce = { label ->
                    ControlIndicator.onCommandStart(
                        appContext, label,
                        next = "Xong việc tự tắt Gỡ lỗi Wi-Fi, kiểm chứng đã tắt"
                    )
                },
                log = { line -> Log.i("MotChamFwd", line) },
                wifiDebug = WirelessDebugLifecycle(appContext)
            ).also { tcpForward = it }
        }

    fun onRelayDisconnected() {
        runCatching { tcpForward?.onRelayDisconnected() }
    }

    // E jobqueue: engine do ConnectionService tạo + chạy vòng nền,
    // gắn vào đây để job_*/outbox_* đi qua cùng cổng pause/nhạy cảm.
    @Volatile private var jobEngine: JobQueueEngine? = null
    @Volatile private var jobApi: JobApi? = null

    fun attachJobEngine(engine: JobQueueEngine) {
        jobEngine = engine
        jobApi = JobApi(engine)
    }

    /** Nhận một lệnh JSON, trả JSON phản hồi {id, ok, result, ms[, suggestion]}. */
    fun execute(message: JSONObject): JSONObject {
        val id = message.optString("id", "")
        val cmd = message.optString("cmd", "")
        val args = message.optJSONObject("args") ?: JSONObject()
        val started = System.currentTimeMillis()
        // Chỉ báo nhìn thấy được: viên nổi hiện liên tục, lệnh điều khiển/
        // quan sát đổi trạng thái "đang điều khiển" + ghi lệnh gần nhất.
        // ping/accessibility status là kiểm tra trạng thái, không tính lệnh.
        val label = commandLabel(cmd, args)
        val tracked = cmd !in setOf(
            "ping", "accessibility", "permissions_status", "announce",
            "pattern_status", "pause_control",
            // Đọc/trạng thái mốc ẩn: không spam bảng hai dòng.
            "bg_status", "bg_read_screen", "bg_screenshot", "wait_for",
            "read_screen_diff", "job_status", "job_list",
            "outbox_status", "outbox_peek", "live_status"
        )
        // Fastlane StepTimer: queue đo từ lúc WsClient xếp hàng
        // (_queued_at_ms) tới lúc lane chạy; khâu chính phân loại theo
        // lệnh. Gắn "timing" + "timing_warnings" cạnh ms cũ, không đổi
        // hợp đồng phản hồi.
        val timer = StepTimer()
        val queuedAt = message.optLong("_queued_at_ms", 0L)
        if (queuedAt > 0) {
            timer.record(Stage.QUEUE, (started - queuedAt).coerceAtLeast(0))
        }
        // Tạm dừng (anh chốt 12:51 13/12): giữ nguyên ván/việc, Muse
        // không chạm thêm. Lệnh chạm mới bị giữ lại với cờ paused để
        // phía Muse chờ anh bấm Tiếp tục rồi gửi lại đúng lệnh đó,
        // chạy tiếp đúng chỗ — không hủy việc, không đứng im láo.
        // Lệnh chỉ đọc/trạng thái vẫn qua để quan sát. Lệnh/sequence
        // đã bắt đầu trước lúc tạm dừng chạy nốt nguyên vẹn (một nước
        // cờ không bị cắt giữa chừng), tạm dừng ăn từ lệnh kế tiếp.
        // Pause anh giữ là cổng cứng (PAUSE_ALL cho jobqueue): lệnh ghi/
        // chạm màn chính + bg_open_app/bg_tap/bg_release + tcp_forward_start
        // + job_submit bị giữ. Chỉ đọc/trạng thái và lệnh TẮT an toàn
        // (tcp_forward_stop, bg_bootstrap finish/off) được qua — tắt gỡ
        // lỗi không bao giờ bị pause chặn.
        val pauseExempt = cmd in PAUSE_EXEMPT_COMMANDS ||
            cmd in BG_READ_ONLY_COMMANDS || cmd in FAST_READ_ONLY_COMMANDS ||
            cmd in JOB_READ_ONLY_COMMANDS || cmd == "tcp_forward_stop" ||
            cmd == "live_stop" || cmd == "live_status" ||
            (cmd == "bg_bootstrap" &&
                args.optString("action", "status").lowercase() in
                setOf("status", "finish", "off", "self_pair_status",
                    "self_pair_cancel",
                    "external_status", "external_done")) ||
            (cmd == "accessibility" &&
                args.optString("action", "status").lowercase() == "status")
        if (!pauseExempt && ControlIndicator.isPaused(appContext)) {
            return JSONObject().apply {
                put("id", id)
                put("ok", false)
                put("result", JSONObject().apply {
                    put("paused", true)
                    put("error", "Đang tạm dừng, giữ nguyên việc — " +
                        "Muse không chạm cho tới khi anh bấm Tiếp tục")
                    put("indicator", ControlIndicator.statusJson(appContext))
                })
                put(
                    "suggestion",
                    "Chờ anh bấm Tiếp tục trên bảng Một Chạm rồi gửi lại " +
                        "đúng lệnh này để chạy tiếp đúng chỗ. Không gửi " +
                        "lệnh chạm khác trong lúc tạm dừng."
                )
                put("ms", System.currentTimeMillis() - started)
            }
        }
        // Lệnh kèm plan+seconds = cập nhật mốc announce mới mỗi lệnh.
        val planArg = args.optString("plan").takeIf { it.isNotBlank() }
        val secondsArg = args.optLong("seconds", 0)
        if (tracked && planArg != null && secondsArg > 0) {
            ControlIndicator.onAnnounce(
                appContext, planArg,
                args.optString("next").takeIf { it.isNotBlank() },
                secondsArg,
                args.optLong("started_ago_ms", 0)
            )
        }
        if (tracked) ControlIndicator.onCommandStart(
            appContext, label,
            next = args.optString("next").takeIf { it.isNotBlank() }
                ?: defaultNext(cmd),
            plan = args.optString("plan").takeIf { it.isNotBlank() }
        )
        return try {
            val result = timer.stage(stageFor(cmd)) {
                runCommand(
                    cmd, args, inSequence = false,
                    allowSensitive = args.optBoolean("allow_sensitive", false)
                )
            }
            JSONObject().apply {
                put("id", id)
                put("ok", true)
                put("result", result)
                put("ms", System.currentTimeMillis() - started)
                putTiming(timer)
            }
        } catch (e: SequenceStoppedException) {
            JSONObject().apply {
                put("id", id)
                put("ok", false)
                put("result", JSONObject().apply {
                    put("error", e.message)
                    put("stopped_at", e.stoppedAt)
                    put("steps", e.stepResults)
                })
                e.suggestion?.let { put("suggestion", it) }
                put("ms", System.currentTimeMillis() - started)
                putTiming(timer)
            }
        } catch (e: CommandException) {
            errorJson(id, e.message ?: "Lỗi lệnh", e.suggestion, started, timer)
        } catch (e: Exception) {
            errorJson(id, e.message ?: e.javaClass.simpleName, "read_screen để xem trạng thái rồi thử lại", started, timer)
        } finally {
            if (tracked) {
                if (cmd == "sequence") ControlIndicator.onSequenceEnd()
                else ControlIndicator.onCommandEnd(
                    label, System.currentTimeMillis() - started
                )
            }
        }
    }

    private fun errorJson(
        id: String, message: String, suggestion: String?, started: Long,
        timer: StepTimer? = null
    ): JSONObject =
        JSONObject().apply {
            put("id", id)
            put("ok", false)
            put("result", message)
            if (!suggestion.isNullOrBlank()) put("suggestion", suggestion)
            put("ms", System.currentTimeMillis() - started)
            if (timer != null) putTiming(timer)
        }

    /** Gắn timing từng khâu (fastlane) vào phản hồi, cạnh ms tổng cũ. */
    private fun JSONObject.putTiming(timer: StepTimer) {
        runCatching { put("timing", JSONObject(timer.toJson())) }
        val warnings = timer.warnings()
        if (warnings.isNotEmpty()) {
            put("timing_warnings", JSONArray(warnings))
        }
    }

    /** Khâu chính của lệnh cho StepTimer (ngân sách cảnh báo, không chặn). */
    private fun stageFor(cmd: String): Stage = when (cmd) {
        "read_screen", "read_screen_diff", "bg_read_screen" -> Stage.TREE
        "screenshot", "bg_screenshot" -> Stage.FRAME
        "wait_text", "wait_package", "wait_for" -> Stage.WAIT
        "ping", "permissions_status", "pattern_status", "pause_control",
        "announce", "accessibility", "check_permission", "bg_status",
        "job_status", "job_list", "outbox_status", "outbox_peek" -> Stage.READ
        else -> Stage.GESTURE
    }

    /** Dòng "Tiếp theo" mặc định trên bảng hai dòng cho việc mốc ẩn. */
    private fun defaultNext(cmd: String): String? = when (cmd) {
        "bg_open_app" -> "Đọc/chụp màn hình ảo, màn chính giữ nguyên"
        "bg_tap" -> "Kiểm kết quả trên màn hình ảo"
        "bg_sequence" -> "Đọc cây kết quả chuỗi tại chỗ, không chụp"
        "bg_release" -> "Tắt Gỡ lỗi Wi-Fi, kiểm chứng đã tắt"
        "bg_bootstrap" -> "Dựng helper màn hình ảo rồi tắt gỡ lỗi"
        "tcp_forward_start" -> "ADB qua relay, xong tự tắt gỡ lỗi kiểm chứng"
        "tcp_forward_stop" -> "Kiểm chứng Gỡ lỗi Wi-Fi đã tắt"
        "job_submit" -> "Việc chạy nền, kết quả đồng bộ khi có mạng"
        "sequence_fast" -> "Chuỗi nhanh chạy tại chỗ"
        else -> null
    }

    private fun runCommand(
        cmd: String,
        args: JSONObject,
        inSequence: Boolean,
        allowSensitive: Boolean,
        ifDepth: Int = 0
    ): Any {
        // Chặn màn nhạy cảm cho MỌI lệnh ghi (tap/input/swipe/open/key/...),
        // không chỉ sequence: gặp đăng nhập/xác minh/CAPTCHA rõ ràng thì dừng
        // trước lệnh, báo rõ để anh xử lý tay, không bấm bừa. Lệnh chỉ đọc
        // (ping/read_screen/screenshot/wait_text) vẫn qua để quan sát.
        // sequence tự nó không bị chặn ở cửa — từng bước ghi bên trong bị
        // chặn riêng, bước đọc đầu chuỗi vẫn chạy được.
        // Muốn vượt có chủ đích: args.allow_sensitive = true (ở lệnh đơn,
        // ở cả sequence, hoặc ở riêng bước đó).
        if (!allowSensitive && cmd in WRITE_COMMANDS) {
            ControlAccessibilityService.instance?.sensitiveScreenReason()?.let { reason ->
                throw CommandException(
                    "Dừng trước lệnh nhạy cảm ($cmd): $reason",
                    "Cần anh xử lý tay bước đăng nhập/xác minh này, xong rồi gửi " +
                        "lệnh tiếp. Hoặc gửi lại với allow_sensitive=true nếu chắc chắn."
                )
            }
        }
        return when (cmd) {
            "wake_unlock" -> wakeUnlock(args)
            // Mở khóa trọn chuỗi (2.7): bật sáng → chờ khuôn mặt → vuốt
            // lên → khuôn mặt không nhận thì tự vẽ hình anh đã dạy trong
            // app (PatternVault, Keystore) tại chỗ. Muse chính/phụ gọi
            // cùng một lệnh, không Muse nào biết/ghi hình.
            "wake_unlock_full" -> wakeUnlockFull(args)
            // Chỉ trạng thái đã dạy hình hay chưa, không bao giờ trả hình.
            "pattern_status" -> PatternVault.statusJson(appContext)
            // Tạm dừng/Tiếp tục từ xa (Muse tự giữ việc). Anh bấm
            // Tạm dừng trên bảng thì chỉ anh bấm Tiếp tục mới mở lại,
            // lệnh từ xa không tự mở qua mặt anh.
            "pause_control" -> {
                val action = args.optString("action", "status").lowercase()
                val accepted = when (action) {
                    "pause" -> ControlIndicator.setPaused(
                        appContext, true, by = "remote"
                    )
                    "resume" -> ControlIndicator.setPaused(
                        appContext, false, by = "remote"
                    )
                    "status" -> true
                    else -> throw CommandException(
                        "action \"$action\" không hợp lệ",
                        "Dùng một trong: pause, resume, status"
                    )
                }
                JSONObject().apply {
                    put("action", action)
                    put("accepted", accepted)
                    put("paused", ControlIndicator.isPaused(appContext))
                runCatching {
                    val crash = java.io.File(appContext.filesDir, "last-crash.txt")
                    if (crash.exists()) put("last_crash",
                        crash.readText().take(1500))
                }
                    if (!accepted) put(
                        "note",
                        "Anh đang giữ tạm dừng trên bảng — chỉ anh bấm " +
                            "Tiếp tục mới chạy tiếp"
                    )
                    put("indicator", ControlIndicator.statusJson(appContext))
                }
            }
            "dev_options" -> devOptions(args)
            "ping" -> JSONObject().apply {
                put("pong", true)
                val (versionName, versionCode) = AppVersion.get(appContext)
                put("version", versionName)
                put("version_code", versionCode)
                put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
                put("accessibility", ControlAccessibilityService.isRunning())
                // Trạng thái thật cả khi Trợ năng tắt (relay vẫn sống):
                // Muse biết máy đang ở chế độ ngân hàng hay điều khiển được.
                put("accessibility_status", AccessibilityToggle.statusJson(appContext))
                put("pattern_taught", PatternVault.hasPattern(appContext))
                put("paused", ControlIndicator.isPaused(appContext))
                runCatching {
                    val crash = java.io.File(appContext.filesDir, "last-crash.txt")
                    if (crash.exists()) put("last_crash",
                        crash.readText().take(1500))
                }
                put("indicator", ControlIndicator.statusJson(appContext))
                put("time_ms", System.currentTimeMillis())
            }
            "accessibility" -> accessibilityCommand(args)
            // Trạng thái quyền thật (kể cả app-op overlay/cài đặt), không
            // cần Trợ năng — chạy cả chế độ ngân hàng.
            "permissions_status" -> PermissionsStatus.statusJson(appContext)
            // Khai kế hoạch kèm giây dự kiến: bảng đếm ngược thật,
            // không về "chờ lệnh" giữa các lệnh; done/clear mới về chờ.
            "announce" -> {
                if (args.optBoolean("idle", false)) {
                    ControlIndicator.onAnnounceIdle()
                } else if (args.optBoolean("done", false) ||
                    args.optBoolean("clear", false)
                ) {
                    ControlIndicator.onAnnounceDone(
                        args.optString("label").takeIf { it.isNotBlank() }
                    )
                } else {
                    val plan = args.requireString("plan").trim()
                    val seconds = args.optLong("seconds", 0)
                    if (plan.isEmpty() || seconds <= 0) throw CommandException(
                        "announce cần plan + seconds > 0 (hoặc done=true)",
                        "Gửi {plan:\"...\", next:\"...\", seconds:30} " +
                            "trước việc dài, xong gửi {done:true}"
                    )
                    ControlIndicator.onAnnounce(
                        appContext, plan,
                        args.optString("next").takeIf { it.isNotBlank() },
                        seconds,
                        args.optLong("started_ago_ms", 0)
                    )
                }
                JSONObject().apply {
                    put("announce_active", ControlIndicator.announceActive())
                    put("indicator", ControlIndicator.statusJson(appContext))
                }
            }
            // Tự cài bản mới: kiểm SHA-256/package/version/chứng chỉ trong
            // SelfUpdate, lệch là hủy. Không nằm trong sequence (cài đè
            // thay tiến trình giữa chuỗi thì các bước sau chết theo).
            "update_app" -> {
                if (inSequence) throw CommandException(
                    "update_app không chạy trong sequence",
                    "Gửi update_app thành lệnh riêng, xong ping kiểm version mới"
                )
                SelfUpdate.update(
                    appContext,
                    args.requireString("url").trim(),
                    args.requireString("sha256"),
                    args.optLong("version_code", 0)
                )
            }
            "install_apk" -> SelfUpdate.installApk(
                appContext, args.requireString("url").trim(),
                args.requireString("sha256"), args.requireString("package").trim())
            "open_app" -> openApp(args)
            "open_app_settings" -> openAppSettings(args)
            "check_permission" -> checkPermission(args)
            "open_url" -> openUrl(args)
            "tap_text" -> service().tapTextWait(
                args.requireString("text"),
                args.optBoolean("exact", false),
                args.optLong("wait_ms", 0)
            )
            "tap_index" -> service().tapIndex(args.requireInt("index"))
            "tap_xy" -> service().tapXY(args.requireInt("x"), args.requireInt("y"), args.optLong("ms", 0))
            "gesture_path" -> {
                val arr = args.optJSONArray("points") ?: throw CommandException(
                    "gesture_path thiếu points", "Gửi points [[x,y],[x,y],...]")
                val pts = mutableListOf<Pair<Int, Int>>()
                for (i in 0 until arr.length()) {
                    val pt = arr.optJSONArray(i)
                        ?: throw CommandException("points[$i] phải là [x,y]", "Sửa points rồi gửi lại")
                    pts.add(pt.optInt(0) to pt.optInt(1))
                }
                service().gesturePath(pts, args.optLong("ms", 900))
            }
            "gesture_multi" -> {
                val arr = args.optJSONArray("strokes") ?: throw CommandException(
                    "gesture_multi thiếu strokes",
                    "Gửi strokes [{points:[[x,y],[x,y]],start_ms:0,ms:500}]")
                val strokes = mutableListOf<Triple<List<Pair<Int, Int>>, Long, Long>>()
                for (i in 0 until arr.length()) {
                    val stroke = arr.optJSONObject(i) ?: throw CommandException(
                        "strokes[$i] phải là object", "Sửa strokes rồi gửi lại")
                    val pointsArr = stroke.optJSONArray("points") ?: throw CommandException(
                        "strokes[$i] thiếu points", "Bổ sung points [[x,y],...]")
                    val pts = mutableListOf<Pair<Int, Int>>()
                    for (j in 0 until pointsArr.length()) {
                        val pt = pointsArr.optJSONArray(j) ?: throw CommandException(
                            "strokes[$i].points[$j] phải là [x,y]", "Sửa points rồi gửi lại")
                        pts.add(pt.optInt(0) to pt.optInt(1))
                    }
                    strokes.add(Triple(
                        pts,
                        stroke.optLong("start_ms", 0),
                        stroke.optLong("ms", args.optLong("ms", 500))
                    ))
                }
                service().gestureMulti(strokes)
            }
            "long_press" -> service().longPress(
                args.requireInt("x"), args.requireInt("y"),
                args.optLong("ms", 500)
            )
            "swipe" -> if (args.has("direction")) {
                // Dạng AppAgent: swipe {direction, distance?, ms?} — bổ sung,
                // dạng tọa độ x1..y2 cũ giữ nguyên.
                service().swipeDirection(
                    args.requireString("direction"),
                    args.optDouble("distance", 0.45),
                    args.optLong("ms", 150)
                )
            } else {
                service().swipe(
                    args.requireInt("x1"), args.requireInt("y1"),
                    args.requireInt("x2"), args.requireInt("y2"),
                    args.optLong("ms", 150)
                )
            }
            "scroll_until" -> service().scrollUntil(
                args.requireString("text"),
                args.optString("direction", "down"),
                args.optInt("max_scrolls", 8)
            )
            "input_text" -> service().inputText(
                args.requireString("text"),
                args.optBoolean("clear", false)
            )
            "read_screen" -> service().readScreen(args.optInt("max_nodes", 300))
            "screenshot" -> service().screenshot(
                args.optInt("quality", 60),
                args.optDouble("scale", 0.5)
            )
            "key" -> service().globalKey(args.requireString("name"))
            "wait_package" -> service().waitPackage(
                args.requireString("package"),
                args.optLong("timeout_ms", 10_000)
            )
            "wait_text" -> service().waitText(
                args.requireString("text"),
                args.optLong("timeout_ms", 10_000),
                args.optBoolean("exact", false)
            )
            "sequence" -> {
                if (inSequence) throw CommandException(
                    "Không lồng sequence trong sequence",
                    "Gộp các bước vào một sequence duy nhất"
                )
                runSequence(args)
            }
            // Rẽ nhánh tại chỗ theo chữ trên màn hình: kế hoạch nhiều bước
            // gửi một lần, app tự quyết then/else, không vòng về Muse.
            "if_text" -> runIfText(args, allowSensitive, ifDepth)
            // Mốc ẩn A: màn hình ảo nền. Cổng nhạy cảm/ngân hàng xét
            // display đích trong bgCommand, KHÔNG dùng cổng màn chính ở
            // trên (bg_* cố ý không nằm trong WRITE_COMMANDS).
            in BgCommands.ALL -> bgCommand(cmd, args, allowSensitive)
            "bg_bootstrap" -> bgBootstrapCommand(args)
            // D: forward ADB qua relay (start tự bật/tìm cổng gỡ lỗi).
            "tcp_forward_start" -> tcpForwardStart(args)
            "tcp_forward_stop" -> tcpForwardStop(args)
            // B fastlane: chờ điều kiện event-driven, diff cây, chuỗi nhanh.
            "wait_for" -> waitFor(args)
            "read_screen_diff" -> service().readScreenDiff(
                args.optString("since_hash").takeIf { it.isNotBlank() },
                args.optInt("max_nodes", 300)
            )
            "sequence_fast" -> sequenceFast(args, allowSensitive)
            // E jobqueue: việc bền + outbox offline (PAUSE_ALL cổng cứng).
            in JOB_COMMANDS -> jobCommand(cmd, args)
            // C livestream (sau mốc ẩn, không chặn mốc 1): LAN chạy độc
            // lập; relay chờ worker /live* theo hợp đồng C, không hứa
            // <200ms qua relay/4G.
            "live_start", "live_stop", "live_status" -> liveCommand(cmd, args)
            else -> throw CommandException(
                "Lệnh \"$cmd\" không hỗ trợ",
                "Lệnh hợp lệ: wake_unlock, wake_unlock_full, pattern_status, pause_control, ping, accessibility, permissions_status, announce, update_app, open_app, open_app_settings, check_permission, " +
                    "open_url, tap_text, tap_index, tap_xy, long_press, gesture_path, gesture_multi, swipe, scroll_until, " +
                    "input_text, read_screen, screenshot, key, wait_text, wait_package, " +
                    "if_text, sequence, bg_status, bg_bootstrap, bg_open_app, bg_read_screen, " +
                    "bg_tap, bg_sequence, bg_screenshot, bg_release, tcp_forward_start, tcp_forward_stop, " +
                    "wait_for, read_screen_diff, sequence_fast, job_submit, job_status, " +
                    "job_cancel, job_list, job_resume, outbox_status, outbox_peek, outbox_ack, " +
                    "live_start, live_stop, live_status"
            )
        }
    }

    // ---------- Mốc ẩn: bgdisplay / bootstrap / tcpforward / fastlane / jobqueue ----------

    /** Package ngân hàng: không bao giờ mở/chạm trên màn hình ảo. */
    private fun isBankingPackage(pkg: String): Boolean {
        val p = pkg.lowercase()
        return BANKING_PACKAGE_MARKERS.any { p.contains(it) }
    }

    private fun noteUserIdleConfirmed(args: JSONObject) {
        if (args.optBoolean("user_idle_confirmed", false)) {
            // Chỉ runbook/coordinator sau tiền kiểm "anh không dùng máy"
            // mới gửi cờ này; hạn 5 phút, không lưu bền.
            userIdleConfirmedUntilMs = System.currentTimeMillis() + 5 * 60_000L
        }
    }

    private fun bgCommand(cmd: String, args: JSONObject, allowSensitive: Boolean): JSONObject {
        noteUserIdleConfirmed(args)
        if (cmd == BgCommands.RELEASE && LiveStreamManager.isActive &&
            LiveStreamManager.config.mode == "external"
        ) {
            // Đang phát màn hình ảo: tắt live (gỡ Surface) trước khi gỡ
            // display, không để encoder treo khung cuối.
            LiveStreamManager.stop(appContext, "bg_release")
        }
        if (cmd == BgCommands.OPEN_APP) {
            val pkg = args.optString("package", "").trim()
            if (pkg.isNotEmpty() && isBankingPackage(pkg)) {
                throw CommandException(
                    "Không mở app ngân hàng ($pkg) trên màn hình ảo",
                    "Ngân hàng chỉ anh tự dùng trên màn chính khi Trợ năng đã tắt; " +
                        "việc nền chọn app an toàn khác"
                )
            }
        }
        if (cmd == BgCommands.TAP && !allowSensitive) {
            // Cổng nhạy cảm theo display ĐÍCH, không theo màn chính.
            val displayId = runCatching {
                bgManager.status(ping = false).optInt("display_id", -1)
            }.getOrDefault(-1)
            val svc = ControlAccessibilityService.instance
            if (svc != null && displayId > 0) {
                val bgPkg = svc.packageOnDisplay(displayId)
                if (bgPkg != null && isBankingPackage(bgPkg)) {
                    throw CommandException(
                        "Dừng bg_tap: màn hình ảo đang ở app ngân hàng ($bgPkg)",
                        "Không chạm ngân hàng qua điều khiển; bg_release đóng display nền"
                    )
                }
                svc.sensitiveReasonForDisplay(displayId)?.let { reason ->
                    throw CommandException(
                        "Dừng trước bg_tap nhạy cảm: $reason",
                        "Cần anh xử lý tay bước đăng nhập/xác minh, hoặc gửi lại " +
                            "với allow_sensitive=true nếu chắc chắn"
                    )
                }
            }
        }
        // 6.24 bg_install_apk: app tai + kiem SHA/package, dat file ngoai
        // roi helper shell pm install thang (khong hop thoai).
        var effectiveArgs = args
        var downloadInfo: JSONObject? = null
        if (cmd == BgCommands.INSTALL_APK) {
            downloadInfo = SelfUpdate.downloadVerifiedExternal(
                appContext, args.requireString("url").trim(),
                args.requireString("sha256"), args.requireString("package").trim())
            effectiveArgs = JSONObject(args.toString()).apply {
                put("path", downloadInfo.optString("path"))
            }
        }
        val result = try {
            if (cmd == BgCommands.SEQUENCE) {
                // Chuoi tai cho: cong ngan hang/nhay cam xet display
                // dich truoc MOI buoc ghi, Tam dung/Dung cat chuoi.
                bgManager.sequence(
                    args,
                    shouldStop = {
                        ControlIndicator.isPaused(appContext) ||
                            ControlIndicator.stopRequested
                    },
                    beforeWrite = { displayId ->
                        val svc = ControlAccessibilityService.instance
                        val bgPkg = svc?.packageOnDisplay(displayId)
                        if (bgPkg != null && isBankingPackage(bgPkg)) {
                            throw CommandException(
                                "Dung bg_sequence: man hinh ao dang o app ngan hang ($bgPkg)",
                                "Khong cham ngan hang qua dieu khien; bg_release dong display nen"
                            )
                        }
                        if (!allowSensitive) {
                            svc?.sensitiveReasonForDisplay(displayId)
                                ?.let { reason ->
                                    throw CommandException(
                                        "Dung bg_sequence truoc buoc ghi nhay cam: $reason",
                                        "Can anh xu ly tay buoc dang nhap/xac minh, hoac gui lai " +
                                            "voi allow_sensitive=true neu chac chan"
                                    )
                                }
                        }
                    }
                )
            } else bgManager.handleCommand(cmd, effectiveArgs)
        } catch (e: BgException) {
            // Fallback thật: trao Binder bị ROM chặn (provider permission/
            // SELinux) thì chuyển transport stdio một lần rồi thử lại —
            // gỡ lỗi ở lại bật suốt phiên stdio, tắt kiểm chứng khi
            // release stop_helper. Không giả vờ binder đã chạy.
            if (e.errorCode == "HANDOFF_TIMEOUT" &&
                bgTransportMode == BgDisplayManager.TRANSPORT_BINDER &&
                cmd == BgCommands.OPEN_APP
            ) {
                Log.w("MotChamBg", "Binder handoff timeout, fallback stdio", e)
                bgTransportMode = BgDisplayManager.TRANSPORT_STDIO
                bgManager = newBgManager(bgTransportMode)
                try {
                    bgManager.handleCommand(cmd, args)
                        .put("transport_fallback", "stdio_after_binder_handoff_timeout")
                } catch (e2: BgException) {
                    throw CommandException(
                        "[${e2.errorCode}] ${e2.message}",
                        e2.suggestion ?: "bg_status để xem trạng thái helper/display"
                    )
                }
            } else {
                throw CommandException(
                    "[${e.errorCode}] ${e.message}",
                    e.suggestion ?: "bg_status để xem trạng thái helper/display rồi thử lại"
                )
            }
        }
        downloadInfo?.let { result.put("download", it) }
        when (cmd) {
            BgCommands.OPEN_APP -> {
                if (bgTransportMode == BgDisplayManager.TRANSPORT_BINDER) {
                    // 6.19: KHÔNG đóng ADB/tắt gỡ lỗi ngay sau open —
                    // máy thật 11:32 helper chết ~1s sau finishBootstrap
                    // (con shell ADB chưa tách phiên). Giữ suốt phiên
                    // như stdio; release stop_helper đóng + tắt + kiểm.
                    val finish = runCatching { bgBootstrap.keepAdbForSession() }
                        .getOrElse { e ->
                            JSONObject().put("wifi_off_verified", false)
                                .put("finish_error", e.message)
                        }
                    result.put("bootstrap_finish", finish)
                    result.put("wifi_off_verified",
                        finish.optBoolean("wifi_off_verified", false))
                } else {
                    result.put("wifi_off_verified", false)
                    result.put("wifi_note",
                        "Transport stdio: Gỡ lỗi Wi-Fi còn bật suốt phiên, " +
                            "bg_release {stop_helper:true} sẽ tắt + kiểm chứng")
                }
            }
            BgCommands.RELEASE -> {
                if (args.optBoolean("stop_helper", false)) {
                    // Release trọn: đóng kênh ADB giữ phiên + tắt gỡ
                    // lỗi + kiểm chứng (6.19, cả binder lẫn stdio).
                    val off = runCatching {
                        bgBootstrap.finishBootstrap()
                            .optBoolean("wifi_off_verified", false)
                    }.getOrDefault(false)
                    result.put("wifi_off_verified", off)
                }
            }
            BgCommands.STATUS -> {
                result.put("bootstrap", bgBootstrap.statusJson())
                result.put("write_secure_settings",
                    bgBootstrap.debugging.hasWriteSecureSettings())
                result.put("spake2_available", true)
                result.put("pairing_route",
                    "Tự ghép nội bộ một nút kiểu Mika: anh bấm Bật chạy ẩn " +
                        "trong Một Chạm, app tự đọc mã trên máy và ghép " +
                        "SPAKE2 nội bộ; mã không qua relay/chat/log. " +
                        "Đã ghép rồi app tự nối lại, tự bật/tắt gỡ lỗi")
                result.put("self_pair", SelfPairing.statusJson())
            }
        }
        return result
    }

    /**
     * bg_bootstrap {action: status|self_pair|self_pair_status|finish|off,
     * user_idle_confirmed?}
     * self_pair: tự ghép nội bộ một nút kiểu Mika — app tự điều hướng
     * Cài đặt, tự đọc mã trên máy, ghép SPAKE2 nội bộ. Mã ghép tuyệt
     * đối không nhận qua relay/chat/log; action pair cũ bị gỡ.
     */
    private fun bgBootstrapCommand(args: JSONObject): JSONObject {
        noteUserIdleConfirmed(args)
        val action = args.optString("action", "status").lowercase()
        return try {
            when (action) {
                "status" -> JSONObject().apply {
                    put("bootstrap", bgBootstrap.statusJson())
                    put("write_secure_settings",
                        bgBootstrap.debugging.hasWriteSecureSettings())
                    put("grant_command",
                        "adb shell pm grant ${appContext.packageName} " +
                            "android.permission.WRITE_SECURE_SETTINGS")
                    put("spake2_available", true)
                    put("user_idle_for_bootstrap", isUserIdleForBootstrap())
                    put("self_pair", SelfPairing.statusJson())
                }
                "self_pair" -> SelfPairing.start(appContext, bgBootstrap)
                "self_pair_status" -> SelfPairing.statusJson()
                "self_pair_cancel" -> SelfPairing.cancel()
                "pair" -> throw BgException(
                    "PAIRING_CODE_VIA_RELAY_FORBIDDEN",
                    "Không nhận mã ghép qua relay/chat",
                    "Dùng bg_bootstrap {action:self_pair} hoặc anh bấm " +
                        "Bật chạy ẩn trong Một Chạm; app tự đọc mã trên máy"
                )
                "external_arm" -> {
                    armExternalBootstrap()
                    JSONObject().apply {
                        put("armed", true)
                        put("next", "bg_open_app {deadline_ms:60000} rồi poll " +
                            "external_status lấy shell_command + secret_wire")
                    }
                }
                "external_status" -> JSONObject().apply {
                    val pending = pendingExternalSpec
                    put("pending", pending != null &&
                        System.currentTimeMillis() < pendingExternalExpiresMs)
                    if (pending != null) {
                        put("spec", pending)
                        // Bí mật một lần, chỉ qua relay đã xác thực, hết
                        // hạn 90s và bị xóa ngay sau khi helper chạy.
                        put("secret_wire", pendingExternalSecret)
                        put("expires_in_ms",
                            (pendingExternalExpiresMs -
                                System.currentTimeMillis()).coerceAtLeast(0))
                    }
                }
                "external_done" -> {
                    externalLaunchLatch?.countDown()
                    JSONObject().put("accepted", true)
                }
                "probe" -> bgBootstrap.probeAdb()
                "finish" -> bgBootstrap.finishBootstrap()
                "off" -> JSONObject().apply {
                    put("wifi_off_verified", bgBootstrap.turnOffAndVerify(
                        args.optLong("timeout_ms", 15_000)))
                    put("bootstrap", bgBootstrap.statusJson())
                }
                else -> throw CommandException(
                    "bg_bootstrap action \"$action\" không hợp lệ",
                    "Dùng một trong: status, self_pair, self_pair_status, " +
                        "self_pair_cancel, finish, off, external_arm, " +
                        "external_status, external_done"
                )
            }
        } catch (e: BgException) {
            throw CommandException(
                "[${e.errorCode}] ${e.message}",
                e.suggestion ?: "bg_bootstrap {action:status} để xem trạng thái"
            )
        }
    }

    private fun tcpForwardStart(args: JSONObject): JSONObject {
        noteUserIdleConfirmed(args)
        // Tự bật gỡ lỗi (auto) chỉ khi anh không đang dùng máy, trừ khi
        // coordinator đã tiền kiểm + xác nhận rảnh. Cổng explicit do
        // coordinator cấp (đã bật sẵn) thì không toggle nên cho qua.
        val auto = args.optBoolean("auto_wifi_debug", false) ||
            args.optInt("port", 0) == 0
        if (auto && !isUserIdleForBootstrap()) {
            throw CommandException(
                "Anh đang dùng máy — chưa tự bật Gỡ lỗi Wi-Fi",
                "Chờ máy khóa/rảnh, hoặc tiền kiểm rồi gửi user_idle_confirmed=true"
            )
        }
        val result = tcpForwardSession().start(args)
        if (!result.optBoolean("ok", false)) {
            throw CommandException(
                "tcp_forward_start lỗi: ${result.optString("error", "unknown")}",
                "Kiểm tra WRITE_SECURE_SETTINGS đã cấp chưa, Gỡ lỗi Wi-Fi/mDNS " +
                    "có bị HyperOS chặn không; hoặc cấp port explicit"
            )
        }
        return result
    }

    private fun tcpForwardStop(args: JSONObject): JSONObject {
        val result = tcpForwardSession().stop(args)
        // stop luôn qua pause: tắt gỡ lỗi là hành động an toàn.
        return result.put("wifi_debug_state_known",
            result.has("wifi_debug"))
    }

    /** B fastlane wait_for {cond:{kind,...}, timeout_ms} — event-driven. */
    private fun waitFor(args: JSONObject): JSONObject {
        val condObj = args.optJSONObject("cond") ?: throw CommandException(
            "wait_for thiếu cond",
            "Gửi cond {kind:text_present|text_absent|package|stable|all|any, ...}"
        )
        val condition = try {
            SequenceParser.parseCondition(JsonBridge.toMap(condObj))
        } catch (e: IllegalArgumentException) {
            throw CommandException(e.message ?: "cond không hợp lệ",
                "cond hợp lệ: text_present/text_absent/package/stable/all/any")
        }
        val svc = service()
        val probe = LambdaProbe(
            hasTextFn = { text, exact -> svc.hasText(text, exact) },
            foregroundFn = { svc.rootInActiveWindow?.packageName?.toString() },
            treeHashFn = { svc.treeHash() }
        )
        val result = WaitEngine(probe, svc.eventSource).await(
            condition,
            args.optLong("timeout_ms", 10_000)
        ) {
            ControlIndicator.isPaused(appContext) || ControlIndicator.stopRequested
        }
        if (!result.satisfied) {
            throw CommandException(
                "wait_for hết hạn/kẹt: ${result.condition} sau ${result.waitedMs}ms",
                "read_screen để xem trạng thái thật rồi chờ lại điều kiện đúng"
            )
        }
        return JSONObject(result.toJson())
    }

    /**
     * B fastlane sequence_fast {steps, max_duration_ms, max_touches}:
     * chạy tại chỗ, cổng nhạy cảm màn chính kiểm trước MỖI bước ghi
     * (StepRunner bọc service trực tiếp nên phải tự giữ cổng), pause/
     * Dừng của anh cắt chuỗi qua ControlGate.
     */
    private fun sequenceFast(args: JSONObject, allowSensitive: Boolean): JSONObject {
        val plan = try {
            SequenceParser.parse(JsonBridge.toMap(args))
        } catch (e: IllegalArgumentException) {
            throw CommandException(e.message ?: "sequence_fast không hợp lệ",
                "Gửi {steps:[{cmd,args}], max_duration_ms, max_touches}")
        }
        val svc = service()
        fun sensitiveGate() {
            if (!allowSensitive) {
                svc.sensitiveScreenReason()?.let { reason ->
                    throw CommandException(
                        "Dừng sequence_fast trước bước ghi nhạy cảm: $reason",
                        "Anh xử lý tay bước xác minh, hoặc allow_sensitive=true nếu chắc chắn"
                    )
                }
            }
        }
        val runner = LambdaStepRunner(
            probe = LambdaProbe(
                hasTextFn = { text, exact -> svc.hasText(text, exact) },
                foregroundFn = { svc.rootInActiveWindow?.packageName?.toString() },
                treeHashFn = { svc.treeHash() }
            ),
            events = svc.eventSource,
            tapTextFn = { text, exact -> sensitiveGate(); svc.tapTextWait(text, exact, 0) },
            tapXYFn = { x, y, ms -> sensitiveGate(); svc.tapXY(x, y, ms) },
            swipeCoordsFn = { x1, y1, x2, y2, ms ->
                sensitiveGate(); svc.swipe(x1, y1, x2, y2, ms)
            },
            swipeDirectionFn = { dir, ms ->
                sensitiveGate(); svc.swipeDirection(dir, 0.45, ms)
            },
            inputFn = { text, clear -> sensitiveGate(); svc.inputText(text, clear) },
            scrollOnceFn = { dir ->
                sensitiveGate()
                // scroll_until down = xem nội dung phía dưới = vuốt lên.
                val swipeDir = when (dir.lowercase()) {
                    "down" -> "up"; "up" -> "down"
                    "right" -> "left"; "left" -> "right"
                    else -> dir
                }
                svc.swipeDirection(swipeDir, 0.45, 150)
            }
        )
        val gate = object : ControlGate {
            override fun isPaused(): Boolean =
                ControlIndicator.isPaused(appContext)
            override fun isStopRequested(): Boolean =
                ControlIndicator.stopRequested
        }
        return JSONObject(SequenceExecutor(runner, gate).execute(plan).toJson())
    }

    /**
     * C livestream, anh chốt 18/12: PIN + CHỈ trong nhà (LAN), không
     * relay. Hai nguồn:
     *  - Màn hình ảo (display_id>0 | mode=external | source=bg, hoặc có
     *    package để tự mở app lên màn hình ảo trước): encoder H.264 ở
     *    app, Surface parcel qua Binder cho helper gắn vào
     *    VirtualDisplay — không xin phép MediaProjection, không giành
     *    màn chính. live_stop gỡ Surface, trả VD về ImageReader.
     *  - Màn chính (không display_id): MediaProjection, anh bấm Cho
     *    phép mỗi phiên (Android 16), pause giữ lệnh này.
     * live_stop tắt an toàn qua pause; live_status chỉ đọc.
     */
    private fun liveCommand(cmd: String, args: JSONObject): JSONObject {
        if (cmd != "live_start") {
            return LiveStreamManager.handleCommand(appContext, cmd, args)
                ?: throw CommandException("Lệnh live lạ: $cmd",
                    "Dùng live_start, live_stop hoặc live_status")
        }
        // Chỉ LAN trong nhà theo lệnh anh: relay/both đều bị ép về lan.
        val a = JSONObject(args.toString()).put("transport", "lan")
        val wantBg = a.optInt("display_id", 0) > 0 ||
            a.optString("mode") == "external" ||
            a.optString("source") == "bg" ||
            a.optString("package").isNotBlank()
        if (!wantBg) {
            return LiveStreamManager.handleCommand(appContext, cmd, a)
                ?: throw CommandException("Lệnh live lạ: $cmd",
                    "Dùng live_start, live_stop hoặc live_status")
        }
        // Có package mà chưa có display: mở app lên màn hình ảo trước
        // (qua cùng cổng ngân hàng của bgCommand).
        val pkg = a.optString("package").trim()
        var (displayId, dispW, dispH) = bgManager.liveDisplayInfo()
        if (displayId <= 0 && bgTransportMode == BgDisplayManager.TRANSPORT_STDIO) {
            // Lần trước rơi stdio (handoff timeout): live thử lại Binder
            // trước; stdio vẫn còn đường kéo Surface qua provider.
            bgTransportMode = BgDisplayManager.TRANSPORT_BINDER
            bgManager = newBgManager(bgTransportMode)
        }
        if (pkg.isNotEmpty() && displayId <= 0) {
            bgCommand(BgCommands.OPEN_APP, JSONObject(a.toString()), false)
            val info = bgManager.liveDisplayInfo()
            displayId = info.first; dispW = info.second; dispH = info.third
        }
        if (displayId <= 0) {
            throw CommandException(
                "Chưa có màn hình ảo để phát trực tiếp",
                "bg_open_app {package} mở app lên màn hình ảo trước, hoặc " +
                    "live_start {package:\"com.example.app\"} để tự mở rồi phát"
            )
        }
        // Chốt ngân hàng: không phát màn hình ảo đang ở app ngân hàng.
        val bgPkg = ControlAccessibilityService.instance
            ?.packageOnDisplay(displayId) ?: bgManager.currentPackageName()
        if (bgPkg != null && isBankingPackage(bgPkg)) {
            throw CommandException(
                "Không phát trực tiếp màn hình ảo đang ở app ngân hàng ($bgPkg)",
                "bg_release đóng display nền; ngân hàng chỉ anh tự dùng màn chính"
            )
        }
        a.put("display_id", displayId)
        val manager = bgManager
        val result = LiveStreamManager.startExternalSurface(
            appContext, a,
            onSurface = { surface ->
                // Kích thước encoder thật: fitSize cùng công thức service.
                val cfg = LiveStreamManager.config
                val (ew, eh) = vn.motcham.dieukhien.livestream.ScreenEncoder
                    .fitSize(dispW, dispH, cfg.maxDimension)
                try {
                    manager.attachLiveSurface(surface, ew, eh)
                } catch (e: BgException) {
                    throw IllegalStateException("[${e.errorCode}] ${e.message}", e)
                }
            },
            onStop = {
                // Gỡ Surface trả VD về ImageReader, nền để không chặn
                // luồng dừng service; lỗi ghi log, bg_screenshot sẽ báo.
                Thread({
                    runCatching { manager.attachLiveSurface(null) }
                        .onFailure { Log.w("MotChamBg", "detach live surface lỗi", it) }
                }, "motcham-live-detach").apply { isDaemon = true; start() }
            },
            displayWidth = dispW,
            displayHeight = dispH,
        )
        return result.apply {
            put("source", "bg_virtual_display")
            put("lan_only", true)
            put("bg_package", bgPkg ?: JSONObject.NULL)
        }
    }

    /** E jobqueue: lệnh job/outbox qua JobApi, engine do ConnectionService giữ. */
    private fun jobCommand(cmd: String, args: JSONObject): JSONObject {
        val api = jobApi ?: throw CommandException(
            "Hàng đợi việc chưa khởi tạo",
            "ConnectionService chưa dựng engine; ping kiểm tra kết nối rồi thử lại"
        )
        if (cmd == "job_submit") {
            val type = args.optString("type", "")
            if (type !in JOB_TYPES) {
                throw CommandException(
                    "job type \"$type\" không hỗ trợ",
                    "Type hợp lệ: ${JOB_TYPES.joinToString(", ")}"
                )
            }
            if (args.optString("idempotency_key", "").isBlank()) {
                throw CommandException(
                    "job_submit thiếu idempotency_key",
                    "Cấp khóa ổn định theo việc để chống chạy trùng sau reconnect"
                )
            }
        }
        val result = JSONObject(api.handle(cmd, args.toString()))
        if (!result.optBoolean("ok", false)) {
            throw CommandException(
                result.optString("error", "jobqueue lỗi"),
                "job_list/job_status để xem trạng thái việc"
            )
        }
        return result
    }

    /**
     * Executor cho JobQueueEngine (ConnectionService gọi trên thread nền).
     * Pause mặc định PAUSE_ALL do engine giữ: việc mới không khởi động,
     * việc đang chạy kiểm ctx.shouldStop() tại checkpoint. Mọi đường
     * vẫn qua cổng pause/nhạy cảm/ngân hàng của runCommand/bgCommand.
     */
    fun executeJob(job: JobRecord, ctx: JobContext): JobOutcome {
        if (ctx.shouldStop()) return JobOutcome.Paused(job.checkpointJson)
        val args = runCatching { JSONObject(job.argsJson) }
            .getOrElse { JSONObject() }
        ControlIndicator.onCommandStart(
            appContext, "Việc nền: ${job.type}",
            next = "Kết quả đồng bộ khi có mạng"
        )
        return try {
            ctx.heartbeat()
            val result: JSONObject = when (job.type) {
                "sequence" -> runCommand(
                    "sequence", args, inSequence = false,
                    allowSensitive = args.optBoolean("allow_sensitive", false)
                ) as JSONObject
                "sequence_fast" -> sequenceFast(
                    args, args.optBoolean("allow_sensitive", false))
                "bgdisplay" -> {
                    val bgCmd = args.optString("cmd", BgCommands.OPEN_APP)
                    val bgArgs = args.optJSONObject("args") ?: JSONObject()
                    if (bgCmd !in BgCommands.ALL) {
                        return JobOutcome.Fatal("bgdisplay cmd lạ: $bgCmd")
                    }
                    bgCommand(bgCmd, bgArgs,
                        bgArgs.optBoolean("allow_sensitive", false))
                }
                "tcpforward" -> {
                    // Token phiên bị redact khi lưu bền nên job không giữ
                    // được token start; chỉ stop (tắt an toàn) là bền.
                    val action = args.optString("action", "stop").lowercase()
                    if (action != "stop") {
                        return JobOutcome.Fatal(
                            "tcpforward job chỉ hỗ trợ stop; start cần token " +
                                "phiên trực tiếp qua relay, không lưu bền")
                    }
                    tcpForwardStop(args)
                }
                "command" -> {
                    val inner = args.optString("cmd", "")
                    if (inner in JOB_FORBIDDEN_COMMANDS || inner.isBlank()) {
                        return JobOutcome.Fatal("command job cấm lệnh: $inner")
                    }
                    val innerArgs = args.optJSONObject("args") ?: JSONObject()
                    val out = runCommand(
                        inner, innerArgs, inSequence = false,
                        allowSensitive = innerArgs.optBoolean("allow_sensitive", false)
                    )
                    out as? JSONObject ?: JSONObject().put("value", out.toString())
                }
                else -> return JobOutcome.Fatal("job type lạ: ${job.type}")
            }
            if (ctx.shouldStop()) {
                return JobOutcome.Paused(
                    JSONObject().put("stage", "done_before_pause").toString())
            }
            ctx.checkpoint(100, null)
            // Evidence gọn, không nhét ảnh base64 vào outbox (trần 64KB).
            val evidence = JSONObject().apply {
                result.optJSONObject("timing_ms")?.let { put("timing_ms", it) }
                if (result.has("display_id")) put("display_id", result.optInt("display_id"))
                if (result.has("bytes")) put("screenshot_bytes", result.optInt("bytes"))
                if (result.has("wifi_off_verified")) {
                    put("wifi_off_verified", result.optBoolean("wifi_off_verified"))
                }
            }
            val cleanResult = JSONObject(result.toString()).apply {
                remove("jpeg_base64")
            }
            JobOutcome.Done(cleanResult.toString(), evidence.toString())
        } catch (e: CommandException) {
            JobOutcome.Retryable(e.message ?: "lệnh việc nền lỗi")
        } catch (e: Exception) {
            JobOutcome.Retryable("${e.javaClass.simpleName}: ${e.message}")
        } finally {
            ControlIndicator.onCommandEnd("Việc nền: ${job.type}")
        }
    }

    /**
     * Chuỗi nhiều bước chạy một mạch tại chỗ, dừng khi bước lỗi (trừ bước
     * optional). Bước if_text rẽ nhánh then/else theo chữ trên màn hình tại
     * chỗ — kế hoạch gửi một lần, không vòng về Muse mỗi bước.
     * Gặp màn hình đăng nhập/xác minh/CAPTCHA thì bước ghi bị dừng và báo
     * rõ để người tiếp quản, không bấm bừa (học Mobile-Agent/Open-AutoGLM)
     * — cổng này áp cho mọi lệnh ghi, kể cả lệnh đơn ngoài sequence.
     * Muốn vượt qua có chủ đích: args.allow_sensitive = true.
     */
    private fun runSequence(args: JSONObject): JSONObject {
        val steps = args.optJSONArray("steps") ?: throw CommandException(
            "sequence thiếu steps",
            "Gửi args.steps là mảng [{cmd,args},...]"
        )
        val allowSensitive = args.optBoolean("allow_sensitive", false)
        val results = try {
            runSteps(steps, allowSensitive, ifDepth = 0)
        } catch (e: StepsStoppedException) {
            // Trả lỗi ở cấp sequence nhưng vẫn kèm kết quả từng bước đã chạy.
            throw SequenceStoppedException(e.index, e.message, e.stepResults)
        }
        var skipped = 0
        for (i in 0 until results.length()) {
            if (results.optJSONObject(i)?.optBoolean("skipped", false) == true) skipped++
        }
        return JSONObject().apply {
            put("steps", results)
            put("completed", steps.length())
            put("skipped", skipped)
            // return_screen=true: kèm cây giao diện cuối chuỗi trong cùng
            // phản hồi — một vòng relay cho cả chuỗi + đọc kết quả,
            // không chụp màn hình, không gửi lệnh đọc riêng.
            if (args.optBoolean("return_screen", false)) {
                runCatching {
                    service().readScreen(args.optInt("max_nodes", 200))
                }.onSuccess { put("screen", it) }
            }
        }
    }

    /**
     * Chạy một mảng bước (sequence gốc hoặc nhánh then/else của if_text).
     * Bước lỗi thường -> dừng, ném StepsStoppedException kèm kết quả đã chạy.
     * Bước optional (step.optional hoặc step.args.optional) lỗi -> ghi
     * ok=false + skipped=true rồi chạy tiếp, không dừng cả chuỗi.
     * Lồng sequence vẫn cấm; if_text lồng tối đa 2 cấp (xem runIfText).
     */
    private fun runSteps(steps: JSONArray, allowSensitive: Boolean, ifDepth: Int): JSONArray {
        val results = JSONArray()
        for (i in 0 until steps.length()) {
            if (ControlIndicator.stopRequested) {
                throw StepsStoppedException(
                    i, "Anh đã bấm Dừng trên viên chỉ báo", null,
                    results
                )
            }
            val step = steps.optJSONObject(i) ?: JSONObject()
            val stepCmd = step.optString("cmd", "")
            val stepArgs = step.optJSONObject("args") ?: JSONObject()
            val optional = step.optBoolean("optional", false) ||
                stepArgs.optBoolean("optional", false)
            val stepStarted = System.currentTimeMillis()
            val nextStep = steps.optJSONObject(i + 1)
            ControlIndicator.onCommandStart(
                appContext, commandLabel(stepCmd, stepArgs),
                next = nextStep?.let {
                    commandLabel(
                        it.optString("cmd", ""),
                        it.optJSONObject("args") ?: JSONObject()
                    )
                }
            )
            try {
                // Cổng màn nhạy cảm nằm trong runCommand (áp cho mọi lệnh ghi);
                // allow_sensitive ở cấp sequence/nhánh hoặc riêng bước đều mở cổng.
                val result = runCommand(
                    stepCmd, stepArgs, inSequence = true,
                    allowSensitive = allowSensitive ||
                        stepArgs.optBoolean("allow_sensitive", false),
                    ifDepth = ifDepth
                )
                results.put(JSONObject().apply {
                    put("cmd", stepCmd)
                    put("ok", true)
                    if (optional) put("optional", true)
                    put("result", result)
                    put("ms", System.currentTimeMillis() - stepStarted)
                })
            } catch (e: Exception) {
                val suggestion = (e as? CommandException)?.suggestion
                    ?: "read_screen để xem trạng thái rồi thử lại"
                results.put(JSONObject().apply {
                    put("cmd", stepCmd)
                    put("ok", false)
                    if (optional) {
                        put("optional", true)
                        put("skipped", true)
                    }
                    // if_text lỗi giữa nhánh: result là object {branch,found,
                    // stopped_at,steps:[...]} để thấy bước con nào dừng.
                    put(
                        "result",
                        (e as? StepFailureException)?.partialResult
                            ?: (e.message ?: e.javaClass.simpleName)
                    )
                    put("suggestion", suggestion)
                    put("ms", System.currentTimeMillis() - stepStarted)
                })
                if (!optional) {
                    throw StepsStoppedException(i, e.message, suggestion, results)
                }
            }

            if (stepArgs.optLong("pause_after_ms", step.optLong("pause_after_ms", 80)) > 0) {
                ControlIndicator.onStepEnd(
                    commandLabel(stepCmd, stepArgs),
                    System.currentTimeMillis() - stepStarted
                )
            }
            // Chờ màn hình đổi theo sự kiện Trợ năng thay vì ngủ cố định:
            // giao diện chuyển xong là đi bước tiếp ngay.
            val pause = stepArgs.optLong(
                "pause_after_ms", step.optLong("pause_after_ms", 80)
            )
            if (pause > 0 && i < steps.length() - 1) {
                val svc = ControlAccessibilityService.instance
                if (svc != null) svc.waitForChange(pause.coerceAtMost(5_000))
                else Thread.sleep(pause.coerceAtMost(5_000))
            }
        }
        return results
    }

    /**
     * Bước rẽ nhánh if_text {text, exact?, wait_ms?, then:[steps], else:[steps]}.
     * wait_ms>0: chờ chữ xuất hiện tối đa wait_ms rồi mới quyết; =0/không gửi:
     * kiểm tra ngay tại chỗ. Thấy chữ chạy then, không thấy chạy else.
     * Kết quả {branch:"then"|"else", found, text, steps:[kết quả bước con]}.
     * Lồng if_text trong then/else tối đa 2 cấp tổng cộng; sequence vẫn cấm lồng.
     */
    private fun runIfText(args: JSONObject, allowSensitive: Boolean, ifDepth: Int): JSONObject {
        if (ifDepth >= MAX_IF_DEPTH) throw CommandException(
            "if_text lồng quá $MAX_IF_DEPTH cấp",
            "Gộp điều kiện hoặc tách thành sequence riêng"
        )
        val text = args.requireString("text")
        val exact = args.optBoolean("exact", false)
        val waitMs = args.optLong("wait_ms", 0)
        for (branchName in listOf("then", "else")) {
            if (args.has(branchName) && args.optJSONArray(branchName) == null) {
                throw CommandException(
                    "if_text.$branchName phải là mảng bước [{cmd,args},...]",
                    "Sửa args.$branchName thành mảng, hoặc bỏ hẳn nếu nhánh trống"
                )
            }
        }
        val svc = service()
        val found = if (waitMs > 0) {
            runCatching { svc.waitText(text, waitMs, exact) }.isSuccess
        } else {
            svc.hasText(text, exact)
        }
        val branch = if (found) "then" else "else"
        val branchSteps = args.optJSONArray(branch) ?: JSONArray()
        val subResults = try {
            runSteps(
                branchSteps,
                allowSensitive || args.optBoolean("allow_sensitive", false),
                ifDepth + 1
            )
        } catch (e: StepsStoppedException) {
            throw StepFailureException(
                "if_text nhánh $branch dừng ở bước con ${e.index}: ${e.message ?: "lỗi"}",
                e.suggestionText,
                JSONObject().apply {
                    put("branch", branch)
                    put("found", found)
                    put("text", text)
                    put("stopped_at", e.index)
                    put("steps", e.stepResults)
                }
            )
        }
        return JSONObject().apply {
            put("branch", branch)
            put("found", found)
            put("text", text)
            put("steps", subResults)
        }
    }

    /** Dừng một mảng bước tại bước index, mang theo kết quả đã chạy. */
    private class StepsStoppedException(
        val index: Int,
        reason: String?,
        val suggestionText: String?,
        val stepResults: JSONArray
    ) : Exception(reason)

    /** Lỗi bước kèm result một phần (if_text: nhánh + bước con đã chạy). */
    private class StepFailureException(
        message: String,
        suggestion: String?,
        val partialResult: JSONObject
    ) : CommandException(message, suggestion)

    /** Lỗi sequence mang theo kết quả từng bước; execute() gói vào result. */
    class SequenceStoppedException(
        val stoppedAt: Int,
        reason: String?,
        val stepResults: JSONArray
    ) : CommandException(
        "Sequence dừng ở bước $stoppedAt: ${reason ?: "lỗi"}",
        "Xem result.steps để biết bước nào lỗi và suggestion của bước đó"
    )

    /**
     * Đánh thức + mở khóa trong MỘT lệnh tại chỗ (anh chốt 13/12/2026:
     * tự làm hết, anh không phải chạm cho sáng). Chuỗi: WakeLock
     * SCREEN_BRIGHT + ACQUIRE_CAUSES_WAKEUP và WakeActivity
     * (setTurnScreenOn/setShowWhenLocked) bật sáng màn hình tắt đen,
     * chờ màn hình sáng thật, rồi vuốt lên mở khóa bằng Trợ năng.
     * Máy đòi mã khóa/vân tay bắt buộc (isDeviceLocked) thì KHÔNG đoán
     * mã: trả unlocked=false + secure_lock=true để báo anh mở một lần.
     */
    private fun wakeUnlock(args: JSONObject): JSONObject {
        val started = System.currentTimeMillis()
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        val kg = appContext.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        val screenWasOn = pm.isInteractive
        val lockedBefore = kg.isKeyguardLocked
        val secureLock = kg.isDeviceLocked

        @Suppress("DEPRECATION")
        val wakeLock = pm.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                PowerManager.ACQUIRE_CAUSES_WAKEUP or
                PowerManager.ON_AFTER_RELEASE,
            "MotCham:wake-unlock"
        )
        wakeLock.acquire(15_000)
        try {
            if (!pm.isInteractive || kg.isKeyguardLocked) {
                runCatching {
                    appContext.startActivity(
                        Intent(appContext, WakeActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
            }
            // Chờ màn hình sáng thật (tối đa 2,5 giây), không ngủ cố định.
            val wakeDeadline = System.currentTimeMillis() + 2_500
            while (!pm.isInteractive && System.currentTimeMillis() < wakeDeadline) {
                Thread.sleep(50)
            }
            val screenOn = pm.isInteractive
            val wakeMs = System.currentTimeMillis() - started
            var swipes = 0
            if (screenOn && kg.isKeyguardLocked) {
                // Máy anh khóa vân tay + khuôn mặt (video anh gửi 13/12/2026):
                // bật sáng để khuôn mặt nhận diện, rồi vuốt lên vào trong.
                // Vuốt thường cũng vậy. Kiểm tra thật, còn khóa vuốt lại
                // một lần; vẫn khóa bảo mật thì báo anh, không đoán mã.
                val svc = ControlAccessibilityService.instance
                if (svc != null) {
                    val metrics = appContext.resources.displayMetrics
                    val w = metrics.widthPixels
                    val h = metrics.heightPixels
                    Thread.sleep(450) // WakeActivity tự đóng + màn khóa ổn định
                    repeat(2) {
                        if (!kg.isKeyguardLocked) return@repeat
                        runCatching {
                            svc.swipe(w / 2, (h * 0.82).toInt(), w / 2, (h * 0.28).toInt(), 300)
                        }
                        swipes++
                        val deadline = System.currentTimeMillis() + 900
                        while (kg.isKeyguardLocked &&
                            System.currentTimeMillis() < deadline
                        ) {
                            Thread.sleep(60)
                        }
                    }
                }
            }
            val lockedAfter = kg.isKeyguardLocked
            return JSONObject().apply {
                put("screen_was_on", screenWasOn)
                put("screen_on", screenOn)
                put("locked_before", lockedBefore)
                put("locked_after", lockedAfter)
                put("secure_lock", secureLock)
                put("unlocked", screenOn && !lockedAfter)
                put("swipes", swipes)
                put("wake_ms", wakeMs)
                put("total_ms", System.currentTimeMillis() - started)
                if (secureLock && lockedAfter) {
                    put(
                        "note",
                        "Máy đòi mã khóa/vân tay bắt buộc, không đoán mã — " +
                            "cần anh mở khóa một lần"
                    )
                }
            }
        } finally {
            runCatching { if (wakeLock.isHeld) wakeLock.release() }
        }
    }

    /**
     * Mở khóa trọn chuỗi trong MỘT lệnh tại chỗ (2.7, mục tiêu <5 giây):
     * bật sáng tắt đen → chờ khuôn mặt nhận → vuốt lên → còn khóa thì
     * tự vẽ hình anh đã dạy trong app (PatternVault/Keystore) lên lưới
     * khóa thật. Đo ms từng pha trả về để báo số thật. Hình không bao
     * giờ rời máy/không vào kết quả; vẽ sai chỉ vẽ MỘT lần (tránh đếm
     * lần sai làm máy khóa chờ), vẫn khóa thì báo rõ.
     * args.face_wait_ms: chờ khuôn mặt trước vuốt (mặc định 700).
     */
    private fun wakeUnlockFull(args: JSONObject): JSONObject {
        val started = System.currentTimeMillis()
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        val kg = appContext.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        val screenWasOn = pm.isInteractive
        val lockedBefore = kg.isKeyguardLocked
        val patternTaught = PatternVault.hasPattern(appContext)
        var wakeMs = 0L
        var faceWaitMs = 0L
        var swipeMs = 0L
        var patternWaitMs = 0L
        var patternDrawMs = 0L
        var unlockWaitMs = 0L
        var swipes = 0
        var patternDrawn = false
        var patternViewFound = false
        var method = "failed"
        var note: String? = null

        @Suppress("DEPRECATION")
        val wakeLock = pm.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                PowerManager.ACQUIRE_CAUSES_WAKEUP or
                PowerManager.ON_AFTER_RELEASE,
            "MotCham:wake-unlock-full"
        )
        wakeLock.acquire(20_000)
        try {
            // Pha 1: bật sáng màn hình tắt đen.
            val wakeStart = System.currentTimeMillis()
            if (!pm.isInteractive || kg.isKeyguardLocked) {
                runCatching {
                    appContext.startActivity(
                        Intent(appContext, WakeActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
            }
            val wakeDeadline = System.currentTimeMillis() + 2_500
            while (!pm.isInteractive && System.currentTimeMillis() < wakeDeadline) {
                Thread.sleep(40)
            }
            // WakeActivity tự đóng sau 400ms; chờ nó đóng + màn khóa ổn
            // định trước khi vuốt, tính vào pha bật sáng.
            if (kg.isKeyguardLocked) Thread.sleep(450)
            wakeMs = System.currentTimeMillis() - wakeStart
            val screenOn = pm.isInteractive

            if (!screenOn) {
                note = "Chưa bật sáng được màn hình"
            } else if (!kg.isKeyguardLocked) {
                method = "already_unlocked"
            } else {
                val svc = ControlAccessibilityService.instance
                if (svc == null) {
                    note = "Trợ năng đang tắt, chưa vuốt/vẽ hình được — " +
                        "anh bật lại Trợ năng trong app Một Chạm"
                } else {
                    val metrics = appContext.resources.displayMetrics
                    val w = metrics.widthPixels
                    val h = metrics.heightPixels

                    // Pha 2: chờ khuôn mặt nhận diện trên màn hình khóa.
                    // Nhận rồi vẫn cần vuốt lên mới vào trong (máy anh),
                    // nên chờ có hạn rồi vuốt, không chờ mở khóa tự động.
                    val faceStart = System.currentTimeMillis()
                    val faceWait = args.optLong("face_wait_ms", 700)
                        .coerceIn(0, 2_500)
                    val faceDeadline = faceStart + faceWait
                    while (kg.isKeyguardLocked &&
                        System.currentTimeMillis() < faceDeadline
                    ) {
                        Thread.sleep(50)
                    }
                    faceWaitMs = System.currentTimeMillis() - faceStart

                    // Pha 3: vuốt lên. Khuôn mặt đã nhận thì vào thẳng;
                    // chưa nhận thì lưới hình hiện lên sau vuốt này.
                    if (kg.isKeyguardLocked) {
                        val swipeStart = System.currentTimeMillis()
                        runCatching {
                            svc.swipe(
                                w / 2, (h * 0.82).toInt(),
                                w / 2, (h * 0.28).toInt(), 300
                            )
                        }
                        swipes++
                        val swipeDeadline = System.currentTimeMillis() + 900
                        while (kg.isKeyguardLocked &&
                            System.currentTimeMillis() < swipeDeadline &&
                            svc.findLockPatternBounds() == null
                        ) {
                            Thread.sleep(60)
                        }
                        swipeMs = System.currentTimeMillis() - swipeStart
                    }

                    if (!kg.isKeyguardLocked) {
                        method = "face_or_swipe"
                    } else if (!patternTaught) {
                        note = "Khuôn mặt chưa nhận và anh chưa dạy hình " +
                            "trong app Một Chạm (nút Dạy hình mở khóa) — " +
                            "dạy một lần là Muse tự vẽ được"
                    } else {
                        // Pha 4: chờ lưới hình khóa hiện thật.
                        val patternWaitStart = System.currentTimeMillis()
                        var bounds = svc.findLockPatternBounds()
                        val patternDeadline = System.currentTimeMillis() + 1_500
                        while (bounds == null && kg.isKeyguardLocked &&
                            System.currentTimeMillis() < patternDeadline
                        ) {
                            Thread.sleep(60)
                            bounds = svc.findLockPatternBounds()
                        }
                        patternWaitMs =
                            System.currentTimeMillis() - patternWaitStart
                        patternViewFound = bounds != null

                        val cells = PatternVault.loadPattern(appContext)
                        if (bounds == null) {
                            note = "Chưa thấy lưới hình khóa trên màn hình " +
                                "để vẽ — máy có thể đang đòi vân tay/mã " +
                                "khóa bắt buộc, cần anh mở một lần"
                        } else if (cells == null) {
                            note = "Hình đã dạy không đọc được từ kho " +
                                "Keystore — anh dạy lại hình trong app " +
                                "Một Chạm giúp em"
                        } else {
                            // Pha 5: vẽ hình đã học tại chỗ, MỘT lần duy
                            // nhất (vẽ sai nhiều lần máy sẽ khóa chờ).
                            val drawStart = System.currentTimeMillis()
                            val cellW = bounds.width() / 3f
                            val cellH = bounds.height() / 3f
                            val points = cells.map { cell ->
                                (bounds.left + cellW * (cell % 3) + cellW / 2f)
                                    .toInt() to
                                    (bounds.top + cellH * (cell / 3) + cellH / 2f)
                                        .toInt()
                            }
                            val drawDuration =
                                ((cells.size - 1) * 170L).coerceIn(650, 1_500)
                            patternDrawn = runCatching {
                                svc.gesturePath(points, drawDuration)
                                true
                            }.getOrDefault(false)
                            patternDrawMs =
                                System.currentTimeMillis() - drawStart

                            // Pha 6: chờ máy mở thật.
                            val unlockStart = System.currentTimeMillis()
                            val unlockDeadline = unlockStart + 1_500
                            while (kg.isKeyguardLocked &&
                                System.currentTimeMillis() < unlockDeadline
                            ) {
                                Thread.sleep(50)
                            }
                            unlockWaitMs =
                                System.currentTimeMillis() - unlockStart
                            if (!kg.isKeyguardLocked) {
                                method = "pattern"
                            } else {
                                note = "Đã vẽ hình đã dạy một lần mà máy " +
                                    "vẫn khóa — hình có thể đã đổi, anh " +
                                    "dạy lại trong app Một Chạm hoặc mở " +
                                    "máy một lần giúp em (không vẽ lại " +
                                    "tránh máy khóa chờ)"
                            }
                        }
                    }
                }
            }

            val lockedAfter = kg.isKeyguardLocked
            return JSONObject().apply {
                put("screen_was_on", screenWasOn)
                put("screen_on", pm.isInteractive)
                put("locked_before", lockedBefore)
                put("locked_after", lockedAfter)
                put("secure_lock", kg.isDeviceLocked)
                put("unlocked", pm.isInteractive && !lockedAfter)
                put("method", if (lockedAfter) "failed" else method)
                put("pattern_taught", patternTaught)
                put("pattern_view_found", patternViewFound)
                put("pattern_drawn", patternDrawn)
                put("swipes", swipes)
                put("wake_ms", wakeMs)
                put("face_wait_ms", faceWaitMs)
                put("swipe_ms", swipeMs)
                put("pattern_wait_ms", patternWaitMs)
                put("pattern_draw_ms", patternDrawMs)
                put("unlock_wait_ms", unlockWaitMs)
                put("total_ms", System.currentTimeMillis() - started)
                note?.let { put("note", it) }
            }
        } finally {
            runCatching { if (wakeLock.isHeld) wakeLock.release() }
        }
    }

    /**
     * Trạng thái/tắt/bật Trợ năng qua relay (test thật + Muse tự chuyển
     * chế độ ngân hàng khi anh dặn). Tắt luôn được; bật một chạm chỉ khi
     * đã cấp WRITE_SECURE_SETTINGS qua ADB, chưa cấp thì báo rõ để anh
     * bấm nút Bật Trợ năng trong app. Relay vẫn sống khi Trợ năng tắt.
     */
    private fun accessibilityCommand(args: JSONObject): JSONObject {
        val action = args.optString("action", "status").lowercase()
        val result = when (action) {
            "status" -> "status"
            "off", "disable" -> when (AccessibilityToggle.disable(appContext)) {
                AccessibilityToggle.Result.DONE -> "disabled"
                else -> throw CommandException(
                    "Chưa tắt được Trợ năng từ xa",
                    "Anh mở app Một Chạm bấm Tắt Trợ năng, hoặc gạt tắt trong Cài đặt → Trợ năng"
                )
            }
            "on", "enable" -> when (AccessibilityToggle.enable(appContext)) {
                AccessibilityToggle.Result.DONE -> "enabled"
                else -> throw CommandException(
                    "Chưa bật được Trợ năng từ xa (chưa cấp WRITE_SECURE_SETTINGS)",
                    "Anh mở app Một Chạm bấm Bật Trợ năng rồi gạt bật; muốn bật một chạm " +
                        "hai chiều thì cấp quyền một lần qua ADB theo ghi chú 1.2"
                )
            }
            else -> throw CommandException(
                "action \"$action\" không hợp lệ",
                "Dùng một trong: status, off, on"
            )
        }
        // disableSelf/bật qua cài đặt bất đồng bộ: chờ trạng thái thật đổi
        // (tối đa 3 giây) rồi mới báo, không báo xong trước khi thật xong.
        if (result == "disabled" || result == "enabled") {
            val wantRunning = result == "enabled"
            val deadline = System.currentTimeMillis() + 3_000
            while (System.currentTimeMillis() < deadline) {
                val settled = if (wantRunning) {
                    ControlAccessibilityService.isRunning()
                } else {
                    !ControlAccessibilityService.isRunning() &&
                        !AccessibilityToggle.isEnabledInSettings(appContext)
                }
                if (settled) break
                Thread.sleep(150)
            }
        }
        return JSONObject().apply {
            put("action", action)
            put("result", result)
            put("accessibility_status", AccessibilityToggle.statusJson(appContext))
        }
    }

    // ---------- Mở app / mở link ----------

    private fun openApp(args: JSONObject): JSONObject {
        val pm = appContext.packageManager
        val pkg = args.optString("package", "").trim()
        val query = args.optString("query", "").trim()

        val targetPackage: String
        val label: String
        if (pkg.isNotEmpty()) {
            targetPackage = pkg
            label = runCatching {
                pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
            }.getOrDefault(pkg)
        } else if (query.isNotEmpty()) {
            val found = findLauncherApp(pm, query) ?: throw CommandException(
                "Không tìm thấy app tên chứa \"$query\"",
                "Kiểm tra tên app trên màn hình chính, hoặc gửi open_app bằng package"
            )
            targetPackage = found.first
            label = found.second
        } else {
            throw CommandException(
                "open_app thiếu package hoặc query",
                "Gửi {package:\"com.android.chrome\"} hoặc {query:\"Chrome\"}"
            )
        }

        val intent = pm.getLaunchIntentForPackage(targetPackage)
            ?: throw CommandException(
                "App $targetPackage không có màn hình mở (hoặc chưa cài)",
                "Kiểm tra package, hoặc open_app theo query tên app"
            )
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        appContext.startActivity(intent)
        val waitMs = args.optLong("wait_ms", 0)
        val foreground = if (waitMs > 0) {
            runCatching {
                service().waitPackage(targetPackage, waitMs)
                true
            }.getOrDefault(false)
        } else false
        return JSONObject().apply {
            put("package", targetPackage)
            put("label", label)
            if (waitMs > 0) put("foreground", foreground)
        }
    }

    /** Tìm app theo tên hiển thị: khớp đúng > bắt đầu bằng > chứa. */
    private fun findLauncherApp(pm: PackageManager, query: String): Pair<String, String>? {
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(launcherIntent, 0)
        val q = query.lowercase()
        var best: Pair<String, String>? = null
        var bestScore = -1
        for (info in apps) {
            val label = info.loadLabel(pm).toString()
            val lower = label.lowercase()
            val score = when {
                lower == q -> 100
                lower.startsWith(q) -> 70
                lower.contains(q) -> 50
                info.activityInfo.packageName.lowercase().contains(q) -> 30
                else -> -1
            }
            if (score > bestScore) {
                bestScore = score
                best = info.activityInfo.packageName to label
            }
        }
        return if (bestScore >= 0) best else null
    }

    /**
     * Mở thẳng trang Cài đặt ứng dụng của một package
     * (ACTION_APPLICATION_DETAILS_SETTINGS) — để tự cấp quyền trong một
     * sequence: open_app_settings -> if_text/tap_text theo nhãn quyền.
     * wait_ms>0: chờ Cài đặt (com.android.settings / com.miui.*) lên
     * foreground rồi mới trả, result.foreground cho biết có lên kịp không.
     */
    private fun openAppSettings(args: JSONObject): JSONObject {
        val pkg = args.requireString("package").trim()
        if (pkg.isEmpty()) throw CommandException(
            "open_app_settings thiếu package",
            "Gửi {package:\"vn.motcham.dieukhien\"}"
        )
        val pm = appContext.packageManager
        val label = try {
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (e: PackageManager.NameNotFoundException) {
            throw CommandException(
                "App $pkg chưa cài, không mở được trang cài đặt",
                "Kiểm tra package; check_permission cho biết installed true/false"
            )
        }
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:$pkg")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            appContext.startActivity(intent)
        } catch (e: Exception) {
            throw CommandException(
                "Không mở được trang cài đặt của $pkg: ${e.message}",
                "Thử open_app com.android.settings rồi tự tìm app"
            )
        }
        val waitMs = args.optLong("wait_ms", 0)
        var foregroundPackage: String? = null
        if (waitMs > 0) {
            foregroundPackage = runCatching {
                service().waitForegroundPackage(waitMs) { current ->
                    current == "com.android.settings" || current.startsWith("com.miui.")
                }
            }.getOrNull()
        }
        return JSONObject().apply {
            put("package", pkg)
            put("label", label)
            if (waitMs > 0) {
                put("foreground", foregroundPackage != null)
                put("foreground_package", foregroundPackage ?: JSONObject.NULL)
            }
        }
    }

    /**
     * Đọc trạng thái quyền thật từ PackageManager, không cần Trợ năng
     * (chạy cả khi đang chế độ ngân hàng). permission nhận dạng đầy đủ
     * android.permission.CAMERA hoặc tên ngắn CAMERA / POST_NOTIFICATIONS /
     * READ_MEDIA_IMAGES... Package chưa cài: granted=false, installed=false
     * (không ném lỗi, để sequence tự rẽ nhánh/xử lý tiếp).
     */
    private fun checkPermission(args: JSONObject): JSONObject {
        val pkg = args.requireString("package").trim()
        val rawPermission = args.requireString("permission").trim()
        if (pkg.isEmpty() || rawPermission.isEmpty()) throw CommandException(
            "check_permission thiếu package hoặc permission",
            "Gửi {package:\"vn.motcham.dieukhien\", permission:\"POST_NOTIFICATIONS\"}"
        )
        val permission = if (rawPermission.contains('.')) rawPermission
            else "android.permission." + rawPermission.uppercase()
        val pm = appContext.packageManager
        var installed = true
        var requested = false
        try {
            val info = pm.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS)
            requested = info.requestedPermissions?.contains(permission) == true
        } catch (e: PackageManager.NameNotFoundException) {
            installed = false
        }
        val granted = installed &&
            pm.checkPermission(permission, pkg) == PackageManager.PERMISSION_GRANTED
        return JSONObject().apply {
            put("package", pkg)
            put("permission", permission)
            put("granted", granted)
            put("installed", installed)
            put("requested", requested)
        }
    }

    private fun openUrl(args: JSONObject): JSONObject {
        var url = args.requireString("url").trim()
        // Deep link (fb://, shopeevn://, https://...) nhảy thẳng màn đích (học adb-claw);
        // thiếu scheme thì coi là web.
        if (!url.contains("://")) url = "https://$url"
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            // Ép mở bằng app cụ thể nếu máy chủ chỉ định (vd Chrome).
            args.optString("package", "").trim().takeIf { it.isNotEmpty() }?.let { setPackage(it) }
        }
        try {
            appContext.startActivity(intent)
        } catch (e: Exception) {
            throw CommandException(
                "Không mở được link: ${e.message}",
                "Kiểm tra link/deep link có đúng không, app đích đã cài chưa; bỏ package để mở mặc định"
            )
        }
        return JSONObject().put("url", url)
    }

    // ---------- Tiện ích ----------

    private fun service(): ControlAccessibilityService =
        ControlAccessibilityService.instance ?: throw CommandException(
            "Trợ năng Một Chạm đang tắt (chế độ ngân hàng?)",
            "Anh mở app Một Chạm → bấm Bật Trợ năng, rồi thử lại. " +
                "Relay vẫn sống, ping/accessibility status vẫn kiểm tra được"
        )

    private fun JSONObject.requireString(name: String): String {
        val value = optString(name, "")
        if (!has(name)) throw CommandException(
            "Thiếu tham số \"$name\"",
            "Bổ sung args.$name rồi gửi lại"
        )
        return value
    }

    private fun JSONObject.requireInt(name: String): Int {
        if (!has(name)) throw CommandException(
            "Thiếu tham số \"$name\"",
            "Bổ sung args.$name rồi gửi lại"
        )
        return optInt(name)
    }

    /** Tên lệnh dễ hiểu hiện trong chỉ báo mở rộng (không lộ nội dung gõ). */

    // 6.22: Tùy chọn nhà phát triển ghi thẳng Settings.Global bằng
    // WRITE_SECURE_SETTINGS đã cấp (cùng cơ chế adb_wifi_enabled),
    // không qua giao diện HyperOS vẽ hình mở khóa. Anh không thao tác.
    private fun devOptions(args: JSONObject): JSONObject {
        val action = args.optString("action", "status").lowercase()
        val cr = appContext.contentResolver
        fun read(key: String) = Settings.Global.getInt(cr, key, 0)
        val before = read("development_settings_enabled")
        var wrote: Boolean? = null
        if (action in setOf("on", "off")) {
            val v = if (action == "on") 1 else 0
            wrote = runCatching {
                Settings.Global.putInt(cr, "development_settings_enabled", v)
            }.getOrDefault(false)
            // Bật nhà phát triển thì giữ luôn cờ gỡ lỗi USB/Wi-Fi khả dụng.
            if (action == "on") runCatching {
                Settings.Global.putInt(cr, "adb_enabled", 1)
            }
            Thread.sleep(400)
        } else if (action != "status") {
            throw CommandException("action \"$action\" không hợp lệ",
                "Dùng một trong: on, off, status")
        }
        return JSONObject().apply {
            put("action", action)
            put("before", before)
            wrote?.let { put("wrote", it) }
            put("development_settings_enabled",
                read("development_settings_enabled"))
            put("adb_enabled", read("adb_enabled"))
            put("adb_wifi_enabled", read("adb_wifi_enabled"))
            put("write_secure_settings", appContext.checkSelfPermission(
                "android.permission.WRITE_SECURE_SETTINGS") ==
                PackageManager.PERMISSION_GRANTED)
        }
    }

    private fun commandLabel(cmd: String, args: JSONObject): String = when (cmd) {
        "announce" -> "Khai kế hoạch"
        "pause_control" -> "Tạm dừng/Tiếp tục"
        "wake_unlock" -> "Bật sáng màn hình, mở khóa"
        "wake_unlock_full" -> "Bật sáng, chờ khuôn mặt, mở khóa"
        "pattern_status" -> "Kiểm tra hình mở khóa đã dạy"
        "update_app" -> "Cập nhật Một Chạm bản mới"
        "permissions_status" -> "Kiểm tra quyền của Một Chạm"
        "open_app" -> "Mở app ${args.optString("query").ifBlank { args.optString("package") }}"
        "open_app_settings" -> "Mở cài đặt app ${args.optString("package")}"
        "check_permission" -> "Kiểm tra quyền ${args.optString("permission")}"
        "if_text" -> "Rẽ nhánh theo chữ \"${args.optString("text").take(30)}\""
        "open_url" -> "Mở link"
        "tap_text" -> "Bấm \"${args.optString("text").take(30)}\""
        "tap_index", "tap_xy" -> "Bấm màn hình"
        "long_press" -> "Nhấn giữ"
        "gesture_path" -> "Vẽ hình trên màn hình"
        "gesture_multi" -> "Chạm đa điểm"
        "swipe" -> "Vuốt màn hình"
        "scroll_until" -> "Cuộn tìm \"${args.optString("text").take(30)}\""
        "input_text" -> "Gõ chữ"
        "read_screen" -> "Đọc màn hình"
        "screenshot" -> "Chụp màn hình"
        "key" -> "Bấm phím ${args.optString("name")}"
        "wait_package" -> "Chờ app mở"
        "wait_text" -> "Chờ chữ \"${args.optString("text").take(30)}\""
        "sequence" -> "Chuỗi thao tác"
        "bg_install_apk" -> "Cài app thẳng ẩn qua helper shell"
        "bg_open_app" -> "Mở app trên màn hình ảo ${args.optString("package")}"
        "bg_tap" -> "Bấm trên màn hình ảo"
        "bg_sequence" -> "Chuỗi ${args.optJSONArray("steps")?.length() ?: 0} bước trên màn hình ảo"
        "bg_read_screen" -> "Đọc màn hình ảo"
        "bg_screenshot" -> "Chụp màn hình ảo"
        "bg_release" -> "Đóng màn hình ảo"
        "bg_status" -> "Kiểm tra màn hình ảo"
        "bg_bootstrap" -> "Dựng đường màn hình ảo"
        "tcp_forward_start" -> "Mở đường ADB qua Một Chạm"
        "tcp_forward_stop" -> "Đóng đường ADB, tắt gỡ lỗi"
        "wait_for" -> "Chờ điều kiện màn hình"
        "read_screen_diff" -> "Đọc phần màn hình vừa đổi"
        "sequence_fast" -> "Chuỗi thao tác nhanh"
        "job_submit" -> "Giao việc nền ${args.optString("type")}"
        "job_cancel" -> "Hủy việc nền"
        "job_resume" -> "Chạy tiếp việc nền"
        "outbox_ack" -> "Xác nhận kết quả việc nền"
        "live_start" -> "Mở xem trực tiếp"
        "live_stop" -> "Tắt xem trực tiếp"
        "live_status" -> "Kiểm tra xem trực tiếp"
        else -> cmd
    }

    companion object {
        /**
         * Mọi lệnh ghi đều qua cổng màn nhạy cảm (sequence chặn theo từng
         * bước). Lệnh chỉ đọc ping/read_screen/screenshot/wait_text không
         * nằm trong tập này nên vẫn qua để quan sát màn nhạy cảm.
         */
        private val WRITE_COMMANDS = setOf(
            "open_app", "open_app_settings", "open_url", "tap_text", "tap_index",
            "tap_xy", "long_press", "gesture_path", "gesture_multi", "swipe",
            "scroll_until", "input_text", "key"
        )

        /**
         * Lệnh vẫn qua khi tạm dừng: chỉ đọc/trạng thái/khai kế hoạch,
         * không chạm màn hình. Mọi lệnh còn lại (tap/swipe/gõ/mở app/
         * sequence/wake/update...) bị giữ với cờ paused.
         */
        private val PAUSE_EXEMPT_COMMANDS = setOf(
            "ping", "permissions_status", "announce", "pattern_status",
            "pause_control", "check_permission", "read_screen",
            "screenshot", "wait_text", "wait_package", "update_app"
        )

        /** if_text lồng nhau tối đa 2 cấp (if_text trong then/else của if_text). */
        private const val MAX_IF_DEPTH = 2

        // Lệnh chỉ đọc mốc ẩn được qua khi anh Tạm dừng (quan sát việc
        // nền), tách khỏi PAUSE_EXEMPT_COMMANDS baseline để verifier
        // đối chiếu được phần nới có chủ đích này. Lệnh ghi bg_open_app/
        // bg_tap/bg_release KHÔNG ở đây: pause giữ nguyên.
        private val BG_READ_ONLY_COMMANDS = setOf(
            "bg_status", "bg_read_screen", "bg_screenshot"
        )
        private val FAST_READ_ONLY_COMMANDS = setOf(
            "wait_for", "read_screen_diff"
        )
        private val JOB_READ_ONLY_COMMANDS = setOf(
            "job_status", "job_list", "outbox_status", "outbox_peek"
        )
        private val JOB_COMMANDS = setOf(
            "job_submit", "job_status", "job_cancel", "job_list",
            "job_resume", "outbox_status", "outbox_peek", "outbox_ack"
        )
        private val JOB_TYPES = setOf(
            "sequence", "sequence_fast", "bgdisplay", "tcpforward", "command"
        )
        /** Lệnh không bao giờ chạy qua job bền (cài đè/mở khóa/gỡ lỗi...). */
        private val JOB_FORBIDDEN_COMMANDS = setOf(
            "update_app", "wake_unlock", "wake_unlock_full", "accessibility",
            "tcp_forward_start", "bg_bootstrap", "job_submit", "job_cancel",
            "pause_control", "announce"
        )
        private val BANKING_PACKAGE_MARKERS = listOf(
            "bank", "vietcombank", "techcombank", "mbbank", "vpbank",
            "bidv", "vietinbank", "tpbank", "sacombank", "agribank",
            "hdbank", "seabank", "eximbank", "ocb", "vib", "msb", "shb",
            "acb.com", "woori", "shinhan", "hsbc", "standardchartered"
        )
    }
}
