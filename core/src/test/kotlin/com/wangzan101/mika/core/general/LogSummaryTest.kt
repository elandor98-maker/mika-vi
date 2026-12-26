package com.wangzan101.mika.core.general

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LogSummaryTest {
    @Test fun shortLogUnchanged() {
        assertEquals("ok 123", LogSummary.summarizeText("ok 123"))
    }
    @Test fun longLogSummarizedToAbout200TokensKeepingHeadTail() {
        val raw = "HEAD-" + "x".repeat(5000) + "-TAIL"
        val out = LogSummary.summarizeText(raw)
        assertTrue(out.length <= 900)
        assertTrue(out.startsWith("HEAD-"))
        assertTrue(out.endsWith("-TAIL"))
        assertTrue(out.contains("raw lưu run record/file"))
    }
    @Test fun nestedJsonStringsSummarized() {
        val content = buildJsonObject { put("log", "y".repeat(3000)); put("ok", true) }
        val out = LogSummary.summarize(content)
        assertTrue((out["log"] as JsonPrimitive).content.length <= 900)
        assertEquals(JsonPrimitive(true), out["ok"])
    }
}
