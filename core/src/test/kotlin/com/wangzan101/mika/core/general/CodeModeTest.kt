package com.wangzan101.mika.core.general

import com.wangzan101.mika.core.model.ToolSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CodeModeTest {
    private fun spec(name: String, desc: String) = ToolSpec(name, desc, "{\"type\":\"object\",\"properties\":{}}")

    @Test fun filterKeepsRelevantAndSearchExecuteAndMeasuresSaving() {
        val offer = listOf(
            spec("search_tools", "find tools"), spec("execute_tool", "run tool"),
            spec("check_result", "verify result"), spec("phone_launch_app", "launch open app on phone screen"),
            spec("phone_tap", "tap screen element"),
        ) + (1..40).map { spec("unrelated_tool_$it", "zzz qqq unrelated capability number $it with long description padding padding") }
        val out = CodeMode.filter("mở app Đồng hồ trên điện thoại rồi chạm màn hình", offer, maxTools = 8)
        val names = out.specs.map { it.name }
        assertTrue("search_tools" in names && "execute_tool" in names && "check_result" in names)
        assertTrue("phone_launch_app" in names)
        assertTrue(out.specs.size < offer.size)
        assertTrue(out.afterChars < out.beforeChars)
        assertTrue(out.savedEstTokens > 0)
    }

    @Test fun searchRanksByIntent() {
        val hits = CodeMode.search("write file sandbox", listOf("phone_tap", "sandbox_write_file", "web_read_page", "memory_search"))
        assertEquals("sandbox_write_file", hits.first())
    }

    @Test fun smallOfferUnchanged() {
        val offer = listOf(spec("a_tool", "x"), spec("b_tool", "y"))
        val out = CodeMode.filter("anything", offer)
        assertEquals(offer, out.specs)
        assertEquals(0, out.savedEstTokens)
    }
}
