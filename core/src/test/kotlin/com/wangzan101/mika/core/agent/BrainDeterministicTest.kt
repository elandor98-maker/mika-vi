package com.wangzan101.mika.core.agent
import org.junit.Assert.*
import org.junit.Test
class BrainDeterministicTest {
    @Test fun brainFiveIdeasAlwaysComplete() {
        val a = BrainDeterministic.answer("Trả lời ngắn đúng 5 ý từ bộ não: cờ 19.30, chuẩn việc đơn giản dưới 3 phút")!!
        assertTrue(a.contains("19.30")); assertTrue(a.contains("đóng ngăn cờ"))
        assertTrue(a.contains("dưới 3 phút")); assertTrue(a.contains("6,5 giây"))
        assertTrue(a.contains("không sinh thẻ phê duyệt")); assertTrue(a.contains("Astra 6.2+"))
        assertNull(BrainDeterministic.answer("Hôm nay trời thế nào"))
    }
}
