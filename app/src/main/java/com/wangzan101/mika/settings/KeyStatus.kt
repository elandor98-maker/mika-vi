package com.wangzan101.mika.settings

import com.wangzan101.mika.core.model.ModelError

/**
 * Phòng AI v3.4 — cho người dùng NHÌN THẤY key: đang chạy hãng nào, key số mấy của hãng đó,
 * key nào hết lượt / chết. Mọi thứ ở đây đều là logic thuần (không Android, không IO) để test được;
 * phần ghi nhận lúc chạy nằm ở [ProviderStore] (lưu xuống đĩa) và [FailoverChatModel] (báo sự kiện).
 *
 * Key chỉ được nhận diện bằng SỐ THỨ TỰ trong hãng (1-based, đúng thứ tự đã lưu = thứ tự xoay vòng
 * của [ProviderStore.modelFor]); không nơi nào trong tính năng này ghi hay in ra giá trị key.
 */

/** Một mắt xích trong chuỗi dự phòng, nhìn từ phía người dùng: hãng nào, key số mấy, model nào. */
data class ServingLink(
    val providerId: String,
    /** Tên hiển thị của hãng, ví dụ "Gemini", "Groq". */
    val providerName: String,
    /** Số thứ tự của key trong hãng (1-based); 0 = mắt xích này không dùng key (hãng không cần key). */
    val keyIndex: Int,
    /** Hãng có tổng cộng bao nhiêu key đã lưu; 0 = không dùng key. */
    val keyCount: Int,
    val model: String,
) {
    /** "Gemini · key 3/10" — dùng trong thông báo chuyển key (vế "đã chuyển sang"). */
    fun shortText(): String =
        if (keyCount > 0 && keyIndex > 0) "$providerName · key $keyIndex/$keyCount" else providerName

    /** "Gemini · key 3/10 · gemini-3.8-flash" — dòng trạng thái trên màn hình trò chuyện. */
    fun statusText(): String =
        if (keyCount > 0 && keyIndex > 0) "$providerName · key $keyIndex/$keyCount · $model" else "$providerName · $model"

    /** "Gemini key 2" — vế "key vừa sập" trong thông báo chuyển key (không kèm /tổng số, theo đúng mẫu người dùng chốt). */
    fun fromText(): String =
        if (keyCount > 0 && keyIndex > 0) "$providerName key $keyIndex" else providerName
}

/** Trạng thái ghi nhận của MỘT key (theo số thứ tự trong hãng); lưu xuống đĩa cạnh file key. */
data class KeyLinkStatus(
    /** Lần gần nhất key này được gọi dùng (epoch ms); 0 = chưa từng. */
    val lastUsedAtMs: Long = 0L,
    /** Loại lỗi gần nhất (xem [keyErrorKind]); null = lần gần nhất chạy ngon / chưa lỗi. */
    val lastErrorKind: String? = null,
    /** Thời điểm lỗi gần nhất (epoch ms). */
    val lastErrorAtMs: Long = 0L,
    /** Bị bỏ qua (cooldown) đến thời điểm này (epoch ms); 0 = không bị bỏ qua. */
    val cooldownUntilMs: Long = 0L,
    /** Số lần key này chạy ngon / sập thật (chấm điểm chọn key, 26/12/2026). */
    val servedCount: Int = 0,
    val failCount: Int = 0,
    /** Tổng thời gian các lần chạy ngon (ms) để tính tốc độ trung bình. */
    val servedLatencyMs: Long = 0L,
    /** Lần kiểm tra nhà sống gần nhất (epoch ms); 0 = chưa kiểm, không được ghi là sẵn sàng. */
    val lastCheckedAtMs: Long = 0L,
    /** Đo từng nhà 3.50: ms tới chữ đầu / tới tool-call lượt gần nhất; -1/0 = chưa đo. */
    val lastFirstByteMs: Long = -1L,
    val lastToolCallMs: Long = 0L,
    /** 3.52: số lần stream/reasoning không ra tool-call + lần gần nhất — hạ xuống cuối hàng. */
    val noToolCount: Int = 0,
    val lastNoToolAtMs: Long = 0L,
)

/** Hạng khôn của model theo tên: Astra 6.3 > 6.2 > DeepSeek V4.1/V4 > Claude mạnh > còn lại. */
fun modelTierScore(model: String): Int {
    val m = model.lowercase()
    return when {
        "6.3" in m && "astra" in m -> 100
        "6.2" in m && "astra" in m -> 92
        "astra" in m -> 84
        "deepseek" in m && ("v4.1" in m || "v4-1" in m) -> 88
        "deepseek" in m && "v4" in m -> 84
        "claude" in m && ("opus" in m || "sonnet" in m) -> 86
        "claude" in m -> 70
        else -> 40
    }
}

/**
 * Điểm chọn key chạy trước (anh hỏi 26/12/2026: nhiều model sao biết key nào thông minh):
 * hạng model là nền, cộng tỉ lệ chạy ngon thật và tốc độ đo được; key chưa có lịch sử
 * giữ điểm nền để được thử, key sập nhiều/từ từ bị đẩy xuống cuối hàng (không loại bỏ).
 */
fun keyScore(status: KeyLinkStatus?, model: String): Double {
    // Xếp theo độ trễ lượt agent THẬT trước (27/12): nhà nhanh thắng nhà hạng cao mà ì.
    var score = modelTierScore(model) * 0.3
    val s = status ?: return score + 20.0 // chưa đo: giữa hàng để được thử
    val total = s.servedCount + s.failCount
    if (total > 0) score += (s.servedCount.toDouble() / total) * 40.0 - 20.0
    if (s.servedCount > 0) {
        val avgSec = s.servedLatencyMs.toDouble() / s.servedCount / 1000.0
        score += when {
            avgSec <= 5.0 -> 80.0
            avgSec <= 12.0 -> 55.0
            avgSec <= 30.0 -> 25.0
            avgSec <= 60.0 -> 0.0
            else -> -40.0
        }
    } else if (s.failCount > 0) score -= 30.0
    if (s.lastErrorKind == "Network" || s.lastErrorKind == "StreamCut") score -= 25.0
    // 3.52: nhà stream reasoning không ra tool-call bị hạ mạnh; ra tool-call nhanh lên đầu.
    if (s.noToolCount > 0) score -= minOf(50.0, s.noToolCount * 10.0)
    if (s.lastNoToolAtMs > 0 && System.currentTimeMillis() - s.lastNoToolAtMs < 1_800_000L) score -= 70.0
    if (s.lastToolCallMs in 1..10_000L) score += 40.0 else if (s.lastToolCallMs in 10_001..20_000L) score += 20.0
    if (s.lastErrorKind == "Auth" || s.lastErrorKind == "SignInExpired") score -= 200.0
    return score
}

/** Tên ngắn của một lỗi mô hình để lưu vào [KeyLinkStatus.lastErrorKind]; lỗi lạ gom vào "Other". */
fun keyErrorKind(e: ModelError): String = when (e) {
    is ModelError.RateLimited -> "RateLimited"
    is ModelError.QuotaExceeded -> "QuotaExceeded"
    is ModelError.DailyBudgetExceeded -> "DailyBudgetExceeded"
    is ModelError.ChatGptLimitReached -> "ChatGptLimitReached"
    is ModelError.Auth -> "Auth"
    is ModelError.SignInExpired -> "SignInExpired"
    is ModelError.ModelNotFound -> "ModelNotFound"
    is ModelError.ModelNotAvailable -> "ModelNotAvailable"
    is ModelError.ContextTooLong -> "ContextTooLong"
    is ModelError.Server -> "Server"
    is ModelError.Upstream -> "Upstream"
    is ModelError.Network -> "Network"
    is ModelError.StreamCut -> "StreamCut"
    else -> "Other"
}

/** Các lỗi tính là "hết lượt theo ngày": mở lại khi hạn mức ngày reset (~15:00 giờ Việt Nam). */
private val DAILY_KINDS = setOf("QuotaExceeded", "DailyBudgetExceeded", "ChatGptLimitReached")

/**
 * Câu thông báo khi chuỗi dự phòng chuyển mắt xích GIỮA một lượt chạy vì key hết lượt / key chết.
 * Luôn có cả TÊN HÃNG lẫn SỐ THỨ TỰ KEY ở hai vế (người dùng chốt 2026-11-12 00:00), ví dụ:
 * "Gemini key 2 hết lượt → đã chuyển sang Groq · key 1/9".
 * Trả về null khi không cần thông báo: lỗi không thuộc hai nhóm trên, hoặc "chuyển" về đúng key cũ.
 */
fun failoverNoticeText(from: ServingLink, to: ServingLink, error: ModelError): String? {
    if (from.providerId == to.providerId && from.keyIndex == to.keyIndex) return null
    return when (keyErrorKind(error)) {
        "RateLimited", "QuotaExceeded", "DailyBudgetExceeded", "ChatGptLimitReached" ->
            "${from.fromText()} hết lượt → đã chuyển sang ${to.shortText()}"
        "Auth", "SignInExpired" ->
            "${from.fromText()} lỗi xác thực (key chết) → đã bỏ qua, chuyển sang ${to.shortText()}"
        else -> null
    }
}

/** Bốn trạng thái hiển thị của một key trong Cài đặt. */
enum class KeyChip { Serving, Ready, Cooldown, AuthError }

/** Chip đã dịch sẵn sang tiếng Việt: [label] là chữ trên chip, [hint] là dòng gợi ý nhỏ kèm theo (nếu có). */
data class KeyChipUi(val chip: KeyChip, val label: String, val hint: String? = null)

/**
 * Ánh xạ thuần: trạng thái đã ghi của một key + có phải key đang chạy + thời gian hiện tại → chip.
 * Key đang chạy thắng mọi thứ; key chết (lỗi xác thực) đứng trên "hết lượt" vì thay key mới là việc cần làm.
 */
fun keyChipUi(status: KeyLinkStatus?, isServing: Boolean, nowMs: Long, dailyResetHint: String = "mở lại ~15:00"): KeyChipUi {
    if (isServing) return KeyChipUi(KeyChip.Serving, "Đang dùng")
    val s = status ?: return KeyChipUi(KeyChip.Ready, "Chưa kiểm")
    if (s.lastCheckedAtMs <= 0L && s.lastErrorKind == null && s.servedCount == 0) {
        return KeyChipUi(KeyChip.Ready, "Chưa kiểm")
    }
    if (s.lastErrorKind == "Auth" || s.lastErrorKind == "SignInExpired") {
        return KeyChipUi(KeyChip.AuthError, "Lỗi xác thực", "key chết — hãy thay key mới")
    }
    if (s.cooldownUntilMs > nowMs && s.lastErrorKind != null) {
        val hint = if (s.lastErrorKind in DAILY_KINDS) {
            // Giờ reset lượt ngày theo TỪNG hãng (v3.5-C): nơi gọi truyền vào; mặc định giữ lệ cũ ~15:00
            dailyResetHint
        } else {
            val remainMs = s.cooldownUntilMs - nowMs
            "tự thử lại sau ~${(remainMs + 999L) / 1_000L} giây"
        }
        return KeyChipUi(KeyChip.Cooldown, "Hết lượt", hint)
    }
    return KeyChipUi(KeyChip.Ready, "Sống")
}

/** Đuôi key để hiển thị (chỉ 4 ký tự cuối); key ngắn hơn thì hiện nguyên nhưng vẫn có dấu "…" báo là bản che. */
fun keyTail(key: String): String = "…" + key.takeLast(4)

/** Một dòng key trong trang chi tiết nhà cung cấp: số thứ tự, đuôi đã che, chip trạng thái. */
data class KeyRowUi(val index: Int, val tail: String, val chip: KeyChipUi)

/**
 * Một mắt xích sập vì [e] thì bị bỏ qua bao lâu (ms). Bảng này là NGUỒN DUY NHẤT: [FailoverChatModel]
 * dùng khi đánh dấu mắt xích lúc chạy, [ProviderStore] dùng khi ghi kết quả kiểm tra key trước
 * (v3.5) — hai nơi phải ra cùng một con số, nếu không chip trong Cài đặt sẽ nói khác với hành vi thật.
 * Anh chốt 20:29 23/12/2026: rớt phiên là xoay key kia ngay, hết key vòng lại thử tiếp sau
 * VÀI GIÂY — tuyệt đối không chờ 1 phút hay lâu hơn. Trần cứng MỌI loại lỗi là
 * [MAX_KEY_COOLDOWN_MS] = 5 giây, kể cả khi trạm trả Retry-After 44 phút.
 */
const val MAX_KEY_COOLDOWN_MS = 5_000L

fun keyCooldownMs(e: ModelError): Long = when (e) {
    // Retry-After của trạm trung gian có khi 44 phút: tin tuyệt đối là app im lặng cả giờ.
    // Kẹp trần 5 giây (anh chốt 20:29 23/12/2026) — xoay key kia ngay, hết key vòng lại
    // sau vài giây; vẫn bị giới hạn thì vòng tiếp, không ngủ chờ.
    is ModelError.RateLimited -> (e.retryAfterMs ?: 3_000L).coerceIn(500L, MAX_KEY_COOLDOWN_MS)
    is ModelError.QuotaExceeded, is ModelError.DailyBudgetExceeded, is ModelError.ChatGptLimitReached,
    is ModelError.Auth, is ModelError.SignInExpired, is ModelError.ModelNotFound, is ModelError.ModelNotAvailable,
    is ModelError.ToolsUnsupported, is ModelError.ReasoningEffortRejected -> MAX_KEY_COOLDOWN_MS
    // Ngữ cảnh quá dài: tầng gọi nén xong gửi lại ngay, không bắt mắt xích chờ cooldown.
    is ModelError.ContextTooLong -> 0L
    else -> 2_000L
}

/**
 * Cổng của một mắt xích nhìn từ trạng thái key ĐÃ LƯU (v3.5): chuỗi dự phòng xếp thứ tự thử theo cổng này —
 * [Ready] thử trước, [Cooling] thử sau khi các mắt xích sẵn sàng đã trượt hết, [Dead] bỏ qua hẳn
 * (chỉ được mở lại khi kiểm tra trước xác nhận key sống lại, hoặc người dùng dán key mới thay cả danh sách).
 */
enum class LinkGate { Ready, Cooling, Dead }

/** Ánh xạ thuần: trạng thái đã lưu của một key + mốc hiện tại → cổng của mắt xích tương ứng. */
fun linkGateOf(status: KeyLinkStatus?, nowMs: Long): LinkGate = when {
    // Chỉ nhà preflight Sống (đã kiểm, không lỗi) mới đi đầu; chưa kiểm để sau,
    // hết lượt/cooldown sau nữa, chết xác thực loại hẳn (27/12/2026).
    status == null -> LinkGate.Cooling
    status.lastErrorKind == "Auth" || status.lastErrorKind == "SignInExpired" -> LinkGate.Dead
    status.cooldownUntilMs > nowMs -> LinkGate.Cooling
    status.lastCheckedAtMs > 0L && status.lastErrorKind == null -> LinkGate.Ready
    status.servedCount > 0 && status.lastErrorKind == null -> LinkGate.Ready
    else -> LinkGate.Cooling
}

/**
 * Nhóm lỗi để chuỗi dự phòng quyết định DỪNG hay CHỜ VÒNG LẠI khi mọi mắt xích đều trượt (v3.5):
 * [Temporary] = chỉ bị chặn tạm thời (giới hạn theo phút, máy chủ, mạng, đứt truyền) — chờ rồi vòng lại;
 * [AuthDead] = key chết thật; [DailyUsed] = hết lượt theo ngày; [OtherPermanent] = lỗi cấu hình/model,
 * chờ cũng không hết.
 */
enum class FailureClass { Temporary, AuthDead, DailyUsed, OtherPermanent }

/** Ánh xạ thuần một lỗi mô hình → [FailureClass]. Chỉ các lỗi đáng chuyển nhà mới tới được bước phân loại này. */
fun failureClassOf(e: ModelError): FailureClass = when (e) {
    is ModelError.Auth, is ModelError.SignInExpired -> FailureClass.AuthDead
    is ModelError.QuotaExceeded, is ModelError.DailyBudgetExceeded, is ModelError.ChatGptLimitReached -> FailureClass.DailyUsed
    // Phòng AI 3.12: model không tồn tại / mức suy luận bị từ chối là lỗi CẤU HÌNH vĩnh viễn
    // của mắt xích đó — chờ cooldown hay dựng lại chuỗi y hệt không bao giờ hết. Mắt xích khác
    // còn cứu được thì vẫn xoay sang; mọi mắt xích còn lại đều vậy thì chuỗi ném lỗi rõ ràng
    // thay vì vòng chờ vô hạn (xem FailoverChatModel.Aggregate.Permanent).
    is ModelError.ModelNotFound, is ModelError.ReasoningEffortRejected -> FailureClass.OtherPermanent
    // Còn lại (giới hạn theo phút, máy chủ, mạng, đứt truyền, thượng nguồn, model không có
    // quyền, ngữ cảnh quá dài, phản hồi hỏng, proxy...) đều là TẠM THỜI theo nghĩa
    // vận hành của Phòng AI (anh chốt 23/12/2026): chờ cooldown, xoay key/nhà khác, dựng lại
    // chuỗi từ cấu hình mới nhất rồi thử tiếp vô hạn — tuyệt đối không ném lỗi dừng tác vụ
    // chờ người dùng bấm Tiếp tục/Bắt đầu lại.
    else -> FailureClass.Temporary
}
