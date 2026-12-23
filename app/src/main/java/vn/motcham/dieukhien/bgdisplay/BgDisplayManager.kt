package vn.motcham.dieukhien.bgdisplay

import android.content.Context
import android.media.AudioManager
import android.util.Log
import android.view.Surface
import org.json.JSONArray
import org.json.JSONObject
import vn.motcham.dieukhien.fastlane.EventSource
import vn.motcham.dieukhien.fastlane.ScreenProbe
import vn.motcham.dieukhien.fastlane.WaitCondition
import vn.motcham.dieukhien.fastlane.WaitEngine
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * API công khai phía app cho màn hình ảo nền. Coordinator nối vào
 * CommandExecutor bằng đúng một điểm:
 *
 *   private val bg = BgDisplayManager(
 *       appContext,
 *       launcher = <BgShellLauncher của coordinator>,
 *       accessibility = BgAccessibilityAdapter { ControlAccessibilityService.instance }
 *   )
 *   // trong runCommand:
 *   in BgCommands.ALL -> try { bg.handleCommand(cmd, args) }
 *       catch (e: BgException) { throw CommandException(e.message, e.suggestion) }
 *
 * Và thêm BgCommands.ALL vào danh sách lệnh hợp lệ + PAUSE_EXEMPT cho
 * BgCommands.READ_ONLY nếu muốn đọc nền cả khi tạm dừng.
 *
 * Một phiên tại một thời điểm: một helper, một display. Mọi thao tác
 * nối tiếp qua một khóa để seq/deadline không chồng nhau; status không
 * chặn và không bao giờ ném lỗi.
 */
class BgDisplayManager(
    context: Context,
    private val launcher: BgShellLauncher,
    private val accessibility: BgAccessibilityPort?,
    private val transportMode: String = TRANSPORT_STDIO,
    private val handoffAuthority: String = BgHandoffProvider.AUTHORITY,
    private val allowNonShellHelper: Boolean = false,
    /** Nguon su kien Tro nang de cho cua so/dieu kien kieu Mika,
     * khong poll mu. Coordinator noi service.eventSource. */
    private val eventSourceProvider: () -> EventSource? = { null }
) {
    private val appContext = context.applicationContext
    private val opLock = Object()
    private val seqCounter = AtomicLong(0)

    @Volatile private var transport: BgHelperTransport? = null
    @Volatile private var secret: ByteArray? = null
    @Volatile private var hello: JSONObject? = null
    @Volatile private var displayId: Int = -1
    @Volatile private var displayWidth: Int = 0
    @Volatile private var displayHeight: Int = 0
    @Volatile private var trustLevel: String? = null
    @Volatile private var currentPackage: String? = null
    @Volatile private var lastError: String? = null
    @Volatile private var lastHelperStatus: JSONObject? = null
    @Volatile private var lastPingOkAtMs: Long = 0
    @Volatile private var consecutivePingFailures: Int = 0

    private var heartbeatExecutor: ScheduledExecutorService? = null

    /** Điểm vào duy nhất cho coordinator: cmd là một trong [BgCommands.ALL]. */
    fun handleCommand(cmd: String, args: JSONObject): JSONObject = when (cmd) {
        BgCommands.STATUS -> status(args.optBoolean("ping", true))
        BgCommands.OPEN_APP -> openApp(args)
        BgCommands.READ_SCREEN -> readScreen(args)
        BgCommands.TAP -> tap(args)
        BgCommands.SCREENSHOT -> screenshot(args)
        BgCommands.RELEASE -> release(args)
        BgCommands.SEQUENCE -> sequence(args, { false }, {})
        BgCommands.KEY -> key(args)
        BgCommands.INSTALL_APK -> installApk(args)
        BgCommands.LOGCAT -> logcat(args)
        BgCommands.SHELL -> shell(args)
        else -> throw BgException(
            "UNKNOWN_BG_COMMAND", "Lệnh nền \"$cmd\" không hỗ trợ",
            "Lệnh hợp lệ: ${BgCommands.ALL.joinToString(", ")}"
        )
    }

    // ---------- bg_status ----------

    /**
     * Trạng thái đầy đủ, không ném lỗi. ping=true (mặc định) hỏi helper
     * thật nếu kênh còn sống; health suy từ ping gần nhất + heartbeat.
     */
    fun status(ping: Boolean = true): JSONObject {
        val timer = StageTimer(BgCommands.STATUS)
        var helperStatus: JSONObject? = null
        var pingError: String? = null
        val t = transport
        if (ping && t != null && t.isAlive()) {
            try {
                synchronized(opLock) {
                    helperStatus = requestLocked("status", JSONObject(), 3_000)
                }
                lastHelperStatus = helperStatus
                lastPingOkAtMs = System.currentTimeMillis()
                consecutivePingFailures = 0
                syncDisplayState(helperStatus)
            } catch (e: Exception) {
                pingError = "${(e as? BgException)?.errorCode ?: e.javaClass.simpleName}: ${e.message}"
                consecutivePingFailures++
            }
        }
        timer.mark("ping_helper")
        val now = System.currentTimeMillis()
        return JSONObject().apply {
            put("launcher", launcher.launcherName)
            put("transport_mode", transportMode)
            put("transport", t?.transportName ?: JSONObject.NULL)
            put("helper_alive", t?.isAlive() == true)
            put("hello", hello ?: JSONObject.NULL)
            put("display_id", displayId)
            put("display_width", displayWidth)
            put("display_height", displayHeight)
            put("trust_level", trustLevel ?: JSONObject.NULL)
            put("degraded", trustLevel != null &&
                trustLevel != BgDisplayFlags.Level.FULL_TRUSTED.name)
            put("current_package", currentPackage ?: JSONObject.NULL)
            put("accessibility_available", accessibility?.isAvailable() == true)
            put("main_display_package",
                accessibility?.mainDisplayPackage() ?: JSONObject.NULL)
            put("health", when {
                t == null -> "no_helper"
                !t.isAlive() -> "helper_dead"
                consecutivePingFailures >= 3 -> "helper_unresponsive"
                displayId > 0 -> "ready"
                else -> "helper_idle"
            })
            put("last_ping_ok_age_ms",
                if (lastPingOkAtMs > 0) now - lastPingOkAtMs else JSONObject.NULL)
            put("consecutive_ping_failures", consecutivePingFailures)
            put("helper", helperStatus ?: lastHelperStatus ?: JSONObject.NULL)
            if (pingError != null) put("ping_error", pingError)
            put("last_error", lastError ?: JSONObject.NULL)
            put("commands", BgCommands.schemaJson())
            putTiming(timer)
        }
    }

    // ---------- bg_open_app ----------

    fun openApp(args: JSONObject): JSONObject {
        val timer = StageTimer(BgCommands.OPEN_APP)
        val pkg = args.optString("package", "").trim()
        if (pkg.isEmpty()) throw BgException(
            "PACKAGE_REQUIRED", "bg_open_app thiếu package",
            "Gửi {package:\"com.example.app\"}"
        )
        val deadlineMs = args.optLong("deadline_ms", 15_000).coerceIn(3_000, 60_000)
        val mainBefore = accessibility?.mainDisplayPackage()
        synchronized(opLock) {
            ensureHelperLocked(timer, deadlineMs)
            // Tạo display trước (nếu chưa) để báo trust_level riêng, rồi mở app.
            if (displayId <= 0) {
                val created = requestLocked(
                    "create_display", BgDisplayConfig.fromJson(args).toJson(),
                    (deadlineMs - timer.totalMs()).coerceAtLeast(3_000)
                )
                syncDisplayState(JSONObject().put("display", created))
                timer.mark("create_display")
            }
            val openArgs = JSONObject(args.toString()).apply {
                put("wait_task_ms", args.optLong("wait_task_ms", 4_000))
            }
            val result = requestLocked(
                "open_app", openArgs,
                (deadlineMs - timer.totalMs()).coerceAtLeast(3_000)
            )
            timer.mark("helper_open_app")
            currentPackage = pkg
            result.optInt("display_id", -1).takeIf { it > 0 }?.let { displayId = it }

            // Chờ cửa sổ Trợ năng trên display nền: bằng chứng đọc/chạm được,
            // không chỉ task tồn tại.
            val waitWindowMs = args.optLong("wait_window_ms", 6_000).coerceIn(0, 20_000)
            // 6.16: cho cua so bang SU KIEN Tro nang danh thuc, poll
            // 250ms chi la luoi an toan (cu: poll mu 120ms).
            var windowSeen = accessibility?.hasWindowOnDisplay(displayId, pkg) == true
            if (!windowSeen && waitWindowMs > 0) {
                val latchRef = java.util.concurrent.atomic.AtomicReference(
                    java.util.concurrent.CountDownLatch(1))
                val sub = runCatching {
                    eventSourceProvider()?.subscribe { latchRef.get().countDown() }
                }.getOrNull()
                try {
                    val waitDeadline = System.currentTimeMillis() + waitWindowMs
                    while (!windowSeen && System.currentTimeMillis() < waitDeadline) {
                        val remain = waitDeadline - System.currentTimeMillis()
                        latchRef.get().await(
                            minOf(remain, 250L),
                            java.util.concurrent.TimeUnit.MILLISECONDS)
                        latchRef.set(java.util.concurrent.CountDownLatch(1))
                        windowSeen =
                            accessibility?.hasWindowOnDisplay(displayId, pkg) == true
                    }
                } finally {
                    runCatching { sub?.close() }
                }
            }
            timer.mark("wait_window")
            val mainAfter = accessibility?.mainDisplayPackage()
            return result.apply {
                put("window_seen", windowSeen)
                put("accessibility_available", accessibility?.isAvailable() == true)
                if (!windowSeen) put(
                    "window_warning",
                    "Chưa thấy cửa sổ Trợ năng của $pkg trên display nền — app mở chậm, " +
                        "Trợ năng tắt, hoặc ROM không báo cửa sổ display phụ; " +
                        "bg_screenshot để nhìn khung hình"
                )
                put("main_package_before", mainBefore ?: JSONObject.NULL)
                put("main_package_after", mainAfter ?: JSONObject.NULL)
                put("main_unchanged_by_a11y",
                    if (mainBefore != null && mainAfter != null) {
                        mainBefore == mainAfter
                    } else JSONObject.NULL)
                putTiming(timer)
            }
        }
    }

    /** 6.24: helper shell pm install thang, khong hop thoai/man chinh. */
    fun installApk(args: JSONObject): JSONObject {
        val timer = StageTimer(BgCommands.INSTALL_APK)
        synchronized(opLock) {
            ensureHelperLocked(timer, 60_000)
            timer.mark("ensure_helper")
            val result = requestLocked("install_apk", args, 180_000)
            timer.mark("pm_install")
            return result.apply { putTiming(timer) }
        }
    }

    fun logcat(args: JSONObject): JSONObject {
        val timer = StageTimer(BgCommands.LOGCAT)
        synchronized(opLock) {
            ensureHelperLocked(timer, 60_000)
            val result = requestLocked("logcat", args, 60_000)
            timer.mark("logcat")
            return result.apply { putTiming(timer) }
        }
    }

    fun shell(args: JSONObject): JSONObject {
        val timer = StageTimer(BgCommands.SHELL)
        synchronized(opLock) {
            ensureHelperLocked(timer, 60_000)
            timer.mark("ensure_helper")
            val result = requestLocked("shell", args, 60_000)
            timer.mark("shell")
            return result.apply { putTiming(timer) }
        }
    }

    // ---------- bg_read_screen / bg_tap ----------

    fun readScreen(args: JSONObject): JSONObject {
        val timer = StageTimer(BgCommands.READ_SCREEN)
        val port = requireAccessibility()
        val id = requireDisplay()
        val result = port.readScreen(id, args.optInt("max_nodes", 300))
        timer.mark("read_tree")
        return result.apply {
            put("current_package", currentPackage ?: JSONObject.NULL)
            putTiming(timer)
        }
    }

    fun tap(args: JSONObject): JSONObject {
        val timer = StageTimer(BgCommands.TAP)
        val port = requireAccessibility()
        val id = requireDisplay()
        val durationMs = args.optLong("duration_ms", 60)
        val result = when {
            args.has("index") -> port.tapIndex(id, args.optInt("index"), durationMs)
            args.optString("text", "").isNotEmpty() -> port.tapText(
                id, args.optString("text"), args.optBoolean("exact", false), durationMs
            )
            args.has("x") && args.has("y") -> port.tap(
                id, args.optInt("x"), args.optInt("y"), durationMs,
                displayWidth, displayHeight
            )
            else -> throw BgException(
                "BG_TAP_ARGS",
                "bg_tap cần {x,y} hoặc {text} hoặc {index}",
                "bg_read_screen lấy phần tử rồi bg_tap {index} hoặc {text}"
            )
        }
        timer.mark("dispatch_gesture")
        return result.apply { putTiming(timer) }
    }

    // ---------- bg_screenshot ----------

    fun screenshot(args: JSONObject): JSONObject {
        val timer = StageTimer(BgCommands.SCREENSHOT)
        requireDisplay()
        val deadlineMs = args.optLong("deadline_ms", 8_000).coerceIn(1_000, 30_000)
        synchronized(opLock) {
            ensureHelperLocked(timer, deadlineMs)
            val result = requestLocked("screenshot", args, deadlineMs)
            timer.mark("helper_screenshot")
            return result.apply { putTiming(timer) }
        }
    }

    // ---------- bg_sequence: chuoi tai cho, cay + su kien (6.16) ----------

    /**
     * Duong thao tac chinh tren display nen (anh 10:14 18/12): ca
     * chuoi buoc chay TAI CHO tren dien thoai, doc cay Tro nang +
     * cho su kien kieu Mika, tra cay cuoi + ms tung buoc trong MOT
     * vong relay. Khong chup man hinh, tru khi proof_screenshot=true
     * (anh bang chung). Buoc: wait_text/wait_absent/wait_package/
     * wait_stable/tap_text (tu cho chu xuat hien roi cham)/tap_xy/
     * tap_index/swipe/input_text/read_screen.
     * [shouldStop] = anh Tam dung/Dung; [beforeWrite] = cong ngan
     * hang/nhay cam cua coordinator, goi truoc MOI buoc ghi.
     */
    fun sequence(
        args: JSONObject,
        shouldStop: () -> Boolean,
        beforeWrite: (Int) -> Unit
    ): JSONObject {
        val timer = StageTimer(BgCommands.SEQUENCE)
        val port = requireAccessibility()
        val id = requireDisplay()
        val steps = args.optJSONArray("steps") ?: throw BgException(
            "BG_SEQUENCE_ARGS", "bg_sequence thieu steps",
            "Gui {steps:[{cmd:\"wait_text\",text:\"...\"},{cmd:\"tap_text\",text:\"...\"}]}"
        )
        if (steps.length() == 0 || steps.length() > 50) throw BgException(
            "BG_SEQUENCE_ARGS", "bg_sequence can 1..50 buoc",
            "Chia chuoi dai thanh nhieu bg_sequence"
        )
        val maxDurationMs = args.optLong("max_duration_ms", 30_000)
            .coerceIn(1_000, 120_000)
        val deadline = System.currentTimeMillis() + maxDurationMs
        val probe = object : ScreenProbe {
            override fun hasText(text: String, exact: Boolean): Boolean =
                port.hasText(id, text, exact)
            override fun foregroundPackage(): String? =
                port.packageOnDisplay(id)
            override fun treeHash(): String? = port.treeHash(id)
        }
        val waitEngine = WaitEngine(probe, eventSourceProvider())
        fun remainingMs(): Long =
            (deadline - System.currentTimeMillis()).coerceAtLeast(0)
        fun awaitCond(cond: WaitCondition, timeoutMs: Long, what: String) {
            val budget = minOf(timeoutMs.coerceIn(0, 60_000), remainingMs())
            val r = waitEngine.await(cond, budget) {
                shouldStop() || remainingMs() <= 0
            }
            if (!r.satisfied) throw BgException(
                "BG_WAIT_TIMEOUT",
                "Cho $what khong duoc sau ${r.waitedMs}ms (${r.checks} lan kiem, su kien danh thuc)",
                "bg_read_screen xem chu that tren display nen roi sua buoc cho"
            )
        }
        val results = JSONArray()
        var okAll = true
        var failedStep = -1
        var errorMsg: String? = null
        for (i in 0 until steps.length()) {
            val step = steps.optJSONObject(i) ?: JSONObject()
            val stepCmd = step.optString("cmd", "")
            val stepStart = System.currentTimeMillis()
            val entry = JSONObject().put("i", i).put("cmd", stepCmd)
            try {
                if (shouldStop()) throw BgException(
                    "BG_SEQUENCE_STOPPED",
                    "Anh dang Tam dung/Dung, chuoi dung o buoc $i",
                    "Anh bam Tiep tuc roi gui lai chuoi")
                if (remainingMs() <= 0) throw BgException(
                    "BG_SEQUENCE_DEADLINE",
                    "Chuoi qua tran ${maxDurationMs}ms o buoc $i",
                    "Tang max_duration_ms hoac chia chuoi ngan hon")
                val detail: JSONObject = when (stepCmd) {
                    "wait_text" -> {
                        val text = step.optString("text")
                        awaitCond(
                            WaitCondition.TextPresent(
                                text, step.optBoolean("exact", false)),
                            step.optLong("timeout_ms", 5_000),
                            "chu \"$text\"")
                        JSONObject().put("text", text)
                    }
                    "wait_absent" -> {
                        val text = step.optString("text")
                        awaitCond(
                            WaitCondition.TextAbsent(
                                text, step.optBoolean("exact", false)),
                            step.optLong("timeout_ms", 5_000),
                            "chu \"$text\" bien mat")
                        JSONObject().put("text", text)
                    }
                    "wait_package" -> {
                        val pkg = step.optString("package")
                        awaitCond(
                            WaitCondition.PackageForeground(
                                pkg, step.optBoolean("prefix", false)),
                            step.optLong("timeout_ms", 5_000),
                            "package $pkg")
                        JSONObject().put("package", pkg)
                    }
                    "wait_stable" -> {
                        val stableMs = step.optLong("stable_ms", 400)
                        awaitCond(
                            WaitCondition.ScreenStable(stableMs),
                            step.optLong("timeout_ms", 5_000),
                            "man hinh yen ${stableMs}ms")
                        JSONObject().put("stable_ms", stableMs)
                    }
                    "tap_text" -> {
                        beforeWrite(id)
                        val text = step.optString("text")
                        // Cho su kien chu xuat hien roi moi cham tai cho,
                        // khong vong relay hoi lai, khong chup man hinh.
                        awaitCond(
                            WaitCondition.TextPresent(
                                text, step.optBoolean("exact", false)),
                            step.optLong("timeout_ms", 5_000),
                            "chu \"$text\" de cham")
                        port.tapText(
                            id, text, step.optBoolean("exact", false),
                            step.optLong("duration_ms", 60))
                    }
                    "tap_xy" -> {
                        beforeWrite(id)
                        port.tap(
                            id, step.optInt("x"), step.optInt("y"),
                            step.optLong("duration_ms", 60),
                            displayWidth, displayHeight)
                    }
                    "tap_index" -> {
                        beforeWrite(id)
                        port.tapIndex(
                            id, step.optInt("index"),
                            step.optLong("duration_ms", 60))
                    }
                    "swipe" -> {
                        beforeWrite(id)
                        port.swipe(
                            id, step.optInt("x1"), step.optInt("y1"),
                            step.optInt("x2"), step.optInt("y2"),
                            step.optLong("duration_ms", 200))
                    }
                    "input_text" -> {
                        beforeWrite(id)
                        val ok = port.inputText(
                            id, step.optString("text"),
                            step.optBoolean("clear", false))
                        if (!ok) throw BgException(
                            "BG_INPUT_FAILED",
                            "Khong thay o go chu dang focus tren display nen",
                            "tap_text vao o go truoc roi input_text lai")
                        JSONObject().put("chars", step.optString("text").length)
                    }
                    "read_screen" -> {
                        val tree = port.readScreen(
                            id, step.optInt("max_nodes", 200))
                        JSONObject()
                            .put("package", tree.opt("package"))
                            .put("nodes_count",
                                tree.optJSONArray("nodes")?.length() ?: 0)
                            .apply {
                                if (step.optBoolean("return_tree", false)) {
                                    put("tree", tree)
                                }
                            }
                    }
                    else -> throw BgException(
                        "BG_SEQUENCE_STEP",
                        "Buoc bg_sequence \"$stepCmd\" khong ho tro",
                        "Buoc hop le: wait_text, wait_absent, wait_package, " +
                            "wait_stable, tap_text, tap_xy, tap_index, swipe, " +
                            "input_text, read_screen")
                }
                entry.put("ok", true).put("detail", detail)
            } catch (e: Exception) {
                okAll = false
                failedStep = i
                errorMsg = e.message
                entry.put("ok", false).put("error", e.message)
                (e as? BgException)?.errorCode?.let { entry.put("error_code", it) }
            }
            entry.put("ms", System.currentTimeMillis() - stepStart)
            results.put(entry)
            if (!okAll) break
        }
        timer.mark("steps")
        val out = JSONObject().apply {
            put("ok", okAll)
            put("display_id", id)
            put("package", port.packageOnDisplay(id) ?: JSONObject.NULL)
            put("main_display_package",
                accessibility?.mainDisplayPackage() ?: JSONObject.NULL)
            put("steps", results)
            put("failed_step", failedStep)
            if (errorMsg != null) put("error", errorMsg)
            put("path", "tree+local_sequence+event_wait")
            put("screenshot_used", false)
        }
        if (args.optBoolean("return_tree", true)) {
            runCatching {
                port.readScreen(id, args.optInt("max_nodes", 200))
            }.onSuccess { out.put("tree", it) }
            timer.mark("read_tree_final")
        }
        if (args.optBoolean("proof_screenshot", false)) {
            // Chi khi can anh bang chung moi chup (anh 10:14 18/12).
            runCatching { screenshot(args) }
                .onSuccess {
                    out.put("proof_screenshot", it)
                    out.put("screenshot_used", true)
                }
                .onFailure { out.put("proof_screenshot_error", it.message) }
            timer.mark("proof_screenshot")
        }
        return out.putTiming(timer)
    }

    // ---------- Xem trực tiếp màn hình ảo (Surface encoder) ----------

    /** displayId/kích thước hiện tại, -1/0 nếu chưa có display. */
    fun liveDisplayInfo(): Triple<Int, Int, Int> =
        Triple(displayId, displayWidth, displayHeight)

    fun currentPackageName(): String? = currentPackage

    /**
     * Trao Surface encoder cho helper gắn vào VD (surface=null là gỡ,
     * trả về ImageReader). Đồng bộ qua opLock như mọi lệnh helper;
     * kích thước display cập nhật theo kết quả thật của helper.
     */
    fun attachLiveSurface(surface: Surface?, width: Int = 0, height: Int = 0): JSONObject {
        synchronized(opLock) {
            val t = transport
            if (t == null || !t.isAlive() || displayId <= 0) throw BgException(
                "NO_BG_DISPLAY", "Chưa có màn hình ảo/helper để phát trực tiếp",
                "bg_open_app {package} mở app lên màn hình ảo trước, rồi live_start"
            )
            val sec = secret ?: throw BgException("NO_HELPER", "Phiên helper thiếu bí mật")
            val payload = JSONObject().apply {
                put("seq", seqCounter.incrementAndGet())
                put("cmd", if (surface != null) "attach_surface" else "detach_surface")
                put("args", JSONObject().put("width", width).put("height", height)
                    .put("surface_nonce", BgProtocol.newNonce()))
            }
            val response = t.attachSurface(sec, payload, surface, 8_000)
            if (!response.optBoolean("ok", false)) throw BgException(
                response.optString("error_code", "HELPER_ERROR"),
                response.optString("error", "Helper từ chối Surface"),
                response.optString("suggestion", "").ifEmpty { null }
            )
            lastPingOkAtMs = System.currentTimeMillis()
            val result = response.optJSONObject("result") ?: JSONObject()
            syncDisplayState(JSONObject().put("display", result))
            return result
        }
    }

    // ---------- bg_key: phim am luong an ----------

    /** Tang/giam/dat am luong nhac tai cho qua AudioManager.
     * Khong cham man chinh, khong chup man hinh, chay ca khi khoa may.
     * args: {key: volume_up|volume_down|volume_mute, steps?:int,
     *        percent?:int} */
    fun key(args: JSONObject): JSONObject {
        val timer = StageTimer(BgCommands.KEY)
        val am = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val stream = AudioManager.STREAM_MUSIC
        val max = am.getStreamMaxVolume(stream).coerceAtLeast(1)
        val before = am.getStreamVolume(stream)
        val name = args.optString("key", "volume_up")
        val steps = args.optInt("steps", 3).coerceIn(1, 30)
        when {
            args.has("percent") -> am.setStreamVolume(
                stream, (max * args.optInt("percent").coerceIn(0, 100) / 100),
                0)
            name == "volume_up" -> repeat(steps) {
                am.adjustStreamVolume(stream, AudioManager.ADJUST_RAISE, 0) }
            name == "volume_down" -> repeat(steps) {
                am.adjustStreamVolume(stream, AudioManager.ADJUST_LOWER, 0) }
            name == "volume_mute" -> am.adjustStreamVolume(
                stream, AudioManager.ADJUST_MUTE, 0)
            else -> throw BgException("BG_KEY_ARGS",
                "bg_key key phai la volume_up|volume_down|volume_mute hoac percent",
                "Gui {key:\"volume_up\",steps:3} hoac {percent:70}")
        }
        val after = am.getStreamVolume(stream)
        timer.mark("audio_manager")
        return JSONObject().apply {
            put("key", name); put("volume_before", before)
            put("volume_after", after); put("volume_max", max)
            put("volume_percent", after * 100 / max)
            put("path", "audio_manager_no_screenshot_no_main_display")
            putTiming(timer)
        }
    }

    // ---------- bg_release ----------

    fun release(args: JSONObject): JSONObject {
        val timer = StageTimer(BgCommands.RELEASE)
        val stopHelper = args.optBoolean("stop_helper", false)
        val deadlineMs = args.optLong("deadline_ms", 5_000).coerceIn(1_000, 30_000)
        synchronized(opLock) {
            var released = false
            var helperStopped = false
            val t = transport
            if (t != null && t.isAlive()) {
                try {
                    val result = requestLocked(
                        if (stopHelper) "shutdown" else "release_display",
                        JSONObject(), deadlineMs
                    )
                    released = result.optBoolean("released", true)
                } catch (e: Exception) {
                    // Helper không trả lời: đóng kênh vẫn là đường dọn —
                    // stdio EOF / binder chết làm helper tự release.
                    Log.w(BG_TAG, "release qua helper lỗi, đóng kênh để tự dọn", e)
                    lastError = e.message
                }
            }
            timer.mark("helper_release")
            if (stopHelper || t?.isAlive() != true) {
                closeTransportLocked()
                helperStopped = true
            }
            displayId = -1; displayWidth = 0; displayHeight = 0
            trustLevel = null; currentPackage = null
            return JSONObject().apply {
                put("released", released)
                put("helper_stopped", helperStopped)
                put("helper_alive", transport?.isAlive() == true)
                putTiming(timer)
            }
        }
    }

    /** Dọn toàn bộ khi app/coordinator tắt: helper nhận EOF/death và tự release. */
    fun shutdown() {
        synchronized(opLock) {
            runCatching {
                if (transport?.isAlive() == true) {
                    requestLocked("shutdown", JSONObject(), 3_000)
                }
            }
            closeTransportLocked()
            stopHeartbeatLocked()
        }
    }

    // ---------- Nội bộ: bootstrap, request, heartbeat ----------

    private fun ensureHelperLocked(timer: StageTimer, deadlineMs: Long) {
        val existing = transport
        if (existing != null && existing.isAlive()) return
        if (existing != null) closeTransportLocked()

        val nonce = BgProtocol.newNonce()
        val newSecret = BgProtocol.newSecret()
        val spec = BgBootstrapSpec.fromContext(
            appContext, nonce,
            transport = transportMode,
            handoffAuthority = if (transportMode == TRANSPORT_BINDER) {
                handoffAuthority
            } else null,
            allowNonShell = allowNonShellHelper
        )
        timer.mark("bootstrap_spec")
        val launched = try {
            launcher.launch(spec, BgProtocol.secretToWire(newSecret))
        } catch (e: BgException) {
            lastError = "${e.errorCode}: ${e.message}"
            throw e
        }
        timer.mark("bootstrap_launch")
        try {
            hello = launched.awaitHello(
                newSecret, nonce,
                (deadlineMs - timer.totalMs()).coerceIn(3_000, 20_000)
            )
        } catch (e: Exception) {
            runCatching { launched.close() }
            lastError = e.message
            throw e
        }
        timer.mark("hello")
        transport = launched
        secret = newSecret
        seqCounter.set(0)
        lastPingOkAtMs = System.currentTimeMillis()
        consecutivePingFailures = 0
        startHeartbeatLocked()
        Log.i(BG_TAG, "helper sẵn sàng qua ${launcher.launcherName}/${launched.transportName}")
    }

    /** Gửi lệnh nội bộ, bóc result; lỗi helper thành BgException giữ nguyên mã/gợi ý. */
    private fun requestLocked(cmd: String, args: JSONObject, deadlineMs: Long): JSONObject {
        val t = transport ?: throw BgException(
            "NO_HELPER", "Chưa có helper shell",
            "bg_open_app để bootstrap, hoặc bg_status xem launcher"
        )
        val s = secret ?: throw BgException("NO_HELPER", "Phiên helper thiếu bí mật")
        val payload = JSONObject().apply {
            put("seq", seqCounter.incrementAndGet())
            put("cmd", cmd)
            put("args", args)
        }
        val response = try {
            t.request(s, payload, deadlineMs.coerceAtLeast(500))
        } catch (e: BgException) {
            lastError = "${e.errorCode}: ${e.message}"
            if (e.errorCode == "HELPER_DEAD" || e.errorCode == "HELPER_BAD_MAC") {
                closeTransportLocked()
                displayId = -1; trustLevel = null; currentPackage = null
            }
            throw e
        }
        if (!response.optBoolean("ok", false)) {
            val e = BgException(
                response.optString("error_code", "HELPER_ERROR"),
                response.optString("error", "Helper báo lỗi không rõ"),
                response.optString("suggestion", "").ifEmpty { null }
            )
            lastError = "${e.errorCode}: ${e.message}"
            throw e
        }
        lastPingOkAtMs = System.currentTimeMillis()
        return response.optJSONObject("result") ?: JSONObject()
    }

    private fun syncDisplayState(helperStatus: JSONObject?) {
        val display = helperStatus?.optJSONObject("display") ?: return
        displayId = display.optInt("display_id", displayId)
        displayWidth = display.optInt("width", displayWidth)
        displayHeight = display.optInt("height", displayHeight)
        trustLevel = display.optString("trust_level", "").ifEmpty { trustLevel }
    }

    /**
     * Heartbeat 10s: giữ helper khỏi idle-timeout khi phiên đang mở và
     * phát hiện helper chết sớm. Ping lỗi 3 lần liên tiếp thì đánh dấu
     * health xấu trong status; không tự bootstrap lại giữa việc của anh —
     * lệnh bg kế tiếp mới bootstrap lại, có báo rõ.
     */
    private fun startHeartbeatLocked() {
        if (heartbeatExecutor != null) return
        val executor = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "motcham-bg-heartbeat").apply { isDaemon = true }
        }
        heartbeatExecutor = executor
        executor.scheduleWithFixedDelay({
            val t = transport
            if (t == null || !t.isAlive()) return@scheduleWithFixedDelay
            try {
                synchronized(opLock) {
                    if (transport === t && t.isAlive()) {
                        requestLocked("ping", JSONObject(), 3_000)
                        consecutivePingFailures = 0
                    }
                }
            } catch (e: Exception) {
                consecutivePingFailures++
                Log.w(BG_TAG, "heartbeat lỗi lần $consecutivePingFailures", e)
            }
        }, HEARTBEAT_MS, HEARTBEAT_MS, TimeUnit.MILLISECONDS)
    }

    private fun stopHeartbeatLocked() {
        heartbeatExecutor?.shutdownNow()
        heartbeatExecutor = null
    }

    private fun closeTransportLocked() {
        runCatching { transport?.close() }
        transport = null
        secret?.fill(0)
        secret = null
        hello = null
    }

    private fun requireAccessibility(): BgAccessibilityPort {
        val port = accessibility ?: throw BgException(
            "ACCESSIBILITY_NOT_WIRED",
            "Coordinator chưa nối BgAccessibilityPort",
            "Nối BgAccessibilityAdapter { ControlAccessibilityService.instance } khi tạo BgDisplayManager"
        )
        if (!port.isAvailable()) throw BgException(
            "ACCESSIBILITY_OFF",
            "Trợ năng Một Chạm đang tắt, chưa đọc/chạm được màn hình nền",
            "Bật Trợ năng trong app Một Chạm rồi thử lại"
        )
        return port
    }

    private fun requireDisplay(): Int {
        if (displayId <= 0) throw BgException(
            "NO_BG_DISPLAY", "Chưa có display nền",
            "bg_open_app {package} để tạo display và mở app trước"
        )
        return displayId
    }

    companion object {
        const val TRANSPORT_STDIO = "stdio"
        const val TRANSPORT_BINDER = "binder"
        private const val HEARTBEAT_MS = 10_000L
    }
}
