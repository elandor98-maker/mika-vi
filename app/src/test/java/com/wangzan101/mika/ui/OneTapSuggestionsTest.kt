package com.wangzan101.mika.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OneTapSuggestionsTest {
    @Test fun parsesBlockAndStripsItFromAnswer() {
        val (clean, picks) = OneTapSuggestions.parse(
            "Xong rồi anh.\n\n[[DE_XUAT]]\n- Làm tiếp bước kế\n- Kiểm chứng thật kết quả\n- Tối ưu thêm phần này\n[[/DE_XUAT]]",
        )
        assertEquals("Xong rồi anh.", clean)
        assertEquals(listOf("Làm tiếp bước kế", "Kiểm chứng thật kết quả", "Tối ưu thêm phần này"), picks)
    }

    @Test fun streamingOpenBlockNeverShows() {
        val (clean, picks) = OneTapSuggestions.parse("Đang trả lời\n[[DE_XUAT]]\n- Làm tiếp")
        assertEquals("Đang trả lời", clean)
        assertTrue(picks.isEmpty())
    }

    @Test fun bannedAndDuplicatePicksAreDropped() {
        val picks = OneTapSuggestions.forExchange(
            "sửa app", "Xong.\n[[DE_XUAT]]\n- Để mai làm tiếp\n- Test ẩn trên máy thật\n- Test ẩn trên máy thật\n[[/DE_XUAT]]", failed = false,
        )
        assertEquals(3, picks.size)
        assertTrue(picks.none { it.lowercase().contains("để mai") })
        assertEquals(picks.size, picks.distinctBy { it.lowercase() }.size)
    }

    @Test fun fallbackIsContextualAndAlwaysThree() {
        val key = OneTapSuggestions.fallback("lấy key free reset bền", "Token Harbor DeepSeek", failed = false)
        assertEquals(3, key.size)
        assertTrue(key.any { it.contains("key") })
        val failed = OneTapSuggestions.fallback("sửa bot cờ", "chưa đạt", failed = true)
        assertEquals(3, failed.size)
        assertTrue(failed.first().contains("Đổi cách khác"))
    }
}
