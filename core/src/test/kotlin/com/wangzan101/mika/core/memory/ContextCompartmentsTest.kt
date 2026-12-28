package com.wangzan101.mika.core.memory
import org.junit.Assert.*
import org.junit.Test
class ContextCompartmentsTest {
    private fun item(id: String, content: String, pinned: Boolean = false) = MemoryItem(
        id, MemoryKind.fact, content, emptyList(), MemorySource("manual", atMs = 0), MemoryStatus.active, pinned, 0, 0)
    @Test fun onlyOneCompartmentPlusCore() {
        val items = listOf(
            item("core", "Anh thích trả lời ngắn", pinned = true),
            item("phone", "Đồng hồ báo thức 6 giờ"),
            item("chess", "Cờ ChessZing cấp 10"),
            item("tiktok", "TikTok Beta đăng 40 phút"),
        )
        val kept = ContextCompartments.filter(items, "Mở Đồng hồ xem giờ, Máy tính 13579+24680")
        assertEquals(listOf("core", "phone"), kept.map { it.id })
        assertTrue(ContextCompartments.index("Mở Đồng hồ").contains("ngăn điện thoại"))
    }
    @Test fun brainFiveIdeasCoreFactsSurviveFilterAndContext() {
        val items = listOf(
            item("personality", "Tính tình anh nói ngắn, tự chủ làm tới xong"),
            item("no-card", "Không sinh thẻ phê duyệt bắt anh bấm"),
            item("chess", "Cờ CoTuongBot anh chốt bản 19.30, đóng ngăn cờ, cấm Haga"),
            item("simple", "Chuẩn việc đơn giản Phòng AI trọn dưới 3 phút, 6,5 giây"),
            item("model", "Model xịn Astra 6.2+/DeepSeek V4+, suy luận max"),
        ) + (1..30).map { item("noise$it", "Mục nhiễu số $it về chủ đề khác hẳn") }
        val q = "Trả lời ngắn đúng 5 ý từ bộ não: tính tình/cách làm, không thẻ phê duyệt, cờ 19.30, chuẩn việc đơn giản dưới 3 phút, model xịn"
        val kept = ContextCompartments.filter(items, q)
        assertTrue(kept.map { it.id }.containsAll(listOf("chess", "simple")))
        val block = MemoryContext.build(kept, q, null, mode = MemoryContext.Mode.Auto)
        assertTrue(block.message!!.contains("19.30"))
        assertTrue(block.message.contains("đóng ngăn cờ"))
        assertTrue(block.message.contains("dưới 3 phút"))
    }
}
