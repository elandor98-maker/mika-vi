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
}
