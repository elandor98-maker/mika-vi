package com.wangzan101.mika.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ô dán key v3.3: nhận diện hãng từ tiền tố key. */
class PasteKeyTest {
    @Test fun detectsProvidersByPrefix() {
        assertEquals("Groq", PasteKey.presetFor("gsk_abc123")?.label)
        assertEquals("OpenRouter", PasteKey.presetFor("sk-or-v1-abc")?.label)
        assertEquals("Gemini", PasteKey.presetFor("AIzaSyAbc")?.label)
        assertEquals("Cerebras", PasteKey.presetFor("csk-abc123")?.label)
        assertEquals("OpenAI", PasteKey.presetFor("sk-proj-abc")?.label)
        // BazaarLink «sk-bl-» phải thắng «sk-» chung (lỗi thật 25/12/2026)
        assertEquals("BazaarLink DeepSeek", PasteKey.presetFor("sk-bl-abc123")?.label)
        assertEquals(
            listOf("BazaarLink DeepSeek"),
            PasteKey.candidatesFor("sk-bl-abc123", setOf("Xingchi Astra")).map { it.label },
        )
    }

    /** Key Gemini đời mới (AI Studio phát từ 2026-05-28) bắt đầu bằng «AQ.» — vẫn phải nhận là Gemini, đúng kiểu và đúng địa chỉ. */
    @Test fun detectsNewGeminiAuthKeys() {
        val p = PasteKey.presetFor("AQ.Ab8RN6LEVEabcdefghijklmnopqrstuvwxyz0123456789")
        assertEquals("Gemini", p?.label)
        assertEquals(ProviderConfig.Kind.Gemini, p?.kind)
        assertEquals("https://generativelanguage.googleapis.com", p?.baseUrl)
        // Đời cũ vẫn nhận như trước
        assertEquals("Gemini", PasteKey.presetFor("AIzaSyAbc")?.label)
    }

    @Test fun longerPrefixesWinOverGenericSk() {
        // sk-or- phải thắng sk- chung; csk- không được rơi vào sk-
        assertEquals(ProviderConfig.Kind.OpenAiCompat, PasteKey.presetFor("sk-or-v1-x")?.kind)
        assertEquals("https://openrouter.ai/api/v1", PasteKey.presetFor("sk-or-v1-x")?.baseUrl)
        assertEquals("https://api.cerebras.ai/v1", PasteKey.presetFor("csk-x")?.baseUrl)
    }

    @Test fun genericSkUsesExistingXingchiWhenOpenAiNotConnected() {
        // Nhà đầu tiên vẫn theo luật cũ, nhưng key «sk-» chung phải có nhà dự phòng để thử
        // tiếp khi nhà đầu từ chối — không dừng ở Xingchi/OpenAI rồi báo key hỏng.
        assertEquals("Xingchi Astra", PasteKey.candidatesFor("sk-abc123", setOf("Xingchi Astra")).first().label)
        assertEquals("OpenAI", PasteKey.candidatesFor("sk-abc123", setOf("Xingchi Astra", "OpenAI")).first().label)
        assertEquals("OpenAI", PasteKey.candidatesFor("sk-abc123", emptySet()).first().label)
        val labels = PasteKey.candidatesFor("sk-abc123", setOf("Xingchi Astra")).map { it.label }
        assertEquals(labels.distinct(), labels)
        assertTrue("BazaarLink DeepSeek" in labels)
        assertTrue("Token Harbor DeepSeek" in labels)
        assertTrue(labels.size > 3)
    }

    @Test fun unknownPrefixesAreNotGuessed() {
        assertNull(PasteKey.presetFor("sk-ant-api03-abc"))
        assertNull(PasteKey.presetFor("xai-abc"))
        assertNull(PasteKey.presetFor(""))
        assertNull(PasteKey.presetFor("   "))
        assertNull(PasteKey.presetFor("hello"))
    }

    @Test fun detectedPresetsUseTheRightKinds() {
        assertEquals(ProviderConfig.Kind.Gemini, PasteKey.presetFor("AIzaX")?.kind)
        assertEquals(ProviderConfig.Kind.OpenAiResponses, PasteKey.presetFor("sk-x")?.kind)
        assertEquals(ProviderConfig.Kind.OpenAiCompat, PasteKey.presetFor("gsk_x")?.kind)
    }
}
