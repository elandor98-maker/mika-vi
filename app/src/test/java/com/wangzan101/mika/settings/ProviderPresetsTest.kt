package com.wangzan101.mika.settings

import com.wangzan101.mika.i18n.ChineseTexts
import com.wangzan101.mika.ui.AddForm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ProviderPresetsTest {
    @get:Rule val texts = ChineseTexts()

    private fun preset(label: String) = ProviderPresets.all.single { it.label == label }

    /** 地址、名字不重复(按地址认预设);云端的都走 https,明文 http 只给自己机器上跑的。 */
    @Test fun urlsAreUniqueAndOnlySelfHostedUsePlainHttp() {
        val withUrl = ProviderPresets.all.filter { it.baseUrl.isNotEmpty() }
        assertEquals(withUrl.size, withUrl.map { it.baseUrl }.distinct().size)
        assertEquals(ProviderPresets.all.size, ProviderPresets.all.map { it.label }.distinct().size)
        withUrl.forEach { p ->
            if (p.selfHosted) assertTrue(p.label, p.baseUrl.startsWith("http://127.0.0.1:"))
            else assertTrue(p.label, p.baseUrl.startsWith("https://"))
            assertEquals(p, ProviderPresets.forBaseUrl(p.baseUrl))
        }
    }

    /** 自己跑的服务:地址可改、Key 可不填,名字仍用预设名;云端预设地址不给改、Key 必填。 */
    @Test fun selfHostedPresetsHaveEditableUrlAndOptionalKey() {
        val ollama = AddForm.of(preset("Ollama")).copy(baseUrl = "http://192.168.1.20:11434/v1")
        assertTrue(ollama.urlEditable)
        assertFalse(ollama.keyRequired)
        assertTrue("不填 Key 也能测试", ollama.canTest)
        assertEquals("Ollama", ollama.providerName)
        val openAi = AddForm.of(preset("OpenAI"))
        assertFalse(openAi.urlEditable)
        assertTrue(openAi.keyRequired)
        assertFalse(openAi.canTest)
        assertTrue(openAi.copy(apiKey = "sk").canTest)
    }

    /** 主机名对得上就认出是哪家(路径不论);自己跑的服务、认不出的地址不算。 */
    @Test fun presetByHost() {
        assertEquals("Gemini", ProviderPresets.forHost("https://generativelanguage.googleapis.com")?.label)
        assertEquals("Gemini", ProviderPresets.forHost(" https://generativelanguage.googleapis.com/v1beta/openai/ ")?.label)
        assertEquals("Anthropic", ProviderPresets.forHost("https://api.anthropic.com/v1")?.label)
        assertEquals("OpenAI", ProviderPresets.forHost("https://api.openai.com")?.label)
        assertEquals("DeepSeek", ProviderPresets.forHost("https://api.deepseek.com/v1")?.label)
        assertEquals("FlyRouter DeepSeek", ProviderPresets.forHost("https://api.flyrouter.ai/v1")?.label)
        assertEquals("deepseek-v4.1-flash-1214-free", preset("FlyRouter DeepSeek").defaultModel)
        assertEquals("智谱", ProviderPresets.forHost("https://open.bigmodel.cn/api/paas/v4")?.label)
        assertEquals("智谱 Coding Plan", ProviderPresets.forHost("https://open.bigmodel.cn/api/coding/paas/v4")?.label)
        assertNull(ProviderPresets.forHost("https://models.example.com/v1"))
        assertNull(ProviderPresets.forHost("http://127.0.0.1:11434/v1"))
        assertNull(ProviderPresets.forHost("not a url"))
        // 每个有地址、不是自己跑的预设都认得出自己
        ProviderPresets.all.filter { it.baseUrl.isNotEmpty() && !it.selfHosted }.forEach {
            assertEquals(it.label, ProviderPresets.forHost(it.baseUrl)?.label)
        }
    }

    /** DeepSeek 的 V4 两个模型上下文都是 1M:窗口按旧默认 64k 时压缩频繁改写前缀,前缀缓存整段失效。 */
    @Test fun deepSeekPresetUsesTheFullWindow() {
        val deepseek = preset("DeepSeek")
        assertEquals(1_000_000, deepseek.capabilities.contextTokens)
        assertFalse(deepseek.capabilities.vision)
    }

    /** Suy luận LUÔN max (anh chốt 25/12/2026): nhà xịn DeepSeek V4/Astra 6.2+ khai thang
     *  tới max để forcedMax ép mức cao nhất; nhà thường chưa kiểm chứng vẫn không khai. */
    @Test fun reasoningLevelsAreCuratedAndOfficialOnly() {
        val deep = listOf("none", "low", "high", "max")
        val astra = listOf("low", "medium", "high", "xhigh", "max")
        assertEquals(deep, preset("DeepSeek").reasoningLevels)
        assertEquals(deep, preset("FlyRouter DeepSeek").reasoningLevels)
        listOf("dl.new DeepSeek", "Token Harbor DeepSeek", "Vaaya DeepSeek", "Inferaft DeepSeek",
            "OrcaRouter DeepSeek", "Zro DeepSeek", "APInex DeepSeek", "MegaSeek DeepSeek",
            "Fortytwo DeepSeek", "OVH DeepSeek", "FreeInference DeepSeek", "Inferbase DeepSeek",
            "BazaarLink DeepSeek", "ElectronHub DeepSeek", "Router9 DeepSeek", "SandBase DeepSeek").forEach {
            assertEquals(it, deep, preset(it).reasoningLevels)
        }
        listOf("Faceb.ai Astra", "1min.AI Astra", "LLMTR Astra", "Aether Astra",
            "Experiential Astra", "UnoRouter DeepSeek", "Pollinations Astra", "Puter Astra",
            "Gizmo Astra", "SilvR DeepSeek", "APIKO Astra", "FreeModel Astra").forEach {
            assertEquals(it, astra, preset(it).reasoningLevels)
        }
        val elite = setOf("DeepSeek", "FlyRouter DeepSeek", "dl.new DeepSeek", "Token Harbor DeepSeek",
            "Vaaya DeepSeek", "Inferaft DeepSeek", "OrcaRouter DeepSeek", "Zro DeepSeek",
            "APInex DeepSeek", "MegaSeek DeepSeek", "Fortytwo DeepSeek", "OVH DeepSeek",
            "FreeInference DeepSeek", "Inferbase DeepSeek", "BazaarLink DeepSeek",
            "ElectronHub DeepSeek", "Router9 DeepSeek", "Faceb.ai Astra", "1min.AI Astra",
            "LLMTR Astra", "Aether Astra", "Experiential Astra", "UnoRouter DeepSeek",
            "Pollinations Astra", "Puter Astra", "Gizmo Astra", "SilvR DeepSeek", "APIKO Astra",
            "SandBase DeepSeek", "FreeModel Astra")
        ProviderPresets.all.filter { it.label !in elite }.forEach { p ->
            assertEquals(p.label, emptyList<String>(), p.reasoningLevels)
        }
    }

    /** Coding Plan 的 Key 和标准 API 不通用;地址要落在官方分开的 OpenAI 兼容端点上。 */
    @Test fun codingPlanUsesItsOwnDocumentedEndpoint() {
        val standard = preset("智谱")
        val coding = preset("智谱 Coding Plan")
        assertEquals("https://open.bigmodel.cn/api/coding/paas/v4", coding.baseUrl)
        assertEquals(ProviderConfig.Kind.OpenAiCompat, coding.kind)
        assertNotEquals(standard.baseUrl, coding.baseUrl)
    }

    /** Xingchi Astra (v3.7): Responses API, model điền sẵn gpt-6.3-astra, chỉ cần dán key là kiểm tra được. */
    @Test fun xingchiAstraPresetPrefillsResponsesModel() {
        val p = preset("Xingchi Astra")
        assertEquals("https://xingchiapi.com/v1", p.baseUrl)
        assertEquals(ProviderConfig.Kind.OpenAiResponses, p.kind)
        assertEquals("gpt-6.3-astra", p.defaultModel)
        val form = AddForm.of(p)
        assertEquals("gpt-6.3-astra", form.typedModel)
        assertTrue(form.keyRequired)
        assertFalse(form.canTest)
        assertTrue(form.copy(apiKey = "k").canTest)
        assertEquals("Xingchi Astra", ProviderPresets.forHost("https://xingchiapi.com/v1")?.label)
    }

    /** 托管多家模型的 OpenAI 兼容网关:不给 familyTokens,地址认得出是它。 */
    @Test fun requestyIsAnOpenAiCompatGateway() {
        val requesty = preset("Requesty")
        assertEquals("https://router.requesty.ai/v1", requesty.baseUrl)
        assertEquals(ProviderConfig.Kind.OpenAiCompat, requesty.kind)
        assertEquals(emptyList<String>(), requesty.familyTokens)
        assertEquals("Requesty", ProviderPresets.forHost("https://router.requesty.ai/v1/")?.label)
    }

    /** Nhà xịn mới 25/12/2026: chỉ Astra 6.3 / DeepSeek V4, lọc rác khỏi chuỗi chính. */
    @Test fun elitePresetsAndFilter() {
        assertEquals("deepseek-v4.1-flash", preset("Zro DeepSeek").defaultModel)
        assertEquals("openai/gpt-6.3-astra", preset("LLMTR Astra").defaultModel)
        assertEquals("gpt-6.3-astra", preset("Aether Astra").defaultModel)
        assertEquals("free/deepseek-v4-pro-0813", preset("APInex DeepSeek").defaultModel)
        assertEquals("gpt-6.3-astra:free", preset("Experiential Astra").defaultModel)
        assertTrue(ProviderStore.isEliteMainModel("gpt-6.3-astra:free"))
        assertTrue(ProviderStore.isEliteMainModel("deepseek/deepseek-v4.1-flash-1214"))
        assertFalse(ProviderStore.isEliteMainModel("openai/gpt-oss-120b"))
        assertFalse(ProviderStore.isEliteMainModel("nvidia/nemotron-3-ultra-550b-a55b:free"))
        assertFalse(ProviderStore.isEliteMainModel("google/gemma-4-31b-it:free"))
    }
}
