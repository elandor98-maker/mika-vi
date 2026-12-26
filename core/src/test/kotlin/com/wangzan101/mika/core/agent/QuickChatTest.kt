package com.wangzan101.mika.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Đường tăng tốc v3.3: phân loại việc, nhận diện «phải hành động», và trần ngân sách lịch sử. */
class QuickChatTest {
    @Test fun phoneActionsArePhoneAction() {
        assertEquals(TaskKind.PhoneAction, TaskClassifier.classify("bật đèn pin giúp a"))
        assertEquals(TaskKind.PhoneAction, TaskClassifier.classify("Mở ứng dụng Telegram"))
        assertEquals(TaskKind.PhoneAction, TaskClassifier.classify("gửi tin nhắn cho mẹ"))
        assertEquals(TaskKind.PhoneAction, TaskClassifier.classify("turn on the flashlight"))
        assertEquals(TaskKind.PhoneAction, TaskClassifier.classify("đặt lịch hẹn lúc 9 giờ mai"))
    }

    @Test fun howToQuestionsStayPlain() {
        assertEquals(TaskKind.Plain, TaskClassifier.classify("làm sao để bật đèn pin trên điện thoại Xiaomi"))
        assertEquals(TaskKind.Plain, TaskClassifier.classify("cách tắt quảng cáo trên Chrome"))
        // …nhưng nhờ làm hộ rõ ràng thì vẫn là việc hành động
        assertEquals(TaskKind.PhoneAction, TaskClassifier.classify("bật đèn pin giúp a với"))
    }

    @Test fun liveDataQuestionsAreLiveInfo() {
        assertEquals(TaskKind.LiveInfo, TaskClassifier.classify("giá BTC hôm nay bao nhiêu"))
        assertEquals(TaskKind.LiveInfo, TaskClassifier.classify("thời tiết Hà Nội mai thế nào"))
        assertEquals(TaskKind.LiveInfo, TaskClassifier.classify("tin tức mới nhất về chứng khoán"))
    }

    @Test fun plainQuestionsArePlain() {
        assertEquals(TaskKind.Plain, TaskClassifier.classify("mấy giờ rồi e"))
        assertEquals(TaskKind.Plain, TaskClassifier.classify("thủ đô của Pháp là gì"))
        assertEquals(TaskKind.Plain, TaskClassifier.classify("dịch câu này sang tiếng Anh: con mèo"))
    }

    @Test fun continuationOrdersArePhoneAction() {
        // Anh giục làm tiếp 25/12/2026: cấm rơi đường chat suông rồi báo chưa cấp quyền.
        assertEquals(TaskKind.PhoneAction, TaskClassifier.classify("típ tục làm chứ sao dừng ?"))
        assertEquals(TaskKind.PhoneAction, TaskClassifier.classify("e vào chat astra ở phiên và kéo lên đọc đi cho hiểu r làm đi"))
        assertEquals(TaskKind.PhoneAction, TaskClassifier.classify("hoàn thiện tách ra để a chạy test cái e"))
    }

    @Test fun taskOrdersArePhoneAction() {
        assertEquals(TaskKind.PhoneAction, TaskClassifier.classify("học skill tiết kiệm token trên github rồi lưu vào phòng ai"))
        assertEquals(TaskKind.PhoneAction, TaskClassifier.classify("tìm mọi cách làm nhiệm vụ này cho xong"))
        assertEquals(TaskKind.PhoneAction, TaskClassifier.classify("nâng cấp chính em rồi kiểm chứng test thật"))
    }

    @Test fun needsPhoneActionDetectsEscalationPhrases() {
        assertTrue(TaskClassifier.needsPhoneAction("Em cần mở ứng dụng Cài đặt mới bật được đèn pin."))
        assertTrue(TaskClassifier.needsPhoneAction("Em không có dữ liệu thời gian thực để trả lời giá hôm nay."))
        assertTrue(TaskClassifier.needsPhoneAction("I need to search the web for that."))
        assertTrue(TaskClassifier.needsPhoneAction("lượt này em chưa có quyền điều khiển máy nên không mở lại được"))
        assertTrue(TaskClassifier.needsPhoneAction("I don't have permission to control the phone."))
        assertFalse(TaskClassifier.needsPhoneAction("Thủ đô của Pháp là Paris."))
    }

    @Test fun foregroundGiveUpIsNotAFinalAnswer() {
        // Nguyên văn anh báo 12:00 25/12/2026 (Phòng AI 3.25 dừng vì foreground unknown).
        assertTrue(TaskClassifier.foregroundGiveUp(
            "Chưa hoàn thành. Không xác nhận được ứng dụng nào đang ở phía trước, nên không làm gì thêm. Hãy thử lại, hoặc mở ứng dụng đích trước."))
        assertTrue(TaskClassifier.needsPhoneAction("Không xác nhận được ứng dụng nào đang ở phía trước."))
        assertTrue(TaskClassifier.foregroundGiveUp("I cannot confirm which app is in the foreground, so I stopped."))
        assertFalse(TaskClassifier.foregroundGiveUp("Đã mở Đồng hồ, giờ là 12:00."))
        assertFalse(TaskClassifier.foregroundGiveUp("Thủ đô của Pháp là Paris."))
    }

    @Test fun cappedTurnsDropsOldestFirstAndKeepsNewest() {
        val turns = (1..6).map { Turn("câu $it", "đáp ".repeat(200) + it, "succeeded") }
        val kept = Conversation.cappedTurns(turns, maxTokens = 400)
        assertTrue(kept.size < turns.size)
        assertEquals("câu 6", kept.last().userText)
        assertFalse(kept.any { it.userText == "câu 1" })
        // Dưới ngân sách: giữ nguyên
        assertEquals(turns, Conversation.cappedTurns(turns))
        // Chỉ một lượt dù dài: vẫn giữ (context() sẽ tự cắt khi dựng)
        val one = listOf(Turn("câu", "đáp ".repeat(5_000), "succeeded"))
        assertEquals(one, Conversation.cappedTurns(one, maxTokens = 100))
    }

    @Test fun quickSystemPromptCarriesTimeAndInstructions() {
        val s = QuickChat.systemPrompt("IDENTITY", "PRINCIPLES", "2026-11-11 09:30")
        assertTrue("IDENTITY" in s && "PRINCIPLES" in s && "2026-11-11 09:30" in s)
    }

    @Test fun quickSystemPromptCarriesDeviceInfoWhenGiven() {
        // v3.5-A: có thông tin máy thật thì đường nhanh cũng nói đúng tên máy
        val s = QuickChat.systemPrompt("IDENTITY", "PRINCIPLES", "2026-11-11 09:30", "DEVICE LINE")
        assertTrue("DEVICE LINE" in s)
        // Không có: bộ lệnh giữ nguyên như cũ
        assertFalse("DEVICE LINE" in QuickChat.systemPrompt("IDENTITY", "PRINCIPLES", "2026-11-11 09:30"))
    }

    @Test fun networkGiveUpDetectsOfflineStopButNotPlainNetworkAnswer() {
        // Ảnh anh gửi 23:57 25/12/2026: kết luận mất mạng rồi đưa A/B/C dừng việc.
        assertTrue(TaskClassifier.networkGiveUp(
            "Hiện máy cũng không có mạng nên không gọi dịch vụ tạo ảnh online được. Anh chọn giúp em một hướng: A. Vẽ tranh trên máy. B. Anh bật mạng cho máy."))
        // Trả lời thông tin về mạng bình thường, không dừng việc: không chặn.
        assertFalse(TaskClassifier.networkGiveUp("Mạng Wi-Fi nhà anh đang có mạng, tốc độ ổn định."))
        assertFalse(TaskClassifier.networkGiveUp("Em đã làm xong trong hộp cát phụ, phần tải lên đang chờ mạng lại sẽ tự thử tiếp."))
    }

    @Test fun unfinishedGiveUpIsNotAFinalAnswer() {
        // Nguyên văn ảnh anh báo 08:49 26/12/2026: báo cáo dài tự khai chưa xong rồi dừng.
        assertTrue(TaskClassifier.unfinishedGiveUp(
            "Dạ anh, chưa gắn khóa API nào vào Phòng AI, chưa kiểm chứng tự chuyển khi hết lượt. " +
                "Em không thể tự gom khóa từ nhiều Gmail. Phòng AI yêu cầu anh nhập khóa trực tiếp ở Cài đặt > Model."))
        assertTrue(TaskClassifier.unfinishedGiveUp("Chưa hoàn thành. Chrome đang ở bước hoàn tất đăng ký, em chưa bấm hoàn tất."))
        // Đã xong thật / lịch canh đang chờ / thông tin thường: không chặn.
        assertFalse(TaskClassifier.unfinishedGiveUp("Đã hoàn thành: gắn key xong, kiểm chứng xoay nhà khi hết lượt đạt."))
        assertFalse(TaskClassifier.unfinishedGiveUp("Đã bật lịch canh 5 phút/lần, phiên đang làm thì để yên, rớt mới nhắn."))
        assertFalse(TaskClassifier.unfinishedGiveUp("Thủ đô của Pháp là Paris."))
    }

    // Không còn trần bước tra cứu LiveInfo (anh chốt 23/12/2026, xem QuickChat):
    // nhiệm vụ dài nhiều bước chạy tới hoàn thành nên test lookupBudget cũ đã gỡ.
}
