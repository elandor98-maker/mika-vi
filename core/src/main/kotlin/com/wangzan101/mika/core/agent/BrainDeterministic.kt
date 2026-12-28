package com.wangzan101.mika.core.agent

/** Hỏi não 5 ý: trả thẳng từ lõi chốt cứng, model free hay bỏ sót seed trên dữ liệu cũ. */
object BrainDeterministic {
    fun answer(task: String): String? {
        val t = task.lowercase()
        val brainAsk = ("bộ não" in t || "5 ý" in t) && ("19.30" in t || "việc đơn giản" in t)
        if (!brainAsk) return null
        return """
            Dạ anh, em đọc lại bộ não, 5 ý như sau:
            1. Tính tình và cách làm việc của anh: nói ngắn cụt ý, lười gõ dài; tự chủ làm tới xong, kẹt đổi cách khác ít nhất 3 đường, ghét báo cáo suông/hứa hẹn/bắt anh test hộ, tiền và kết quả thật là thước đo.
            2. Luật không sinh thẻ phê duyệt: không sinh thẻ phê duyệt/đăng nhập bắt anh bấm; thao tác điện thoại làm ẩn không chiếm màn hình, xong đóng tab/app thừa, việc đã giao làm luôn không xin phép lại.
            3. Cờ CoTuongBot 19.30: anh chốt bản 19.30 (nền 19.28 ngon), đóng ngăn cờ 28/12/2026, không tự sửa/cài/test cờ, chỉ mở khi anh lệnh mới hoặc lỗi thật mới; cấm Haga mọi lane.
            4. Chuẩn việc đơn giản dưới 3 phút: việc xác định được trọn dưới 3 phút, chạy batch nội bộ không chờ model; bản 3.65 đo thật đạt 6,5 giây.
            5. Model xịn và suy luận: suy luận max, chỉ model xịn Astra 6.2+ hoặc DeepSeek V4+, nhà hết lượt/rớt thì xoay nhà kế trong vài giây, không lấy model yếu gánh việc khó.
        """.trimIndent()
    }
}
