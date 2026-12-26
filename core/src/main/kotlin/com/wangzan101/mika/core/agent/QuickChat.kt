package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.cap.phone.PHONE
import com.wangzan101.mika.core.cap.root.ROOT
import com.wangzan101.mika.core.cap.sandbox.SANDBOX

/** Việc người dùng vừa giao thuộc loại nào — quyết định đi đường nào (xem [QuickChat] và AgentLoop). */
enum class TaskKind {
    /** Việc phải đụng vào điện thoại/ứng dụng: mở, bật, tắt, gửi, gọi, chạm… — vòng lặp đầy đủ, đủ công cụ. */
    PhoneAction,

    /** Câu hỏi cần dữ kiện tươi (giá cả, thời tiết, tin tức…): vòng lặp đầy đủ nhưng KHÔNG phát công cụ điện thoại/sandbox. */
    LiveInfo,

    /** Câu hỏi thường, trả lời thẳng được: đường chat nhanh — đúng một lần gọi model, không công cụ nào. */
    Plain,
}

/**
 * Phân loại việc bằng dấu hiệu trong chính câu nói (tiếng Việt + tiếng Anh), KHÔNG gọi model —
 * gọi model để phân loại còn tốn thêm một lượt, mất ý nghĩa tăng tốc. Danh sách dấu hiệu để hết
 * ở đây, một chỗ duy nhất, để dễ rà soát và bổ sung.
 *
 * Nguyên tắc bảo thủ: thà chạy vòng lặp đầy đủ (chậm mà đúng) còn hơn đi đường nhanh mà thiếu tay chân.
 * - Câu «làm sao / cách …» là hỏi CÁCH làm → coi là câu hỏi thường (trả lời bằng chữ), trừ khi có ý nhờ làm hộ rõ ràng.
 * - Có bất kỳ dấu hiệu hành động nào lên điện thoại/ứng dụng → [TaskKind.PhoneAction].
 * - Cần dữ kiện tươi (giá, thời tiết, tin…) → [TaskKind.LiveInfo]: đường nhanh không có công cụ tra cứu,
 *   trả lời bừa sẽ sai; vòng lặp đầy đủ với bộ công cụ rút gọn vẫn nhanh hơn hẳn vì không vác schema điện thoại.
 * - Còn lại → [TaskKind.Plain]. Câu giờ giấc («mấy giờ rồi») cũng là Plain: đường nhanh được cấp giờ hiện tại.
 */
object TaskClassifier {
    /** Dấu hiệu «hỏi cách làm» — kiểm tra trước dấu hiệu hành động. */
    private val EXPLAIN_CUES = listOf(
        "làm sao để", "làm thế nào để", "cách ", "hướng dẫn", "chỉ tôi cách", "chỉ a cách", "chỉ em cách",
        "how to", "what is", "là gì", "tại sao", "vì sao", "có nghĩa là", "giải thích",
    )

    /** Dấu hiệu nhờ làm hộ rõ ràng — có nó thì câu «làm sao» vẫn là việc hành động. */
    private val DO_IT_CUES = listOf(
        "giúp a", "giúp anh", "giúp em", "giúp tôi", "hộ a", "hộ anh", "hộ em", "làm hộ", "do it for me",
        // Anh giục làm tiếp nhiệm vụ đang dở (25/12/2026): luôn là việc hành động, cấm rơi đường chat suông.
        "tiếp tục", "típ tục", "làm tiếp", "làm típ", "làm đi", "làm cho xong", "sao dừng", "đừng dừng", "chạy test",
        // Anh giao việc thật (26/12/2026): học/lưu kỹ năng, tìm cách làm, nâng cấp, tạo/sửa/kiểm chứng
        // đều là NHIỆM VỤ phải dùng công cụ làm tới xong, cấm rơi đường chat chỉ rep chữ.
        "học skill", "học kỹ năng", "lưu skill", "lưu kỹ năng", "tìm skill", "tìm kỹ năng",
        "tìm cách", "tìm mọi cách", "nâng cấp", "tự nâng cấp", "lắp não", "ghim não", "ghi nhớ",
        "làm nhiệm vụ", "nhiệm vụ này", "kiểm chứng", "test thật", "sửa cho", "làm cho a", "làm cho anh",
    )

    /** Động từ hành động lên điện thoại/ứng dụng (viết thường, đã đệm khoảng trắng hai đầu khi so). */
    private val PHONE_ACTION_CUES = listOf(
        "mở ", "bật ", "tắt ", "gửi ", "gọi ", "chụp ", "bấm ", "nhấn ", "vuốt ", "lướt ",
        "đặt lịch", "đặt bàn", "đặt vé", "đặt hàng", "mua hộ", "thanh toán hộ",
        "cài đặt ứng dụng", "gỡ ứng dụng", "xoá ứng dụng", "xóa ứng dụng", "tải ứng dụng", "cài app", "mở app", "vào app",
        "vào chat", "kéo lên", "kéo xuống", "cuộn lên", "cuộn xuống", "đọc đi", "xem đi", "kiểm tra", "hoàn thiện", "tách ra",
        "học skill", "học kỹ năng", "lưu skill", "lưu kỹ năng", "tìm skill", "tìm kỹ năng", "tìm cách",
        "tìm mọi cách", "nâng cấp", "lắp não", "ghim não", "kiểm chứng", "test thật", "tạo file", "tạo tệp",
        "viết file", "lưu vào", "ghi vào", "cài vào", "gắn vào", "thêm vào", "sửa lại", "làm luôn",
        "tiếp tục", "típ tục", "làm tiếp", "làm típ", "làm đi", "làm cho xong", "sao dừng", "đừng dừng", "chạy test",
        "tăng âm lượng", "giảm âm lượng", "báo thức", "hẹn giờ", "phát nhạc", "dừng nhạc",
        "chụp màn hình", "quay màn hình", "lưu số", "tìm đường", "chỉ đường", "dẫn đường",
        "open ", "turn on", "turn off", "send ", "call ", "tap ", "swipe ", "install ", "uninstall ",
        "take a photo", "screenshot", "set an alarm", "set a timer", "play music", "pause music",
    )

    /** Dấu hiệu cần dữ kiện tươi ngoài đời (đường nhanh không có công cụ tra cứu). */
    private val LIVE_INFO_CUES = listOf(
        "giá ", "thời tiết", "tin tức", "tỷ giá", "tỉ giá", "lịch thi đấu", "kết quả trận", "kết quả bóng đá",
        "xổ số", "chứng khoán", "bitcoin", "btc", "vàng hôm nay", "hôm nay có gì", "mới nhất", "vừa xảy ra",
        "price of", "weather", "latest news", "exchange rate", "stock price",
    )

    fun classify(text: String): TaskKind {
        val t = text.lowercase()
        if (EXPLAIN_CUES.any { it in t } && DO_IT_CUES.none { it in t }) return TaskKind.Plain
        val padded = " $t "
        if (PHONE_ACTION_CUES.any { it in padded || it in t }) return TaskKind.PhoneAction
        if (LIVE_INFO_CUES.any { it in t }) return TaskKind.LiveInfo
        return TaskKind.Plain
    }

    /**
     * Câu trả lời có nói rõ là phải hành động trên điện thoại / phải tra cứu mới trả lời được không.
     * Đường nhanh và chế độ công cụ rút gọn dùng nó để rơi xuống / leo lên vòng lặp đầy đủ:
     * model nói cần tay chân thì cấp tay chân, không bao giờ để người dùng nhận một câu «em không làm được».
     */
    fun needsPhoneAction(replyText: String): Boolean {
        val t = replyText.lowercase()
        return ACTION_NEEDED_PHRASES.any { it in t } || foregroundGiveUp(replyText)
    }

    /**
     * Câu trả lời bỏ cuộc vì không xác nhận được app foreground (anh báo 12:00 25/12/2026:
     * «Không xác nhận được ứng dụng nào đang ở phía trước, nên không làm gì thêm»).
     * Đây KHÔNG phải câu trả lời cuối: AgentLoop chặn lại, cấp đường tự phục hồi và làm tiếp
     * cùng nhiệm vụ (quan sát lại / mở app đích theo package / Home rồi mở lại / chờ sự kiện).
     */
    fun foregroundGiveUp(replyText: String): Boolean {
        val t = replyText.lowercase()
        return FOREGROUND_GIVE_UP_PHRASES.any { it in t }
    }

    private val FOREGROUND_GIVE_UP_PHRASES = listOf(
        "không xác nhận được ứng dụng", "không xác định được ứng dụng", "không biết ứng dụng nào đang",
        "ứng dụng nào đang ở phía trước", "app nào đang ở phía trước", "mở ứng dụng đích trước",
        "không xác nhận được app", "không xác định được app", "chưa xác nhận được ứng dụng",
        "cannot confirm which app", "can't confirm which app", "could not confirm which app",
        "cannot determine which app", "can't determine which app", "which app is in the foreground",
        "foreground app is unknown", "unknown foreground", "open the target app first",
    )

    /**
     * Câu trả lời bỏ cuộc vì «mất mạng» rồi dừng/hỏi anh chọn (anh báo 23:57 25/12/2026:
     * điện thoại vẫn có mạng, hộp cát phụ chưa cấp mạng mà mô hình kết luận máy mất mạng,
     * đưa A/B/C rồi dừng). Đây KHÔNG phải câu trả lời cuối: AgentLoop chặn lại, bắt kiểm
     * mạng thật, đổi đường mạng khác, phần không cần mạng làm tiếp trong hộp cát phụ.
     */
    fun networkGiveUp(replyText: String): Boolean {
        val t = replyText.lowercase()
        val claim = NETWORK_CLAIM_PHRASES.any { it in t }
        val stop = NETWORK_STOP_PHRASES.any { it in t }
        return claim && stop
    }

    /**
     * Câu trả lời tự khai chưa xong / không làm được rồi định dừng giữa nhiệm vụ
     * (anh báo 08:49 26/12/2026: «Chưa hoàn thành… chưa gắn khóa API nào… Em không thể
     * tự gom khóa… Phòng AI yêu cầu anh nhập khóa trực tiếp»). Đây KHÔNG phải câu trả
     * lời cuối của một nhiệm vụ hành động: AgentLoop chặn lại, xoay nhà/key kế tiếp
     * trong chuỗi và bắt làm tiếp bằng công cụ tới khi đạt điều kiện xong — cơ chế
     * trong app, không chỉ ghim bộ nhớ/prompt (mô hình có lúc quên).
     * Chỉ nhận diện cụm tự khai rõ ràng; báo cáo đã xong, lịch canh đang chờ,
     * hay trả lời thông tin thường không khớp các cụm này.
     */
    fun unfinishedGiveUp(replyText: String): Boolean {
        val t = replyText.lowercase()
        // Báo cáo đã xong thật (không tự khai chưa xong ở đầu) thì không chặn.
        val head = t.take(120)
        if (("đã hoàn thành" in t || "đã làm xong" in t || "đã xong" in head) &&
            UNFINISHED_HEAD_PHRASES.none { it in head }) return false
        return UNFINISHED_GIVE_UP_PHRASES.any { it in t }
    }

    private val UNFINISHED_HEAD_PHRASES = listOf(
        "chưa hoàn thành", "chưa hoàn tất", "chưa xong", "not completed", "not complete",
    )

    private val UNFINISHED_GIVE_UP_PHRASES = listOf(
        "chưa hoàn thành", "chưa hoàn tất", "vẫn chưa xong", "chưa làm xong",
        "chưa gắn được", "chưa gắn khóa", "chưa gắn key", "chưa gắn api",
        "chưa kiểm chứng được", "chưa kiểm chứng tự", "em chưa bấm", "chưa bấm hoàn tất",
        "không thể tự gom", "không thể tự gắn", "không thể tự làm", "em không thể",
        "tôi không thể làm", "không làm được việc này", "không gắn được",
        "cần anh nhập", "anh nhập khóa", "hãy nhập khóa", "anh tự nhập", "anh tự gắn",
        "yêu cầu anh nhập", "anh nhập trực tiếp", "nhập khóa trực tiếp",
        "task is not complete", "not completed yet", "i cannot complete",
        "i can't complete", "unable to complete", "please enter the key",
        "you need to enter the key", "enter the key yourself",
    )

    private val NETWORK_CLAIM_PHRASES = listOf(
        "không có mạng", "mất mạng", "không có internet", "mất internet", "không truy cập được internet",
        "không gọi được dịch vụ", "không gọi dịch vụ", "máy cũng không có mạng", "điện thoại không có mạng",
        "no internet", "no network", "offline nên", "vì offline", "cannot access the internet",
    )

    private val NETWORK_STOP_PHRASES = listOf(
        "anh chọn", "chọn giúp em", "anh bật mạng", "bật mạng cho máy", "bật mạng lên",
        "không làm được", "không thể làm", "không gọi", "hãy thử lại sau", "thử lại sau",
        "please turn on", "turn on the network", "choose one", "pick one",
    )

    private val ACTION_NEEDED_PHRASES = listOf(
        "cần mở", "phải mở", "cần vào ứng dụng", "cần dùng ứng dụng", "cần truy cập", "không thể tự mở",
        "không có quyền truy cập", "chưa có quyền", "không có quyền", "quyền điều khiển", "không điều khiển được",
        "chưa điều khiển", "không mở được", "không vào được", "không đọc được", "không chạm được",
        "không có công cụ", "thiếu công cụ", "cần tra cứu", "cần tìm kiếm", "không có dữ liệu thời gian thực",
        "dữ liệu thời gian thực", "không thể truy cập internet", "tôi không thể duyệt web",
        "i need to open", "need to open the", "i don't have real-time", "real-time data", "need to search",
        "i can't browse", "cannot access the internet", "no internet access",
        "no permission", "don't have permission", "do not have permission", "can't control", "cannot control",
        "no access to the phone", "don't have access", "do not have access",
    )
}

/**
 * Đường chat nhanh (Phòng AI v3.3): câu hỏi thường được trả lời bằng đúng MỘT lần gọi model qua
 * chuỗi dự phòng sẵn có, với bộ lệnh gọn (chỉ danh tính + nguyên tắc — trong đó đã có luật chính xác
 * của bản v3.1) và KHÔNG một schema công cụ nào. Mỗi lần gọi agent thường tốn ~30K token bộ lệnh +
 * công cụ; đường này chỉ còn vài K, nên câu hỏi thường về trong vài giây.
 *
 * Mọi trục trặc ở đường nhanh (model lỗi, trả lời rỗng/bị cắt, model nói phải mở app hay tra cứu,
 * người dùng chen ngang) đều rơi xuống vòng lặp đầy đủ — đã cài ở AgentLoop, đường nhanh không
 * bao giờ là ngõ cụt.
 */
object QuickChat {
    /**
     * Các nhóm công cụ KHÔNG phát cho việc không đụng vào điện thoại (ở vòng lặp đầy đủ):
     * công cụ điện thoại, sandbox và root. Công cụ web/tìm kiếm, bộ nhớ, kỹ năng… vẫn giữ nguyên.
     */
    val REDUCED_OUT_CAPABILITIES: Set<String> = setOf(PHONE, SANDBOX, ROOT)

    /** Chỉ dẫn riêng cho đường nhanh, nối sau danh tính + nguyên tắc. */
    const val INSTRUCTIONS = """
You are answering a plain question directly, in one reply, without any tools.
Answer briefly and accurately, in the language of the user's message.
If the question actually needs live data you do not have (prices, weather, news, schedules) or an action on the phone, say plainly in one short sentence that you need to look it up or open the app to do it — never guess, never invent numbers.
Questions about the current time or date are answered from the local time given below.
"""

    /** Bộ lệnh gọn của đường nhanh: danh tính + nguyên tắc (đã gồm luật chính xác) + chỉ dẫn trên + giờ hiện tại. */
    fun systemPrompt(identity: String, principles: String, localTime: String, deviceInfo: String? = null): String =
        listOfNotNull(identity, principles, INSTRUCTIONS.trim(), deviceInfo, "Current local date and time: $localTime")
            .joinToString("\n\n")

    // Không còn ngân sách/trần bước tra cứu (anh chốt 23/12/2026): nhiệm vụ dài nhiều bước
    // (xem nhiều video, đối chiếu nhiều nguồn, viết báo cáo) chạy tới hoàn thành.
}
