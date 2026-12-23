package vn.motcham.dieukhien.bgdisplay

import android.os.Build
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * Màn hình ảo nền (bgdisplay) cho Một Chạm — kiểu Mika, viết sạch.
 *
 * Kiến trúc hai tiến trình:
 *  - App Một Chạm (uid thường): [BgDisplayManager] giữ API JSON công khai,
 *    đọc cây/chạm qua Trợ năng theo displayId ([BgAccessibilityPort]).
 *  - Tiến trình phụ danh tính shell (uid 2000) chạy bằng app_process từ
 *    chính APK này ([BgHelperMain]): tạo VirtualDisplay tin cậy, mở app lên
 *    display đó, giữ ImageReader khung hình. App thường không có
 *    ADD_TRUSTED_DISPLAY nên phần này bắt buộc ở phía shell.
 *
 * Kênh chính: stdin/stdout của tiến trình phụ, JSON từng dòng, mỗi dòng
 * bọc phong bì có MAC (xem [BgProtocol]). Bí mật một lần đi qua stdin,
 * không bao giờ nằm trên argv (argv ai cũng đọc được qua /proc).
 * Kênh dự phòng: Binder trao tay qua ContentProvider ([BgHandoffProvider])
 * khi bootstrap không giữ được pipe hai chiều.
 *
 * Cơ chế học từ Mika/scrcpy/Shizuku (Apache-2.0) và AOSP — xem NOTICE.md
 * trong thư mục này. Không bê nguyên code của dự án nào.
 */

const val BG_TAG = "MotChamBg"

/** Lỗi bgdisplay kèm mã máy đọc được + gợi ý sửa, coordinator map sang CommandException. */
class BgException(
    val errorCode: String,
    message: String,
    val suggestion: String? = null
) : Exception(message) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("error", message)
        put("error_code", errorCode)
        suggestion?.let { put("suggestion", it) }
    }
}

/** Đo ms từng khâu, ghi log và trả kèm kết quả JSON (tiêu chí <5s phải có số thật). */
class StageTimer(private val op: String) {
    private val startedAt = SystemClock.elapsedRealtime()
    private val stages = linkedMapOf<String, Long>()
    private var lastMark = startedAt

    fun mark(stage: String) {
        val now = SystemClock.elapsedRealtime()
        stages[stage] = now - lastMark
        lastMark = now
        Log.i(BG_TAG, "$op stage=$stage ms=${stages[stage]}")
    }

    fun totalMs(): Long = SystemClock.elapsedRealtime() - startedAt

    fun toJson(): JSONObject = JSONObject().apply {
        for ((k, v) in stages) put(k, v)
        put("total", totalMs())
    }
}

/** Cấu hình một phiên màn hình ảo. Coordinator truyền qua args JSON. */
data class BgDisplayConfig(
    /** 0 = helper tự lấy kích thước màn hình chính. */
    val width: Int = 0,
    val height: Int = 0,
    val densityDpi: Int = 0,
    /** Trần tuổi thọ tuyệt đối của display; hết là tự release + helper thoát. */
    val maxLifetimeMs: Long = 4 * 60 * 60_000L,
    /** Không heartbeat/lệnh nào trong khoảng này thì helper tự dọn và thoát. */
    val idleTimeoutMs: Long = 30 * 60_000L,
    /** Khung hình xử lý tối đa mỗi giây (giới hạn CPU/nhiệt). */
    val maxFrameFps: Int = 10
) {
    fun validated(): BgDisplayConfig = copy(
        width = width.coerceIn(0, 2160),
        height = height.coerceIn(0, 3840),
        densityDpi = densityDpi.coerceIn(0, 640),
        maxLifetimeMs = maxLifetimeMs.coerceIn(30_000L, 4 * 60 * 60_000L),
        idleTimeoutMs = idleTimeoutMs.coerceIn(15_000L, 30 * 60_000L),
        maxFrameFps = maxFrameFps.coerceIn(1, 30)
    )

    fun toJson(): JSONObject = JSONObject().apply {
        put("width", width); put("height", height); put("density_dpi", densityDpi)
        put("max_lifetime_ms", maxLifetimeMs); put("idle_timeout_ms", idleTimeoutMs)
        put("max_frame_fps", maxFrameFps)
    }

    companion object {
        fun fromJson(args: JSONObject?): BgDisplayConfig {
            if (args == null) return BgDisplayConfig().validated()
            return BgDisplayConfig(
                width = args.optInt("width", 0),
                height = args.optInt("height", 0),
                densityDpi = args.optInt("density_dpi", 0),
                maxLifetimeMs = args.optLong("max_lifetime_ms", 4 * 60 * 60_000L),
                idleTimeoutMs = args.optLong("idle_timeout_ms", 30 * 60_000L),
                maxFrameFps = args.optInt("max_frame_fps", 10)
            ).validated()
        }
    }
}

/**
 * Cờ VirtualDisplay. Giá trị lấy từ AOSP DisplayManager.java (Apache-2.0),
 * phần lớn là @hide nên không tham chiếu hằng SDK được — ghi số trực tiếp
 * kèm nguồn, có test tĩnh đối chiếu trong báo cáo A-bgdisplay.md.
 */
object BgDisplayFlags {
    const val PUBLIC = 1 shl 0
    const val PRESENTATION = 1 shl 1
    const val OWN_CONTENT_ONLY = 1 shl 3
    const val SUPPORTS_TOUCH = 1 shl 6
    const val ROTATES_WITH_CONTENT = 1 shl 7
    const val DESTROY_CONTENT_ON_REMOVAL = 1 shl 8
    const val SHOULD_SHOW_SYSTEM_DECORATIONS = 1 shl 9
    const val TRUSTED = 1 shl 10
    const val OWN_DISPLAY_GROUP = 1 shl 11
    const val ALWAYS_UNLOCKED = 1 shl 12
    const val TOUCH_FEEDBACK_DISABLED = 1 shl 13
    const val OWN_FOCUS = 1 shl 14
    const val DEVICE_DISPLAY_GROUP = 1 shl 15
    const val STEAL_TOP_FOCUS_DISABLED = 1 shl 16

    /** Mức tin cậy thực đạt được — báo rõ, không giả vờ FULL khi đã giảm cấp. */
    enum class Level { FULL_TRUSTED, TRUSTED_NO_ALWAYS_UNLOCKED, DEGRADED_UNTRUSTED, DEGRADED_PRIVATE }

    data class Attempt(val level: Level, val flags: Int, val note: String)

    /**
     * Thang thử theo API, đúng bộ cờ Mika dùng:
     *  - nền: PUBLIC|OWN_CONTENT_ONLY|SUPPORTS_TOUCH|ROTATES_WITH_CONTENT|
     *    DESTROY_CONTENT_ON_REMOVAL (DESTROY là chốt an toàn: gỡ display thì
     *    task bị hủy, không nhảy về màn hình chính của anh).
     *  - API 33+: TOUCH_FEEDBACK_DISABLED; tin cậy thêm
     *    TRUSTED|OWN_DISPLAY_GROUP|ALWAYS_UNLOCKED.
     *  - API 34+ tin cậy thêm OWN_FOCUS|STEAL_TOP_FOCUS_DISABLED
     *    (focus riêng, không cướp focus màn hình chính).
     * Thiếu ADD_TRUSTED_DISPLAY/ADD_ALWAYS_UNLOCKED_DISPLAY thì giảm cấp
     * từng nấc và ghi rõ mức đạt được trong status.
     */
    fun ladder(sdk: Int = Build.VERSION.SDK_INT): List<Attempt> {
        var base = PUBLIC or OWN_CONTENT_ONLY or SUPPORTS_TOUCH or
            ROTATES_WITH_CONTENT or DESTROY_CONTENT_ON_REMOVAL
        if (sdk >= 33) base = base or TOUCH_FEEDBACK_DISABLED

        val out = ArrayList<Attempt>()
        if (sdk >= 33) {
            var trusted = base or TRUSTED or OWN_DISPLAY_GROUP or ALWAYS_UNLOCKED
            if (sdk >= 34) trusted = trusted or OWN_FOCUS or STEAL_TOP_FOCUS_DISABLED
            out.add(Attempt(Level.FULL_TRUSTED, trusted,
                "tin cậy đầy đủ: focus riêng, luôn mở khóa, không cướp focus màn chính"))
            var noUnlock = base or TRUSTED or OWN_DISPLAY_GROUP
            if (sdk >= 34) noUnlock = noUnlock or OWN_FOCUS or STEAL_TOP_FOCUS_DISABLED
            out.add(Attempt(Level.TRUSTED_NO_ALWAYS_UNLOCKED, noUnlock,
                "tin cậy nhưng không ALWAYS_UNLOCKED (thiếu ADD_ALWAYS_UNLOCKED_DISPLAY?): " +
                    "máy khóa màn hình thì display nền có thể bị keyguard che"))
        }
        out.add(Attempt(Level.DEGRADED_UNTRUSTED, base,
            "KHÔNG tin cậy (thiếu ADD_TRUSTED_DISPLAY): focus dùng chung với màn chính, " +
                "mở app lên display có thể bị hệ thống từ chối"))
        out.add(Attempt(Level.DEGRADED_PRIVATE,
            OWN_CONTENT_ONLY or SUPPORTS_TOUCH or ROTATES_WITH_CONTENT or DESTROY_CONTENT_ON_REMOVAL,
            "display riêng tư tối thiểu: gần như chỉ hiện nội dung của chính tiến trình tạo, " +
                "không dùng để chạy app khác được"))
        return out
    }

    fun describe(flags: Int): JSONArray {
        val names = listOf(
            PUBLIC to "PUBLIC", PRESENTATION to "PRESENTATION",
            OWN_CONTENT_ONLY to "OWN_CONTENT_ONLY", SUPPORTS_TOUCH to "SUPPORTS_TOUCH",
            ROTATES_WITH_CONTENT to "ROTATES_WITH_CONTENT",
            DESTROY_CONTENT_ON_REMOVAL to "DESTROY_CONTENT_ON_REMOVAL",
            SHOULD_SHOW_SYSTEM_DECORATIONS to "SHOULD_SHOW_SYSTEM_DECORATIONS",
            TRUSTED to "TRUSTED", OWN_DISPLAY_GROUP to "OWN_DISPLAY_GROUP",
            ALWAYS_UNLOCKED to "ALWAYS_UNLOCKED",
            TOUCH_FEEDBACK_DISABLED to "TOUCH_FEEDBACK_DISABLED",
            OWN_FOCUS to "OWN_FOCUS", DEVICE_DISPLAY_GROUP to "DEVICE_DISPLAY_GROUP",
            STEAL_TOP_FOCUS_DISABLED to "STEAL_TOP_FOCUS_DISABLED"
        )
        return JSONArray().apply {
            for ((bit, name) in names) if (flags and bit != 0) put(name)
        }
    }
}

/** Tên lệnh JSON công khai coordinator nối vào CommandExecutor. */
object BgCommands {
    const val STATUS = "bg_status"
    const val OPEN_APP = "bg_open_app"
    const val READ_SCREEN = "bg_read_screen"
    const val TAP = "bg_tap"
    const val SCREENSHOT = "bg_screenshot"
    const val RELEASE = "bg_release"
    /** 6.16: chuoi buoc chay tai cho tren display nen (cay tro nang
     * + cho su kien), duong thao tac chinh; chup chi khi proof. */
    const val SEQUENCE = "bg_sequence"
    /** Phim am luong an: AudioManager tai cho, khong cham man chinh, khong chup. */
    const val KEY = "bg_key"
    /** 6.24: cai APK thang qua helper shell (pm install), khong hop thoai. */
    const val INSTALL_APK = "bg_install_apk"
    const val LOGCAT = "bg_logcat"
    /** 6.30: shell helper gioi han appops/pm/input/dumpsys/settings. */
    const val SHELL = "bg_shell"

    val ALL = listOf(STATUS, OPEN_APP, READ_SCREEN, TAP, SCREENSHOT, RELEASE, SEQUENCE, KEY, INSTALL_APK, LOGCAT, SHELL)

    /** Lệnh chỉ đọc (coordinator cho qua cả khi tạm dừng / không cần cổng nhạy cảm). */
    val READ_ONLY = setOf(STATUS, READ_SCREEN, SCREENSHOT, LOGCAT)

    fun schemaJson(): JSONObject = JSONObject().apply {
        put(STATUS, JSONObject()
            .put("args", "{ping?:bool}")
            .put("result", "trạng thái helper/display/health/timing, không bao giờ ném lỗi"))
        put(OPEN_APP, JSONObject()
            .put("args", "{package, component?, allow_move_from_main?:bool=false, " +
                "allow_self?:bool=false, wait_window_ms?:long=6000, deadline_ms?:long=15000, " +
                "width?,height?,density_dpi?,max_lifetime_ms?,idle_timeout_ms?}")
            .put("result", "{display_id, package, route, trust_level, main_display_top_before/after, " +
                "moved_from_main, window_seen, timing_ms}"))
        put(READ_SCREEN, JSONObject()
            .put("args", "{max_nodes?:int=300, deadline_ms?:long=5000}")
            .put("result", "cùng dạng read_screen {package, nodes:[{i,t,d,id,b,c,cls}], truncated} + display_id"))
        put(TAP, JSONObject()
            .put("args", "{x,y | text,exact? | index, duration_ms?:long, deadline_ms?:long=5000}")
            .put("result", "{display_id, x, y, matched?, timing_ms}"))
        put(SCREENSHOT, JSONObject()
            .put("args", "{quality?:int=70, scale?:double=0.6, crop?:{x,y,w,h}, " +
                "wait_frame_ms?:long=1500, deadline_ms?:long=8000}")
            .put("result", "{jpeg_base64, width, height, bytes, frame_age_ms, crop, display_id, timing_ms}"))
        put(SEQUENCE, JSONObject()
            .put("args", "{steps:[{cmd:wait_text|wait_absent|wait_package|wait_stable|" +
                "tap_text|tap_xy|tap_index|swipe|input_text|read_screen,...}], " +
                "max_duration_ms?:long=30000, return_tree?:bool=true, " +
                "max_nodes?:int=200, proof_screenshot?:bool=false}")
            .put("result", "{ok, steps:[{i,cmd,ok,ms,detail}], tree?, " +
                "screenshot_used, path, timing_ms}"))
        put(INSTALL_APK, JSONObject()
            .put("args", "{url, sha256, package, grant_overlay?:bool}")
            .put("result", "{installed, package, version_code, pm_output, timing_ms} cai thang an qua helper shell"))
        put(RELEASE, JSONObject()
            .put("args", "{stop_helper?:bool=false, deadline_ms?:long=5000}")
            .put("result", "{released, helper_stopped, timing_ms}"))
    }
}

internal fun JSONObject.putTiming(timer: StageTimer): JSONObject = apply {
    put("timing_ms", timer.toJson())
}
