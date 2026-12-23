package vn.motcham.dieukhien

import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log
import org.json.JSONObject
import vn.motcham.dieukhien.bgdisplay.BgException
import vn.motcham.dieukhien.bgdisplay.BgWirelessBootstrap
import java.util.concurrent.Executors

/**
 * Tự ghép nội bộ một nút kiểu Mika (anh chốt 23:14 ngày 17/12/2026):
 * anh bấm "Bật chạy ẩn" một lần trong Một Chạm, app tự mở Cài đặt
 * Gỡ lỗi Wi-Fi bằng Trợ năng, tự bấm ghép bằng mã, tự đọc mã ngay
 * trên máy, ghép SPAKE2 nội bộ với chính máy, cấp
 * WRITE_SECURE_SETTINGS cho chính app, tắt Gỡ lỗi Wi-Fi kiểm chứng.
 *
 * Mã ghép chỉ sống trong bộ nhớ tiến trình app trong lúc ghép:
 * không log, không relay, không chat, Muse không bao giờ thấy mã.
 * Trạng thái báo ra chỉ gồm đạt/chưa + khâu + số đo, không kèm mã.
 *
 * Trước khi chạm màn hình chính: thông báo trước 5 giây trên bảng
 * chỉ báo để anh dừng tay (luật 22:58).
 */

/** Lỗi hiện cho anh: một dòng tiếng Việt ngắn, không chữ kỹ thuật. */
fun friendlyBgError(e: Throwable): String {
    val m = (e.message ?: "").lowercase()
    return when {
        "mã" in m && ("sai" in m || "không đúng" in m) -> "Mã chưa đúng, anh nhập lại"
        "cổng" in m || "port" in m -> "Cổng chưa đúng, anh kiểm lại"
        "timeout" in m || "hết giờ" in m || "timed out" in m -> "Chờ lâu chưa ghép được, anh thử lại"
        "connect" in m || "refused" in m || "unreachable" in m -> "Chưa nối được, kiểm Gỡ lỗi Wi-Fi còn mở"
        else -> "Ghép chưa được, anh thử lại"
    }
}

object SelfPairing {
    private const val TAG = "MotChamSelfPair"
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "mot-cham-self-pair").apply { isDaemon = true }
    }

    @Volatile private var running = false
    @Volatile private var cancelRequested = false
    @Volatile private var stage = "idle"
    @Volatile private var detail = "Chưa bật chạy ẩn"
    @Volatile private var lastError: String? = null
    @Volatile private var lastErrorCode: String? = null
    @Volatile private var lastSuggestion: String? = null
    @Volatile private var touchedWireless = false
    @Volatile private var startedAtMs = 0L
    @Volatile private var finishedAtMs = 0L
    @Volatile private var wifiOffVerified: Boolean? = null

    fun isRunning(): Boolean = running

    /** Dừng luồng tự ghép đang chạy (kiểm tra ở mỗi vòng cuộn/chờ). */
    fun cancel(): JSONObject {
        cancelRequested = true
        return statusJson().put("cancel_requested", true)
    }

    fun statusText(): String = when {
        running -> "Chạy ẩn: đang $detail"
        stage == "done" -> "Chạy ẩn: đã sẵn sàng ✓"
        stage == "error" -> "Chạy ẩn: chưa được, anh thử lại"
        else -> "Chạy ẩn: chưa bật"
    }

    fun statusJson(): JSONObject = JSONObject().apply {
        put("running", running)
        put("stage", stage)
        put("detail", detail)
        put("last_error", lastError ?: JSONObject.NULL)
        put("last_error_code", lastErrorCode ?: JSONObject.NULL)
        put("last_suggestion", lastSuggestion ?: JSONObject.NULL)
        put("started_at_ms", startedAtMs)
        put("finished_at_ms", finishedAtMs)
        put("wifi_off_verified", wifiOffVerified ?: JSONObject.NULL)
    }

    /**
     * Bắt đầu luồng tự ghép ở luồng nền. Trả trạng thái ngay; người
     * gọi poll [statusJson] hoặc xem dòng trạng thái trong app.
     */
    @Synchronized
    fun start(context: Context, bootstrap: BgWirelessBootstrap): JSONObject {
        if (running) return statusJson().put("already_running", true)
        cancelRequested = false
        running = true
        stage = "announce"
        detail = "thông báo trước 5 giây"
        lastError = null
        lastErrorCode = null
        lastSuggestion = null
        touchedWireless = false
        wifiOffVerified = null
        startedAtMs = System.currentTimeMillis()
        finishedAtMs = 0L
        val appContext = context.applicationContext
        executor.execute {
            try {
                runFlow(appContext, bootstrap)
                stage = "done"
                detail = "đã ghép + cấp quyền + tắt gỡ lỗi"
                ControlIndicator.onAnnounceDone("Chạy ẩn đã sẵn sàng")
            } catch (e: Exception) {
                val failedStage = stage
                // Dọn an toàn trước khi báo lỗi: đóng hộp ghép + tắt
                // Gỡ lỗi Wi-Fi kiểm chứng, không để cổng debug mở.
                runCatching { cleanupAfterFailure(appContext, bootstrap) }
                stage = "error"
                lastError = e.message ?: e.javaClass.simpleName
                lastErrorCode = (e as? BgException)?.errorCode
                lastSuggestion = (e as? BgException)?.suggestion
                detail = "kẹt ở khâu $failedStage"
                Log.w(TAG, "tự ghép lỗi ở khâu $failedStage: ${e.message}")
                ControlIndicator.onAnnounceDone("Chạy ẩn chưa được, xem trong Một Chạm")
            } finally {
                running = false
                finishedAtMs = System.currentTimeMillis()
            }
        }
        return statusJson().put("started", true)
    }

    private fun runFlow(context: Context, bootstrap: BgWirelessBootstrap) {
        val svc = ControlAccessibilityService.instance
            ?: throw BgException(
                "ACCESSIBILITY_OFF",
                "Trợ năng Một Chạm chưa bật nên app chưa tự điều hướng Cài đặt được",
                "Bật Trợ năng trong Một Chạm rồi bấm Bật chạy ẩn lại"
            )

        if (bootstrap.isPaired && bootstrap.debugging.hasWriteSecureSettings()) {
            stage = "already_ready"
            detail = "đã ghép và đã có quyền tự bật/tắt gỡ lỗi"
            wifiOffVerified = bootstrap.turnOffAndVerify()
            if (wifiOffVerified != true) {
                throw BgException(
                    "WIFI_OFF_UNVERIFIED",
                    "Đã ghép + có quyền nhưng chưa kiểm chứng được Gỡ lỗi Wi-Fi đã tắt",
                    "Kiểm tra tay công tắc Gỡ lỗi Wi-Fi trong Cài đặt và tắt giúp em lần này"
                )
            }
            return
        }

        // Luật 22:58: thông báo trước 5 giây để anh dừng tay.
        ControlIndicator.onAnnounce(
            context,
            "Bật chạy ẩn: tự ghép trên máy",
            "5 giây nữa em mở Cài đặt Gỡ lỗi Wi-Fi, anh dừng tay giúp em",
            5
        )
        Thread.sleep(5_000)
        ensureNotPaused(context)

        stage = "open_developer_settings"
        detail = "mở Tùy chọn nhà phát triển"
        context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        svc.waitForegroundPackage(10_000) { pkg ->
            pkg.contains("settings", ignoreCase = true) ||
                pkg.startsWith("com.miui.")
        } ?: throw BgException(
            "SETTINGS_NOT_OPEN",
            "Mở Tùy chọn nhà phát triển không lên màn hình",
            "HyperOS có thể chưa bật Tùy chọn nhà phát triển; bật trong " +
                "Giới thiệu điện thoại rồi bấm Bật chạy ẩn lại"
        )
        Thread.sleep(800)

        stage = "open_wireless_debugging"
        detail = "mở mục Gỡ lỗi Wi-Fi"
        if (!isOnWirelessDebuggingScreen(svc)) {
            if (!tapWirelessDebuggingItem(context, svc)) {
                throw BgException(
                    "WIRELESS_ITEM_NOT_FOUND",
                    "Không thấy mục Gỡ lỗi Wi-Fi trong Tùy chọn nhà phát triển",
                    "Cuộn kiểm tra tay mục Gỡ lỗi Wi-Fi còn đó không, rồi bấm lại"
                )
            }
            waitUntil(10_000) { isOnWirelessDebuggingScreen(svc) }
                ?: throw BgException(
                    "WIRELESS_SCREEN_NOT_OPEN",
                    "Bấm mục Gỡ lỗi Wi-Fi nhưng màn hình chưa chuyển",
                    "Thử bấm Bật chạy ẩn lại; HyperOS có thể hiện hộp xác nhận"
                )
        }

        ensureNotPaused(context)
        stage = "enable_wireless_debugging"
        detail = "bật Gỡ lỗi Wi-Fi"
        touchedWireless = true
        enableWirelessDebugging(svc, bootstrap)
        ensureNotPaused(context)

        if (!bootstrap.isPaired) {
            stage = "open_pairing_dialog"
            detail = "mở hộp ghép bằng mã"
            if (svc.pairingCodeOnScreen() == null) {
                val tapped = svc.tapTextAny(
                    listOf(
                        "Ghép nối thiết bị bằng mã ghép nối",
                        "Ghép nối thiết bị bằng mã kết nối",
                        "Ghép bằng mã ghép nối",
                        "Ghép bằng mã kết nối",
                        "Pair device with pairing code",
                        "Pair with pairing code"
                    )
                )
                if (!tapped) {
                    throw BgException(
                        "PAIRING_ITEM_NOT_FOUND",
                        "Không thấy mục ghép bằng mã trên màn Gỡ lỗi Wi-Fi",
                        "Gỡ lỗi Wi-Fi phải bật thật mới hiện mục ghép; kiểm tra công tắc"
                    )
                }
            }
            stage = "read_code_on_device"
            detail = "đọc mã ngay trên máy"
            // Mã chỉ tồn tại trong biến cục bộ này và trong bộ nhớ app.
            var code: String? = null
            waitUntil(15_000) {
                code = svc.pairingCodeOnScreen()
                code != null
            } ?: throw BgException(
                "PAIRING_CODE_NOT_READ",
                "Hộp ghép đã mở nhưng app chưa đọc được mã trên máy",
                "Giữ nguyên hộp ghép, bấm Bật chạy ẩn lại; không gửi mã qua chat"
            )
            stage = "pair_spake2"
            detail = "ghép SPAKE2 nội bộ"
            try {
                bootstrap.pairWithCodeOnDevice(code!!)
            } finally {
                code = null
            }
        }

        if (!bootstrap.debugging.hasWriteSecureSettings()) {
            stage = "grant_write_secure_settings"
            detail = "cấp quyền tự bật/tắt gỡ lỗi"
            bootstrap.grantWriteSecureSettingsViaAdb()
        }

        stage = "dismiss_and_turn_off"
        detail = "đóng hộp ghép, tắt gỡ lỗi kiểm chứng"
        tapExactAny(svc, listOf("Hủy", "Huỷ", "Hủy bỏ", "Đóng", "Cancel", "Close"))
        Thread.sleep(400)
        wifiOffVerified = bootstrap.turnOffAndVerify()
        if (wifiOffVerified != true) {
            throw BgException(
                "WIFI_OFF_UNVERIFIED",
                "Đã ghép + cấp quyền nhưng chưa kiểm chứng được Gỡ lỗi Wi-Fi đã tắt",
                "Kiểm tra tay công tắc Gỡ lỗi Wi-Fi trong Cài đặt và tắt giúp em lần này"
            )
        }
        // Trả màn hình về Một Chạm cho anh thấy trạng thái sẵn sàng.
        runCatching {
            context.startActivity(
                context.packageManager.getLaunchIntentForPackage(context.packageName)
                    .addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP
                    )
            )
        }
    }

    private fun isOnWirelessDebuggingScreen(
        svc: ControlAccessibilityService
    ): Boolean = svc.screenContainsAny(
        listOf(
            "Ghép nối thiết bị bằng mã",
            "Pair device with pairing code",
            "Pair with pairing code",
            "Mã ghép nối Wi-Fi", "Mã kết nối Wi-Fi"
        )
    )

    private fun tapWirelessDebuggingItem(
        context: Context,
        svc: ControlAccessibilityService
    ): Boolean {
        val labels = listOf(
            "Gỡ lỗi qua Wi-Fi", "Gỡ lỗi Wi-Fi", "Gỡ lỗi không dây",
            "Wireless debugging"
        )
        // 6.3 sửa lỗi 6.2 cuộn xuống mãi: về đầu trang trước, tìm
        // đúng nhãn, trần cuộn hai chiều, hết trang dừng báo rõ.
        val result = WirelessNavigator.search(
            isPresent = { svc.screenContainsAny(labels) },
            fingerprint = { svc.screenFingerprint() },
            scroll = { dir -> svc.scrollOnce(dir) },
            tap = { svc.tapTextAny(labels) },
            cancelled = {
                cancelRequested || ControlIndicator.isPaused(context)
            }
        )
        Log.i(
            TAG,
            "tìm mục Gỡ lỗi Wi-Fi: ${result.outcome} " +
                "cuộn lên ${result.scrollsUp}, xuống ${result.scrollsDown}"
        )
        if (result.outcome == WirelessNavigator.Outcome.CANCELLED) {
            throw BgException(
                "SELF_PAIR_CANCELLED",
                "Luồng tự ghép đã được dừng theo lệnh/tạm dừng",
                "Anh bấm Bật chạy ẩn lại khi sẵn sàng"
            )
        }
        return result.outcome == WirelessNavigator.Outcome.FOUND
    }

    private fun enableWirelessDebugging(
        svc: ControlAccessibilityService,
        bootstrap: BgWirelessBootstrap
    ) {
        if (bootstrap.debugging.isEnabled() == true) return
        // Bấm công tắc; HyperOS có thể hỏi xác nhận mạng lần đầu.
        repeat(4) {
            if (bootstrap.debugging.isEnabled() == true) return
            svc.tapUncheckedSwitchNearText(WIRELESS_LABELS)
            Thread.sleep(700)
            if (bootstrap.debugging.isEnabled() == true) return
            // Chỉ xác nhận khi đúng hộp hỏi mạng của Gỡ lỗi Wi-Fi đang
            // hiện trong Settings, khớp đúng chữ — không bấm OK/Bật mù.
            val confirmMarkers = listOf(
                "Cho phép gỡ lỗi", "Allow wireless debugging",
                "Allow debugging", "mạng này", "this network"
            )
            if (svc.screenContainsAny(confirmMarkers)) {
                tapExactAny(
                    svc,
                    listOf(
                        "Luôn cho phép", "Cho phép",
                        "Allow always", "Allow"
                    )
                )
            }
            Thread.sleep(700)
        }
        waitUntil(10_000) { bootstrap.debugging.isEnabled() == true }
            ?: throw BgException(
                "WIRELESS_ENABLE_FAILED",
                "Bấm công tắc rồi mà Gỡ lỗi Wi-Fi chưa bật thật",
                "HyperOS có thể đòi xác nhận tay lần đầu trên Wi-Fi này; " +
                    "anh bật tay một lần rồi bấm Bật chạy ẩn lại"
            )
    }

    private fun ensureNotPaused(context: Context) {
        if (ControlIndicator.isPaused(context)) {
            throw BgException(
                "PAUSED_BY_USER",
                "Anh đang tạm dừng nên em không chạm màn hình tiếp",
                "Anh bấm Tiếp tục rồi bấm Bật chạy ẩn lại"
            )
        }
    }

    private fun tapExactAny(
        svc: ControlAccessibilityService,
        labels: List<String>
    ): Boolean {
        for (label in labels) {
            if (runCatching { svc.tapText(label, exact = true) }.isSuccess) {
                return true
            }
        }
        return false
    }

    /**
     * Lỗi giữa luồng: đóng hộp ghép, tắt Gỡ lỗi Wi-Fi và kiểm chứng.
     * Chưa có WRITE_SECURE_SETTINGS thì tắt bằng chính công tắc trên
     * màn hình; có rồi thì ghi setting + kiểm chứng như đường chính.
     */
    private fun cleanupAfterFailure(
        context: Context,
        bootstrap: BgWirelessBootstrap
    ) {
        val svc = ControlAccessibilityService.instance
        if (!touchedWireless) {
            // Chưa chạm gỡ lỗi nhưng có thể đang ở cuối trang Cài đặt:
            // vẫn đưa màn hình về Một Chạm an toàn cho anh.
            runCatching {
                context.startActivity(
                    context.packageManager.getLaunchIntentForPackage(context.packageName)
                        .addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_CLEAR_TOP
                        )
                )
            }
            return
        }
        if (svc != null) {
            tapExactAny(
                svc,
                listOf("Hủy", "Huỷ", "Hủy bỏ", "Đóng", "Cancel", "Close")
            )
            Thread.sleep(400)
        }
        wifiOffVerified = if (bootstrap.debugging.hasWriteSecureSettings()) {
            bootstrap.turnOffAndVerify()
        } else if (bootstrap.debugging.isEnabled() == false) {
            true
        } else {
            svc?.tapCheckedSwitchNearText(WIRELESS_LABELS)
            waitUntil(5_000) {
                bootstrap.debugging.isEnabled() == false
            } == true
        }
        runCatching {
            context.startActivity(
                context.packageManager.getLaunchIntentForPackage(context.packageName)
                    .addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP
                    )
            )
        }
    }

    private val WIRELESS_LABELS = listOf(
        "Sử dụng Gỡ lỗi Wi-Fi", "Gỡ lỗi qua Wi-Fi", "Gỡ lỗi Wi-Fi",
        "Gỡ lỗi không dây", "Use wireless debugging", "Wireless debugging"
    )

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (runCatching { condition() }.getOrDefault(false)) return true
            Thread.sleep(250)
        }
        return if (runCatching { condition() }.getOrDefault(false)) true else null
    }
}
