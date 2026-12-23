package vn.motcham.dieukhien.bgdisplay

import android.app.ActivityManager
import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import android.util.Base64
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/**
 * Engine phía helper shell: sở hữu VirtualDisplay + ImageReader, mở app
 * lên display nền, chụp khung hình. Chạy trong tiến trình app_process
 * uid shell — nơi duy nhất có ADD_TRUSTED_DISPLAY.
 *
 * Mọi API ẩn đều qua reflection có kiểm lỗi và có đường dự phòng; không
 * một lời gọi ẩn nào được phép làm sập helper mà không ghi lại lý do.
 */
class BgHelperEngine(
    val ownerPackage: String,
    val ownerUid: Int
) {
    private val startedAtMs = SystemClock.elapsedRealtime()
    @Volatile private var lastActivityMs = startedAtMs
    @Volatile var shutdownRequested = false
        private set

    private val shellContext: Context by lazy { HiddenApi.shellContext() }
    private val displayManager: DisplayManager by lazy {
        HiddenApi.displayManager(shellContext)
    }

    // Trạng thái display hiện tại (một phiên một display, chủ đích đơn giản).
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var frameThread: HandlerThread? = null
    private var displayId: Int = -1
    private var displayWidth = 0
    private var displayHeight = 0
    private var displayDensityDpi = 0
    private var trustLevel: BgDisplayFlags.Level? = null
    private var displayFlags = 0
    private var displayCreatedAtMs = 0L
    private var config: BgDisplayConfig = BgDisplayConfig()
    private var imePolicyHidden = false
    @Volatile private var displayStopped = false
    private var lastAttempts: JSONArray = JSONArray()
    private var lastError: String? = null
    private var currentPackage: String? = null
    // Xem trực tiếp: VD đang vẽ vào Surface encoder của app thay vì
    // ImageReader. Kích thước/dpi gốc giữ để gỡ stream là trả nguyên.
    @Volatile private var liveSurfaceActive = false
    private var origWidth = 0
    private var origHeight = 0
    private var origDensityDpi = 0

    private val frames = FrameStore()

    /** Kéo Surface qua provider khi stdio: BgHelperMain cấp sau bắt tay. */
    @Volatile var livePullSecret: ByteArray? = null
    @Volatile var livePullAuthority: String = BgHandoffProvider.AUTHORITY

    fun touch() {
        lastActivityMs = SystemClock.elapsedRealtime()
    }

    /** Lý do hết hạn watchdog, null nếu còn sống khỏe. */
    fun expiredReason(): String? {
        val now = SystemClock.elapsedRealtime()
        if (now - lastActivityMs > config.idleTimeoutMs) {
            return "idle ${now - lastActivityMs}ms > ${config.idleTimeoutMs}ms (app không heartbeat)"
        }
        if (virtualDisplay != null &&
            now - displayCreatedAtMs > config.maxLifetimeMs
        ) {
            return "display quá tuổi thọ ${config.maxLifetimeMs}ms"
        }
        return null
    }

    /** Xử lý một lệnh nội bộ, trả result JSON. Ném BgException khi lỗi có mã. */
    fun handle(cmd: String, args: JSONObject): JSONObject {
        touch()
        return try {
            when (cmd) {
                "ping" -> JSONObject().apply {
                    put("pong", true)
                    put("uid", Process.myUid())
                    put("pid", Process.myPid())
                    put("display_id", displayId)
                }
                "status" -> statusJson()
                "create_display" -> createDisplay(BgDisplayConfig.fromJson(args))
                "open_app" -> openApp(args)
                "screenshot" -> screenshot(args)
                "attach_surface" -> {
                    // Đường stdio: Surface không đi qua JSON, helper tự
                    // kéo từ ContentProvider của app bằng proof một lần.
                    val nonce = args.optString("surface_nonce")
                    val sec = livePullSecret
                    val surface = if (nonce.isNotEmpty() && sec != null) {
                        BgHandoffSender.fetchLiveSurface(
                            livePullAuthority, ownerPackage, ownerUid,
                            BgProtocol.handoffProof(sec, nonce), nonce
                        )
                    } else null
                    surface ?: throw BgException(
                        "SURFACE_PULL_FAILED",
                        "Helper không kéo được Surface encoder từ app qua provider" +
                            (BgHandoffSender.lastError?.let { " ($it)" } ?: ""),
                        "live_stop rồi live_start lại; nếu lặp lại, bootstrap binder"
                    )
                    attachSurface(args, surface)
                }
                "detach_surface" -> attachSurface(args, null)
                "install_apk" -> shellInstallApk(args)
                "logcat" -> shellLogcat(args)
                "shell" -> shellLimited(args)
                "release_display" -> releaseDisplay()
                "shutdown" -> {
                    val r = releaseDisplay()
                    shutdownRequested = true
                    r.put("shutting_down", true)
                }
                else -> throw BgException(
                    "UNKNOWN_HELPER_CMD", "Helper không biết lệnh \"$cmd\"",
                    "Lệnh nội bộ hợp lệ: ping, status, create_display, open_app, screenshot, install_apk, release_display, shutdown"
                )
            }
        } catch (e: BgException) {
            lastError = "${e.errorCode}: ${e.message}"
            throw e
        } catch (e: Exception) {
            lastError = "${e.javaClass.simpleName}: ${e.message}"
            throw BgException(
                "HELPER_INTERNAL",
                "Helper lỗi ${e.javaClass.simpleName}: ${e.message}",
                "bg_status xem last_error; nếu lặp lại, bg_release {stop_helper:true} rồi mở lại"
            )
        }
    }

    /** 6.30: shell gioi han, argv truc tiep khong qua sh. */
    private fun shellLimited(args: JSONObject): JSONObject {
        val arr = args.optJSONArray("argv") ?: throw BgException(
            "SHELL_ARGV", "Thieu argv mang chuoi", "bg_shell {argv:[...]}")
        val argv = (0 until arr.length()).map { arr.optString(it) }
        val okHeads = setOf("appops", "pm", "input", "dumpsys", "settings", "cmd")
        val bad = argv.any { it.isEmpty() || it.any { c -> c in ";|&`$<>()\n\r" } }
        if (argv.isEmpty() || argv.size > 12 || argv[0] !in okHeads || bad ||
            (argv[0] == "cmd" && (argv.size < 2 || argv[1] !in setOf("appops", "input", "app_permission", "package")))) {
            throw BgException("SHELL_DENIED", "Lenh shell ngoai allowlist: $argv",
                "Chi appops/pm/input/dumpsys/settings/cmd appops|input")
        }
        val (exit, out) = runShell(argv, 30_000)
        return JSONObject().put("argv", JSONArray(argv)).put("exit", exit)
            .put("output", out.trim().take(8000)).put("uid", Process.myUid())
            .put("display_id", displayId)
    }

    private fun shellLogcat(args: JSONObject): JSONObject {
        val lines = args.optInt("lines", 400).coerceIn(10, 2000)
        val filter = args.optString("filter", "").trim()
        val proc = ProcessBuilder("logcat", "-b", "all", "-d", "-t", lines.toString(), "-v", "threadtime")
            .redirectErrorStream(true).start()
        val text = proc.inputStream.bufferedReader().readText()
        proc.waitFor()
        val kept = if (filter.isEmpty()) text else text.lines()
            .filter { it.contains(filter, true) || it.contains("AndroidRuntime") || it.contains("FATAL") }
            .joinToString("\n")
        return JSONObject().put("log", kept.takeLast(60000)).put("filter", filter)
    }

    /**
     * 6.24: cai APK thang bang quyen shell (pm install -r -g), khong hop
     * thoai xac nhan, khong gianh man chinh. Chi nhan file trong thu muc
     * ngoai cua chinh Mot Cham (app da tai + kiem SHA/package truoc).
     */
    private fun shellInstallApk(args: JSONObject): JSONObject {
        val path = args.optString("path", "").trim()
        val pkg = args.optString("package", "").trim()
        val allowed = listOf(
            "/storage/emulated/0/Android/data/$ownerPackage/",
            "/sdcard/Android/data/$ownerPackage/"
        )
        if (allowed.none { path.startsWith(it) } || !path.endsWith(".apk")) {
            throw BgException("INSTALL_PATH_DENIED",
                "Chi cai APK trong thu muc ngoai cua Mot Cham: $path",
                "App tai + kiem SHA roi dat file vao externalFilesDir/installs")
        }
        val file = java.io.File(path)
        if (!file.isFile || file.length() == 0L) throw BgException(
            "INSTALL_FILE_MISSING", "Khong thay file APK $path",
            "Tai lai APK roi gui lai bg_install_apk")
        val started = SystemClock.elapsedRealtime()
        // SELinux: system_server khong doc duoc fuse /storage; shell copy
        // sang /data/local/tmp roi pm install tu do (goi y cua chinh pm).
        val tmpPath = "/data/local/tmp/motcham-install.apk"
        val (cpExit, cpOut) = runShell(
            listOf("sh", "-c", "cp '$path' $tmpPath && chmod 644 $tmpPath"), 60_000)
        if (cpExit != 0) throw BgException("INSTALL_COPY_FAILED",
            "Copy APK sang /data/local/tmp loi exit=$cpExit: ${cpOut.trim().take(300)}",
            "Kiem tra file APK con o externalFilesDir/installs khong")
        val (exit, out) = runShell(
            listOf("pm", "install", "-r", "-g", "--user", "0", tmpPath), 150_000)
        runShell(listOf("rm", "-f", tmpPath), 10_000)
        val installed = exit == 0 && out.contains("Success")
        var overlay = JSONObject.NULL
        if (installed && pkg.isNotEmpty() && args.optBoolean("grant_overlay", false)) {
            val (e2, o2) = runShell(
                listOf("appops", "set", pkg, "SYSTEM_ALERT_WINDOW", "allow"), 15_000)
            overlay = JSONObject().put("exit", e2).put("output", o2.trim().take(300))
        }
        if (!installed) throw BgException("PM_INSTALL_FAILED",
            "pm install loi exit=$exit: ${out.trim().take(500)}",
            "Doc pm_output, sua APK/quyen roi thu lai")
        return JSONObject().apply {
            put("installed", true)
            put("package", pkg)
            put("path", path)
            put("bytes", file.length())
            put("pm_exit", exit)
            put("pm_output", out.trim().take(500))
            put("grant_overlay", overlay)
            put("install_ms", SystemClock.elapsedRealtime() - started)
            put("uid", Process.myUid())
        }
    }

    private fun runShell(cmd: List<String>, timeoutMs: Long): Pair<Int, String> {
        val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
        val text = StringBuilder()
        val reader = Thread {
            runCatching {
                proc.inputStream.bufferedReader().forEachLine { text.append(it).append('\n') }
            }
        }.apply { isDaemon = true; start() }
        val done = proc.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        if (!done) {
            runCatching { proc.destroyForcibly() }
            return -1 to (text.toString() + "\nTIMEOUT ${timeoutMs}ms")
        }
        reader.join(2_000)
        return proc.exitValue() to text.toString()
    }

    // ---------- Tạo / gỡ display ----------

    @Synchronized
    fun createDisplay(requested: BgDisplayConfig): JSONObject {
        val timer = StageTimer("create_display")
        config = requested.validated()

        if (virtualDisplay != null && !displayStopped && displayId > 0) {
            val sameSize = (config.width == 0 || config.width == displayWidth) &&
                (config.height == 0 || config.height == displayHeight)
            if (sameSize) {
                return displayJson().apply {
                    put("reused", true)
                    putTiming(timer)
                }
            }
            releaseDisplayLocked()
            timer.mark("release_old")
        }

        val (w, h, dpi) = resolveSize(config)
        timer.mark("resolve_size")
        val attempts = JSONArray()
        var lastFailure: Throwable? = null

        for (attempt in BgDisplayFlags.ladder()) {
            var reader: ImageReader? = null
            var thread: HandlerThread? = null
            try {
                frames.reset()
                thread = HandlerThread("motcham-bg-frames").apply { start() }
                val handler = Handler(thread.looper)
                reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
                val minIntervalMs = (1000L / config.maxFrameFps).coerceAtLeast(1)
                reader.setOnImageAvailableListener(
                    { r -> frames.onImageAvailable(r, minIntervalMs) }, handler
                )
                val vd = displayManager.createVirtualDisplay(
                    DISPLAY_NAME, w, h, dpi, reader.surface, attempt.flags,
                    object : VirtualDisplay.Callback() {
                        override fun onPaused() {
                            Log.w(BG_TAG, "virtual display paused id=$displayId")
                        }
                        override fun onResumed() {
                            Log.i(BG_TAG, "virtual display resumed id=$displayId")
                        }
                        override fun onStopped() {
                            displayStopped = true
                            Log.w(BG_TAG, "virtual display stopped id=$displayId")
                        }
                    },
                    handler
                ) ?: throw IllegalStateException("createVirtualDisplay trả null")
                val id = vd.display?.displayId ?: -1
                if (id <= 0) {
                    runCatching { vd.release() }
                    throw IllegalStateException("displayId không hợp lệ: $id")
                }
                virtualDisplay = vd
                imageReader = reader
                frameThread = thread
                displayId = id
                displayWidth = w; displayHeight = h; displayDensityDpi = dpi
                trustLevel = attempt.level
                displayFlags = attempt.flags
                displayCreatedAtMs = SystemClock.elapsedRealtime()
                displayStopped = false
                currentPackage = null
                attempts.put(attemptJson(attempt, ok = true, error = null))
                lastAttempts = attempts
                timer.mark("create_${attempt.level.name.lowercase()}")
                imePolicyHidden = HiddenApi.hideImeOnDisplay(id)
                timer.mark("ime_policy")
                Log.i(
                    BG_TAG,
                    "display created id=$id ${w}x$h@$dpi level=${attempt.level} flags=0x${attempt.flags.toString(16)}"
                )
                return displayJson().apply {
                    put("reused", false)
                    put("attempts", attempts)
                    putTiming(timer)
                }
            } catch (e: Exception) {
                val cause = unwrap(e)
                lastFailure = cause
                attempts.put(attemptJson(attempt, ok = false,
                    error = "${cause.javaClass.simpleName}: ${cause.message}"))
                Log.w(BG_TAG, "create display level=${attempt.level} failed", cause)
                runCatching { reader?.close() }
                runCatching { thread?.quitSafely() }
                // Sai kích thước/tham số thì giảm cấp cờ cũng không cứu được.
                if (cause is IllegalArgumentException) break
            }
        }
        lastAttempts = attempts
        throw BgException(
            "DISPLAY_CREATE_FAILED",
            "Không tạo được VirtualDisplay ở mọi mức giảm cấp. Lỗi cuối: " +
                "${lastFailure?.javaClass?.simpleName}: ${lastFailure?.message}",
            "Kiểm tra helper có thật uid shell (2000) không và HyperOS có chặn " +
                "ADD_TRUSTED_DISPLAY không; chi tiết từng mức trong bg_status.attempts"
        )
    }

    private fun resolveSize(cfg: BgDisplayConfig): Triple<Int, Int, Int> {
        var w = cfg.width
        var h = cfg.height
        var dpi = cfg.densityDpi
        if (w <= 0 || h <= 0 || dpi <= 0) {
            val main = displayManager.getDisplay(Display.DEFAULT_DISPLAY)
            val size = Point()
            @Suppress("DEPRECATION")
            main?.getRealSize(size)
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            main?.getRealMetrics(metrics)
            if (w <= 0) w = if (size.x > 0) size.x else 1080
            if (h <= 0) h = if (size.y > 0) size.y else 2400
            if (dpi <= 0) dpi = if (metrics.densityDpi > 0) metrics.densityDpi else 420
        }
        // Trần điểm ảnh: khung RGBA toàn màn rất nặng RAM/nhiệt; thu tỉ lệ
        // đều và báo kích thước thật trong kết quả để tọa độ vẫn khớp cây.
        val pixels = w.toLong() * h.toLong()
        if (pixels > MAX_PIXELS) {
            val scale = kotlin.math.sqrt(MAX_PIXELS.toDouble() / pixels.toDouble())
            w = (w * scale).toInt().coerceAtLeast(320)
            h = (h * scale).toInt().coerceAtLeast(320)
            dpi = (dpi * scale).toInt().coerceAtLeast(120)
        }
        return Triple(w, h, dpi)
    }

    /**
     * Gắn/gỡ Surface encoder H.264 của app vào VirtualDisplay này.
     * Gắn: resize VD đúng kích thước encoder (dpi co theo tỉ lệ để
     * layout dp không đổi) rồi setSurface — khung vẽ thẳng vào
     * MediaCodec, zero-copy. Trong lúc stream, bg_screenshot không có
     * khung ImageReader mới nên báo rõ. Gỡ (surface=null): trả VD về
     * kích thước/dpi gốc + ImageReader, chụp màn hình chạy lại.
     */
    @Synchronized
    fun attachSurface(args: JSONObject, surface: Surface?): JSONObject {
        touch()
        val vd = virtualDisplay
        if (vd == null || displayId <= 0 || displayStopped) throw BgException(
            "NO_BG_DISPLAY", "Chưa có display nền để gắn Surface xem trực tiếp",
            "bg_open_app trước rồi live_start màn hình ảo"
        )
        val timer = StageTimer("attach_surface")
        if (surface != null) {
            val w = args.optInt("width", 0).coerceIn(160, 2160)
            val h = args.optInt("height", 0).coerceIn(160, 3840)
            if (w <= 0 || h <= 0) throw BgException(
                "BAD_SURFACE_SIZE", "Thiếu kích thước encoder width/height",
                "live_start tự cấp kích thước; báo lỗi này kèm live_status"
            )
            if (!surface.isValid) throw BgException(
                "SURFACE_INVALID", "Surface encoder đã hết hạn trước khi gắn vào VirtualDisplay",
                "live_stop rồi live_start lại để encoder tạo Surface mới"
            )
            if (!liveSurfaceActive) {
                origWidth = displayWidth; origHeight = displayHeight
                origDensityDpi = displayDensityDpi
            }
            val dpi = (origDensityDpi.toDouble() * w / origWidth.coerceAtLeast(1))
                .toInt().coerceIn(72, 640)
            vd.resize(w, h, dpi)
            vd.setSurface(surface)
            displayWidth = w; displayHeight = h; displayDensityDpi = dpi
            liveSurfaceActive = true
            frames.reset()
            Log.i(BG_TAG, "live surface attached ${w}x$h@$dpi display=$displayId")
        } else {
            if (liveSurfaceActive && origWidth > 0) {
                vd.resize(origWidth, origHeight, origDensityDpi)
                displayWidth = origWidth; displayHeight = origHeight
                displayDensityDpi = origDensityDpi
            }
            vd.setSurface(imageReader?.surface)
            liveSurfaceActive = false
            frames.reset()
            Log.i(BG_TAG, "live surface detached, back to ImageReader display=$displayId")
        }
        timer.mark("set_surface")
        return displayJson().apply {
            put("live_surface", liveSurfaceActive)
            putTiming(timer)
        }
    }

    @Synchronized
    fun releaseDisplay(): JSONObject {
        val timer = StageTimer("release_display")
        val had = virtualDisplay != null
        val oldId = displayId
        releaseDisplayLocked()
        timer.mark("release")
        return JSONObject().apply {
            put("released", had)
            put("display_id", oldId)
            putTiming(timer)
        }
    }

    /** Gỡ sạch: display trước (task bị hủy nhờ DESTROY_CONTENT_ON_REMOVAL), rồi reader/thread. */
    private fun releaseDisplayLocked() {
        val vd = virtualDisplay
        virtualDisplay = null
        if (vd != null) {
            runCatching { vd.setSurface(null) }
            runCatching { vd.release() }
                .onFailure { Log.w(BG_TAG, "vd.release lỗi", it) }
        }
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { frameThread?.quitSafely() }
        frameThread = null
        frames.reset()
        displayId = -1
        displayWidth = 0; displayHeight = 0; displayDensityDpi = 0
        trustLevel = null; displayFlags = 0
        displayStopped = false
        imePolicyHidden = false
        currentPackage = null
        liveSurfaceActive = false
        origWidth = 0; origHeight = 0; origDensityDpi = 0
    }

    /** Dọn khi helper sắp thoát (EOF/watchdog/shutdown): không để display mồ côi. */
    @Synchronized
    fun cleanup() {
        runCatching { releaseDisplayLocked() }
    }

    // ---------- Mở app lên display nền ----------

    @Synchronized
    fun openApp(args: JSONObject): JSONObject {
        val timer = StageTimer("open_app")
        val pkg = args.optString("package", "").trim()
        if (pkg.isEmpty()) throw BgException(
            "PACKAGE_REQUIRED", "bg_open_app thiếu package",
            "Gửi {package:\"com.example.app\"}"
        )
        if (virtualDisplay == null || displayId <= 0 || displayStopped) {
            // Tự tạo display nếu chưa có: một lệnh mở app là đủ, không bắt
            // coordinator nhớ bước tạo riêng.
            createDisplay(BgDisplayConfig.fromJson(args))
            timer.mark("create_display")
        }
        if (pkg == ownerPackage && !args.optBoolean("allow_self", false)) {
            throw BgException(
                "SELF_PACKAGE_REFUSED",
                "Từ chối mở chính Một Chạm lên display nền (tránh vòng lặp điều khiển)",
                "Nếu thật sự cần, gửi allow_self=true"
            )
        }
        val pm = shellContext.packageManager
        try {
            pm.getApplicationInfo(pkg, 0)
        } catch (e: PackageManager.NameNotFoundException) {
            throw BgException(
                "APP_NOT_INSTALLED", "App $pkg chưa cài trên máy",
                "Kiểm tra package; open_app theo tên ở màn chính để đối chiếu"
            )
        }
        val intent = buildLaunchIntent(pm, pkg, args.optString("component", "").trim())
        timer.mark("build_intent")

        // Chốt không kéo app anh đang dùng: kiểm task trên display 0 TRƯỚC
        // khi mở. Không đọc được task thì báo rõ là chưa kiểm chứng được,
        // và vẫn dùng MULTIPLE_TASK để ép task mới thay vì kéo task cũ.
        val before = TaskInspector.snapshot(shellContext)
        val mainTopBefore = before.mainTopPackage
        val targetOnMain = before.isOnDisplay(pkg, Display.DEFAULT_DISPLAY)
        timer.mark("precheck_main")
        if (targetOnMain == true && !args.optBoolean("allow_move_from_main", false)) {
            throw BgException(
                "TARGET_ON_MAIN_DISPLAY",
                "App $pkg đang ở màn hình chính của anh — không kéo đi để tránh giật màn hình",
                "Chờ anh rời app đó, hoặc gửi allow_move_from_main=true nếu chắc chắn " +
                    "muốn chuyển (app một-task có thể bị kéo sang display nền)"
            )
        }

        val options = ActivityOptions.makeBasic().setLaunchDisplayId(displayId)
        val routes = JSONArray()
        var launchedRoute: String? = null

        // Đường 1: Context.startActivity với launchDisplayId (API công khai).
        try {
            shellContext.startActivity(intent, options.toBundle())
            launchedRoute = "context_start_activity"
            routes.put(routeJson(launchedRoute, true, null))
        } catch (e: Exception) {
            routes.put(routeJson("context_start_activity", false,
                "${unwrap(e).javaClass.simpleName}: ${unwrap(e).message}"))
        }
        timer.mark("launch_route1")

        // Đường 2/3: IActivityTaskManager / IActivityManager qua reflection,
        // callingPackage=com.android.shell khớp uid shell của helper.
        if (launchedRoute == null) {
            val r2 = HiddenApi.startActivityViaTaskManager(intent, options.toBundle())
            routes.put(routeJson("activity_task_manager", r2.first, r2.second))
            if (r2.first) launchedRoute = "activity_task_manager"
            timer.mark("launch_route2")
        }
        if (launchedRoute == null) {
            val r3 = HiddenApi.startActivityViaActivityManager(intent, options.toBundle())
            routes.put(routeJson("activity_manager", r3.first, r3.second))
            if (r3.first) launchedRoute = "activity_manager"
            timer.mark("launch_route3")
        }
        if (launchedRoute == null) {
            throw BgException(
                "LAUNCH_FAILED",
                "Mở $pkg lên display $displayId thất bại ở cả 3 đường. Chi tiết: $routes",
                "Xem bg_status.trust_level: mức giảm cấp không tin cậy thường bị " +
                    "hệ thống chặn mở app lên display; cần bootstrap shell đúng uid 2000"
            )
        }

        // Kiểm chứng bằng task thật, không tin lời gọi không ném lỗi.
        val waitTaskMs = args.optLong("wait_task_ms", 4_000).coerceIn(0, 15_000)
        var after = TaskInspector.snapshot(shellContext)
        val deadline = SystemClock.elapsedRealtime() + waitTaskMs
        while (after.isOnDisplay(pkg, displayId) != true &&
            SystemClock.elapsedRealtime() < deadline
        ) {
            Thread.sleep(100)
            after = TaskInspector.snapshot(shellContext)
        }
        timer.mark("verify_task")
        val onBg = after.isOnDisplay(pkg, displayId)
        val mainTopAfter = after.mainTopPackage
        val movedFromMain = targetOnMain == true &&
            after.isOnDisplay(pkg, Display.DEFAULT_DISPLAY) == false
        if (onBg == true) currentPackage = pkg

        return JSONObject().apply {
            put("package", pkg)
            put("display_id", displayId)
            put("route", launchedRoute)
            put("routes", routes)
            put("trust_level", trustLevel?.name ?: JSONObject.NULL)
            put("task_on_bg_display", onBg ?: JSONObject.NULL)
            put("task_check_available", after.available)
            put("target_was_on_main", targetOnMain ?: JSONObject.NULL)
            put("main_display_top_before", mainTopBefore ?: JSONObject.NULL)
            put("main_display_top_after", mainTopAfter ?: JSONObject.NULL)
            put("main_display_unchanged",
                if (mainTopBefore != null && mainTopAfter != null) {
                    mainTopBefore == mainTopAfter
                } else JSONObject.NULL)
            put("moved_from_main", movedFromMain)
            if (onBg != true) put(
                "warning",
                "Đã gọi mở app nhưng chưa thấy task trên display nền trong ${waitTaskMs}ms — " +
                    "app có thể mở chậm, bị chặn nền, hoặc task check không đọc được trên ROM này"
            )
            putTiming(timer)
        }
    }

    private fun buildLaunchIntent(pm: PackageManager, pkg: String, component: String): Intent {
        val intent: Intent = if (component.isNotEmpty()) {
            val cn = ComponentName.unflattenFromString(component)
                ?: throw BgException(
                    "BAD_COMPONENT", "component \"$component\" không đúng dạng pkg/class",
                    "Gửi component dạng \"com.example.app/.MainActivity\" hoặc bỏ trống"
                )
            Intent(Intent.ACTION_MAIN).setComponent(cn)
        } else {
            pm.getLaunchIntentForPackage(pkg)
                ?: pm.getLeanbackLaunchIntentForPackage(pkg)
                ?: throw BgException(
                    "NO_LAUNCHER_ACTIVITY",
                    "App $pkg không có màn hình mở (launcher/leanback)",
                    "Gửi component cụ thể nếu biết activity, hoặc kiểm tra app có mở được từ màn hình chính không"
                )
        }
        intent.setPackage(pkg)
        // NEW_TASK + MULTIPLE_TASK: ép task mới trên display nền, không tái
        // dùng/kéo task đang ở màn chính. Cố ý KHÔNG dùng
        // RESET_TASK_IF_NEEDED/CLEAR_TOP vì chúng kéo task cũ về.
        intent.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK
        )
        return intent
    }

    // ---------- Khung hình / chụp ----------

    fun screenshot(args: JSONObject): JSONObject {
        val timer = StageTimer("screenshot")
        if (virtualDisplay == null || displayId <= 0) throw BgException(
            "NO_BG_DISPLAY", "Chưa có display nền để chụp",
            "bg_open_app trước rồi bg_screenshot"
        )
        if (liveSurfaceActive) throw BgException(
            "LIVE_STREAM_ACTIVE",
            "Màn hình ảo đang phát trực tiếp H.264 nên không chụp khung tĩnh được",
            "Xem qua trang live, hoặc live_stop rồi bg_screenshot lại"
        )
        val waitFrameMs = args.optLong("wait_frame_ms", 1_500).coerceIn(0, 5_000)
        val frame = frames.awaitFrame(waitFrameMs)
            ?: throw BgException(
                "NO_FRAME",
                "Display nền chưa cho khung hình nào trong ${waitFrameMs}ms",
                "App trên display nền có thể chưa vẽ/bị đóng băng; bg_read_screen kiểm tra cây, " +
                    "hoặc bg_status xem frame_seq"
            )
        timer.mark("await_frame")
        val quality = args.optInt("quality", 70).coerceIn(10, 95)
        val scale = args.optDouble("scale", 0.6).coerceIn(0.1, 1.0)
        val cropArg = args.optJSONObject("crop")

        var bitmap = frame.bitmap
        var cropApplied: JSONObject? = null
        if (cropArg != null) {
            val cx = cropArg.optInt("x", 0).coerceIn(0, bitmap.width - 1)
            val cy = cropArg.optInt("y", 0).coerceIn(0, bitmap.height - 1)
            val cw = cropArg.optInt("w", bitmap.width - cx).coerceIn(1, bitmap.width - cx)
            val ch = cropArg.optInt("h", bitmap.height - cy).coerceIn(1, bitmap.height - cy)
            bitmap = Bitmap.createBitmap(bitmap, cx, cy, cw, ch)
            cropApplied = JSONObject().apply {
                put("x", cx); put("y", cy); put("w", cw); put("h", ch)
            }
            timer.mark("crop")
        }
        val scaled = if (kotlin.math.abs(scale - 1.0) < 0.01) bitmap else {
            Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * scale).toInt().coerceAtLeast(1),
                (bitmap.height * scale).toInt().coerceAtLeast(1),
                true
            )
        }
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
        val bytes = out.toByteArray()
        timer.mark("jpeg")
        val result = JSONObject().apply {
            put("jpeg_base64", Base64.encodeToString(bytes, Base64.NO_WRAP))
            put("width", scaled.width)
            put("height", scaled.height)
            put("bytes", bytes.size)
            put("display_id", displayId)
            put("display_width", displayWidth)
            put("display_height", displayHeight)
            put("frame_seq", frame.seq)
            put("frame_age_ms", SystemClock.elapsedRealtime() - frame.atMs)
            put("crop", cropApplied ?: JSONObject.NULL)
            put("scale", scale)
            putTiming(timer)
        }
        if (scaled !== bitmap) scaled.recycle()
        if (bitmap !== frame.bitmap) bitmap.recycle()
        frame.bitmap.recycle() // bản sao riêng của lần chụp này
        return result
    }

    // ---------- Trạng thái / health ----------

    fun statusJson(): JSONObject {
        val now = SystemClock.elapsedRealtime()
        return JSONObject().apply {
            put("helper_uid", Process.myUid())
            put("helper_pid", Process.myPid())
            put("sdk", Build.VERSION.SDK_INT)
            put("owner_package", ownerPackage)
            put("owner_uid", ownerUid)
            put("helper_uptime_ms", now - startedAtMs)
            put("idle_ms", now - lastActivityMs)
            put("idle_remaining_ms",
                (config.idleTimeoutMs - (now - lastActivityMs)).coerceAtLeast(0))
            put("display", if (virtualDisplay != null) displayJson() else JSONObject.NULL)
            put("attempts", lastAttempts)
            put("frame", frames.statusJson(now))
            put("permissions", JSONObject().apply {
                put("add_trusted_display", hasPermission("android.permission.ADD_TRUSTED_DISPLAY"))
                put("add_always_unlocked_display",
                    hasPermission("android.permission.ADD_ALWAYS_UNLOCKED_DISPLAY"))
            })
            put("current_package", currentPackage ?: JSONObject.NULL)
            put("last_error", lastError ?: JSONObject.NULL)
        }
    }

    private fun displayJson(): JSONObject {
        val now = SystemClock.elapsedRealtime()
        return JSONObject().apply {
            put("display_id", displayId)
            put("width", displayWidth)
            put("height", displayHeight)
            put("density_dpi", displayDensityDpi)
            put("trust_level", trustLevel?.name ?: JSONObject.NULL)
            put("flags", displayFlags)
            put("flag_names", BgDisplayFlags.describe(displayFlags))
            put("degraded", trustLevel != BgDisplayFlags.Level.FULL_TRUSTED)
            if (trustLevel != null && trustLevel != BgDisplayFlags.Level.FULL_TRUSTED) {
                put("degraded_note",
                    BgDisplayFlags.ladder().firstOrNull { it.level == trustLevel }?.note)
            }
            put("ime_policy_hidden", imePolicyHidden)
            put("live_surface", liveSurfaceActive)
            put("stopped", displayStopped)
            put("age_ms", if (displayCreatedAtMs > 0) now - displayCreatedAtMs else 0)
            put("lifetime_remaining_ms",
                if (displayCreatedAtMs > 0) {
                    (config.maxLifetimeMs - (now - displayCreatedAtMs)).coerceAtLeast(0)
                } else JSONObject.NULL)
            put("config", config.toJson())
        }
    }

    private fun hasPermission(perm: String): Boolean = try {
        shellContext.checkPermission(perm, Process.myPid(), Process.myUid()) ==
            PackageManager.PERMISSION_GRANTED
    } catch (e: Exception) {
        false
    }

    private fun attemptJson(attempt: BgDisplayFlags.Attempt, ok: Boolean, error: String?): JSONObject =
        JSONObject().apply {
            put("level", attempt.level.name)
            put("flags", attempt.flags)
            put("flag_names", BgDisplayFlags.describe(attempt.flags))
            put("ok", ok)
            if (error != null) put("error", error)
        }

    private fun routeJson(route: String, ok: Boolean, error: String?): JSONObject =
        JSONObject().apply {
            put("route", route); put("ok", ok)
            if (error != null) put("error", error)
        }

    companion object {
        private const val DISPLAY_NAME = "MotChamBg"
        private const val MAX_PIXELS = 3_600_000L

        fun unwrap(e: Throwable): Throwable =
            if (e is InvocationTargetException && e.targetException != null) {
                e.targetException
            } else e
    }
}

/**
 * Kho khung mới nhất: ImageReader acquireLatestImage (khung cũ bị bỏ,
 * không xếp hàng), giới hạn fps xử lý, một Bitmap sống tại một thời điểm.
 * Screenshot lấy bản sao để khung mới không recycle bitmap đang nén JPEG.
 */
private class FrameStore {
    data class Frame(val bitmap: Bitmap, val seq: Long, val atMs: Long)

    private val lock = Object()
    private var latest: Bitmap? = null
    private var latestSeq = 0L
    private var latestAtMs = 0L
    private var lastProcessedAtMs = 0L
    private var processed = 0L
    private var droppedThrottle = 0L

    fun onImageAvailable(reader: ImageReader, minIntervalMs: Long) {
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            if (now - lastProcessedAtMs < minIntervalMs) {
                // Vẫn phải acquire+close để BufferQueue không kẹt, nhưng
                // không tốn CPU chuyển đổi khung sẽ bị bỏ.
                droppedThrottle++
                runCatching { reader.acquireLatestImage()?.close() }
                return
            }
            lastProcessedAtMs = now
        }
        var image: android.media.Image? = null
        try {
            image = reader.acquireLatestImage() ?: return
            val bitmap = imageToBitmap(image) ?: return
            synchronized(lock) {
                val old = latest
                latest = bitmap
                latestSeq++
                latestAtMs = SystemClock.elapsedRealtime()
                processed++
                old?.recycle()
                lock.notifyAll()
            }
        } catch (e: Exception) {
            Log.w(BG_TAG, "frame convert lỗi", e)
        } finally {
            runCatching { image?.close() }
        }
    }

    private fun imageToBitmap(image: android.media.Image): Bitmap? {
        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer ?: return null
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        if (pixelStride <= 0) return null
        val rowPadding = rowStride - pixelStride * image.width
        val paddedWidth = image.width + rowPadding / pixelStride
        val padded = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
        buffer.rewind()
        padded.copyPixelsFromBuffer(buffer)
        if (paddedWidth == image.width) return padded
        val cropped = Bitmap.createBitmap(padded, 0, 0, image.width, image.height)
        padded.recycle()
        return cropped
    }

    /** Chờ khung đủ tươi (tuổi <=1s) hoặc hết waitMs; trả bản sao bitmap. */
    fun awaitFrame(waitMs: Long): Frame? {
        val deadline = SystemClock.elapsedRealtime() + waitMs
        synchronized(lock) {
            while (true) {
                val bmp = latest
                val age = SystemClock.elapsedRealtime() - latestAtMs
                if (bmp != null && (age <= 1_000 || waitMs <= 0)) {
                    return Frame(bmp.copy(Bitmap.Config.ARGB_8888, false), latestSeq, latestAtMs)
                }
                val remain = deadline - SystemClock.elapsedRealtime()
                if (remain <= 0) {
                    return bmp?.let {
                        Frame(it.copy(Bitmap.Config.ARGB_8888, false), latestSeq, latestAtMs)
                    }
                }
                lock.wait(remain)
            }
        }
    }

    fun reset() {
        synchronized(lock) {
            latest?.recycle()
            latest = null
            latestSeq = 0
            latestAtMs = 0
            lastProcessedAtMs = 0
            lock.notifyAll()
        }
    }

    fun statusJson(nowMs: Long): JSONObject = synchronized(lock) {
        JSONObject().apply {
            put("seq", latestSeq)
            put("age_ms", if (latestAtMs > 0) nowMs - latestAtMs else JSONObject.NULL)
            put("width", latest?.width ?: 0)
            put("height", latest?.height ?: 0)
            put("processed", processed)
            put("dropped_throttle", droppedThrottle)
        }
    }
}

/** Đọc task theo display qua API ẩn, best-effort: không đọc được thì available=false, không đoán. */
private object TaskInspector {
    data class TaskSnap(
        val displayId: Int, val taskId: Int,
        val topPackage: String?, val basePackage: String?,
        val visible: Boolean?
    )

    data class Snapshot(val available: Boolean, val tasks: List<TaskSnap>) {
        val mainTopPackage: String?
            get() = tasks.firstOrNull { it.displayId == Display.DEFAULT_DISPLAY }?.topPackage

        /** true/false khi đọc được, null khi không có dữ liệu task đáng tin. */
        fun isOnDisplay(pkg: String, displayId: Int): Boolean? {
            if (!available) return null
            return tasks.any {
                it.displayId == displayId &&
                    (it.topPackage == pkg || it.basePackage == pkg) &&
                    it.visible != false
            }
        }
    }

    fun snapshot(context: Context): Snapshot {
        // Đường chính: IActivityTaskManager.getAllRootTaskInfos()
        HiddenApi.taskManager()?.let { atm ->
            val infos = HiddenApi.callNoArgOrInt(atm, "getAllRootTaskInfos")
                ?: HiddenApi.callNoArgOrInt(atm, "getAllTaskInfos")
            if (infos is List<*>) {
                return Snapshot(true, infos.mapNotNull { parseTask(it) })
            }
        }
        // Dự phòng: ActivityManager.getRunningTasks (shell thấy mọi task,
        // nhưng displayId là trường ẩn, ROM cũ có thể không có).
        try {
            val am = context.getSystemService(ActivityManager::class.java)
            @Suppress("DEPRECATION")
            val running = am?.getRunningTasks(50)
            if (!running.isNullOrEmpty()) {
                val tasks = running.mapNotNull { parseTask(it) }
                if (tasks.any { it.displayId >= 0 }) return Snapshot(true, tasks)
            }
        } catch (e: Exception) {
            Log.w(BG_TAG, "getRunningTasks lỗi", e)
        }
        return Snapshot(false, emptyList())
    }

    private fun parseTask(info: Any?): TaskSnap? {
        if (info == null) return null
        val displayId = intField(info, "displayId") ?: -1
        val taskId = intField(info, "taskId") ?: intField(info, "id") ?: -1
        val top = componentField(info, "topActivity")?.packageName
        val base = componentField(info, "baseActivity")?.packageName
        val visible = booleanField(info, "isVisible") ?: booleanField(info, "visible")
        if (top == null && base == null) return null
        return TaskSnap(displayId, taskId, top, base, visible)
    }

    private fun fieldValue(obj: Any, name: String): Any? = try {
        obj.javaClass.getField(name).get(obj)
    } catch (e: Exception) {
        null
    }

    private fun intField(obj: Any, name: String): Int? =
        (fieldValue(obj, name) as? Number)?.toInt()

    private fun booleanField(obj: Any, name: String): Boolean? =
        fieldValue(obj, name) as? Boolean

    private fun componentField(obj: Any, name: String): ComponentName? =
        fieldValue(obj, name) as? ComponentName
}

/**
 * Cầu reflection tới API ẩn của framework. Chỉ chạy trong helper shell
 * (app_process không bị greylist chặn như app thường; scrcpy/Shizuku dựa
 * vào đúng tính chất này). Mọi hàm trả null/false khi không khả thi.
 */
internal object HiddenApi {

    fun shellContext(): Context {
        val activityThreadClass = Class.forName("android.app.ActivityThread")
        val thread = activityThreadClass.getMethod("systemMain").invoke(null)
            ?: throw IllegalStateException("ActivityThread.systemMain() trả null")
        val system = activityThreadClass.getMethod("getSystemContext").invoke(thread) as Context
        // DisplayManager kiểm packageName phải khớp uid chủ display:
        // uid shell ↔ com.android.shell. Báo sai danh tính là bị từ chối
        // (bài học Mika ShellContext với uid root).
        return object : ContextWrapper(system) {
            override fun getPackageName(): String = "com.android.shell"
            override fun getOpPackageName(): String = "com.android.shell"
        }
    }

    fun displayManager(context: Context): DisplayManager {
        try {
            val ctor = DisplayManager::class.java
                .getDeclaredConstructor(Context::class.java)
            ctor.isAccessible = true
            return ctor.newInstance(context) as DisplayManager
        } catch (e: Exception) {
            Log.w(BG_TAG, "DisplayManager(Context) reflection lỗi, dùng getSystemService", e)
        }
        return context.getSystemService(DisplayManager::class.java)
            ?: throw IllegalStateException("Không lấy được DisplayManager")
    }

    fun serviceBinder(name: String): IBinder? = try {
        val sm = Class.forName("android.os.ServiceManager")
        sm.getMethod("getService", String::class.java).invoke(null, name) as? IBinder
    } catch (e: Exception) {
        Log.w(BG_TAG, "ServiceManager.getService($name) lỗi", e)
        null
    }

    fun asInterface(interfaceClassName: String, binder: IBinder): Any? = try {
        val stub = Class.forName("$interfaceClassName\$Stub")
        stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
    } catch (e: Exception) {
        Log.w(BG_TAG, "asInterface($interfaceClassName) lỗi", e)
        null
    }

    fun taskManager(): Any? =
        serviceBinder("activity_task")?.let { asInterface("android.app.IActivityTaskManager", it) }

    fun activityManager(): Any? =
        serviceBinder("activity")?.let { asInterface("android.app.IActivityManager", it) }

    /** Gọi method không tham số hoặc một int (vd getAllRootTaskInfos / getTasks(50)). */
    fun callNoArgOrInt(target: Any, methodName: String): Any? {
        val methods = target.javaClass.methods.filter { it.name == methodName }
        for (m in methods.sortedBy { it.parameterCount }) {
            try {
                return when {
                    m.parameterCount == 0 -> m.invoke(target)
                    m.parameterCount == 1 &&
                        (m.parameterTypes[0] == Int::class.javaPrimitiveType ||
                            m.parameterTypes[0] == Int::class.java) ->
                        m.invoke(target, 50)
                    else -> continue
                }
            } catch (e: Exception) {
                Log.w(BG_TAG, "$methodName qua reflection lỗi", BgHelperEngine.unwrap(e))
            }
        }
        return null
    }

    /**
     * Mở activity qua IActivityTaskManager.startActivity. Chữ ký đổi theo
     * bản Android (thêm callingFeatureId...), nên điền tham số theo kiểu:
     * String đầu = callingPackage shell, Intent/Bundle đúng chỗ, int cuối
     * = userId, còn lại null/0/false. Trả (ok, lỗi).
     */
    fun startActivityViaTaskManager(intent: Intent, options: Bundle): Pair<Boolean, String?> {
        val atm = taskManager() ?: return false to "không lấy được IActivityTaskManager"
        return invokeStartActivity(atm, listOf("startActivity"), intent, options)
    }

    fun startActivityViaActivityManager(intent: Intent, options: Bundle): Pair<Boolean, String?> {
        val am = activityManager() ?: return false to "không lấy được IActivityManager"
        return invokeStartActivity(
            am, listOf("startActivityAsUser", "startActivity"), intent, options
        )
    }

    private fun invokeStartActivity(
        target: Any, names: List<String>, intent: Intent, options: Bundle
    ): Pair<Boolean, String?> {
        var lastError: String? = null
        for (name in names) {
            val candidates = target.javaClass.methods
                .filter { it.name == name && it.parameterTypes.any { t -> t == Intent::class.java } }
                .sortedByDescending { it.parameterCount }
            for (method in candidates) {
                try {
                    val result = method.invoke(target, *fillStartArgs(method, intent, options))
                    val code = (result as? Number)?.toInt()
                    // ActivityManager.START_SUCCESS=0, START_TASK_TO_FRONT=2...;
                    // mã âm là lỗi (không thấy intent, bị chặn quyền...).
                    if (code == null || code >= 0) return true to null
                    lastError = "$name trả mã lỗi $code"
                } catch (e: Exception) {
                    val cause = BgHelperEngine.unwrap(e)
                    lastError = "$name: ${cause.javaClass.simpleName}: ${cause.message}"
                    Log.w(BG_TAG, "startActivity reflection lỗi", cause)
                }
            }
        }
        return false to (lastError ?: "không tìm thấy method startActivity phù hợp")
    }

    private fun fillStartArgs(method: Method, intent: Intent, options: Bundle): Array<Any?> {
        val types = method.parameterTypes
        var stringSeen = 0
        return Array(types.size) { i ->
            val t = types[i]
            when {
                t == Intent::class.java -> intent
                t == Bundle::class.java -> options
                t == String::class.java -> {
                    stringSeen++
                    if (stringSeen == 1) "com.android.shell" else null
                }
                t == Int::class.javaPrimitiveType || t == Int::class.java ->
                    // int cuối cùng thường là userId; user chính = 0 nên
                    // mọi int đều 0 là đúng cho cả requestCode/flags/userId.
                    0
                t == Boolean::class.javaPrimitiveType || t == Boolean::class.java -> false
                t == Long::class.javaPrimitiveType || t == Long::class.java -> 0L
                else -> null // IBinder/IApplicationThread/ProfilerInfo...
            }
        }
    }

    /**
     * Ẩn bàn phím của display nền (DISPLAY_IME_POLICY_HIDE=2 trong
     * WindowManager) để gõ chữ nền không bật IME lên màn hình chính.
     * Best-effort: ROM không cho thì báo ime_policy_hidden=false.
     */
    fun hideImeOnDisplay(displayId: Int): Boolean {
        return try {
            val wm = serviceBinder("window")
                ?.let { asInterface("android.view.IWindowManager", it) } ?: return false
            val method = wm.javaClass.methods.firstOrNull {
                it.name == "setDisplayImePolicy" && it.parameterCount == 2
            } ?: return false
            method.invoke(wm, displayId, 2)
            true
        } catch (e: Exception) {
            Log.w(BG_TAG, "setDisplayImePolicy lỗi", BgHelperEngine.unwrap(e))
            false
        }
    }
}
