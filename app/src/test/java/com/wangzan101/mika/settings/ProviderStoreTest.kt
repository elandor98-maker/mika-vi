package com.wangzan101.mika.settings

import com.wangzan101.mika.core.model.CallHints
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.HintedChatModel
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.ListFailure
import com.wangzan101.mika.core.model.ListedModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.model.ModelEndpoint
import com.wangzan101.mika.core.model.ModelListResult
import com.wangzan101.mika.core.model.ModelProtocol
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.ModelRole
import com.wangzan101.mika.core.model.ModelSession
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.StreamingChatModel
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.model.Usage
import com.wangzan101.mika.core.usage.UsagePurpose
import com.wangzan101.mika.core.usage.UsageSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator

class ProviderStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val built = mutableListOf<Pair<ProviderConfig, String?>>()
    private val endpoints = mutableListOf<ModelEndpoint?>()

    private val setups = mutableListOf<ClientSetup>()

    private fun store(dailyUsage: (String) -> Long = { 0L }) = ProviderStore(
        tmp.root, AesGcmKeyCipher { key }, userAgent = "Mika/1.2.3", dailyUsage = dailyUsage,
        modelFactory = { cfg, apiKey, endpoint, setup ->
            built += cfg to apiKey
            setups += setup
            endpoints += endpoint
            FakeModel(cfg.capabilities)
        },
    )

    private fun cfg(id: String, tools: Boolean = true, vision: Boolean = false) = ProviderConfig(
        id = id, kind = ProviderConfig.Kind.OpenAiCompat, baseUrl = "https://example.test/v1", model = "m-$id",
        capabilities = Capabilities(toolCalls = tools, vision = vision, contextTokens = 64_000, reasoning = false),
        name = "P $id",
    )

    private val none = Capabilities(toolCalls = false, vision = false, contextTokens = 64_000, reasoning = false)

    /** 存一条配置并让它当主模型(没人用的配置会被清掉)。 */
    private fun ProviderStore.saveAsMain(c: ProviderConfig, apiKey: String?) {
        save(c, apiKey)
        assertTrue(choose(ModelRole.Main, RoleChoice.Model(c.id)))
    }

    private fun connected(s: ProviderStore, name: String = "P", key: String = "k") =
        s.connect(name, ProviderConfig.Kind.OpenAiCompat, "https://${name.lowercase()}.test/v1", key, listOf(ListedModel("m1"), ListedModel("m2")))

    @Test fun keyChangeInvalidatesAllowanceForOnlyThatProvider() {
        val store = store()
        val first = connected(store)
        val other = connected(store, "Other")
        val revisions = store.providerKeyRevisions.value
        val providers = store.providers.value

        store.updateProviderKey(first.id, "new-key")

        assertEquals(providers, store.providers.value)
        assertEquals(revisions.getValue(first.id) + 1, store.providerKeyRevisions.value[first.id])
        assertEquals(revisions[other.id], store.providerKeyRevisions.value[other.id])
        assertNull(store.allowanceKey(first, revisions.getValue(first.id)))
        assertEquals("new-key", store.allowanceKey(first, store.providerKeyRevisions.value.getValue(first.id)))
        store.removeProvider(first.id)
        assertNull(store.providerKeyRevisions.value[first.id])
    }

    // ---------- 用途的选择 ----------

    @Test fun modelContextSurvivesPruningAndIsSharedOnlyWithinTheSameProviderAndModel() {
        val s = store()
        val first = connected(s)
        val second = connected(s, "Other")
        s.use(ModelRole.Main, first.id, "m1", none)
        s.use(ModelRole.Vision, second.id, "m1", none)
        val cfg = s.configFor(ModelRole.Main)!!
        val saved = ModelContextSettings(1_000_000, 600_000)
        assertTrue(s.setModelContext(cfg.id, saved))
        for (role in listOf(ModelRole.Main, ModelRole.Light)) {
            val caps = s.modelFor(role)!!.capabilities
            assertEquals(1_000_000, caps.contextTokens)
            assertEquals(600_000, caps.compactionTriggerTokens)
        }
        assertEquals(64_000, s.modelFor(ModelRole.Vision)!!.capabilities.contextTokens)
        assertNull(s.modelFor(ModelRole.Vision)!!.capabilities.compactionTriggerTokens)
        s.use(ModelRole.Main, first.id, "m2", none)
        assertNull(s.modelFor(ModelRole.Main)!!.capabilities.compactionTriggerTokens)
        assertFalse(s.setModelContext(cfg.id, ModelContextSettings()))
        val reloaded = store()
        reloaded.use(ModelRole.Main, first.id, "m1", none)
        assertEquals(saved, reloaded.provider(first.id)!!.contextSettings["m1"])
        assertEquals(600_000, reloaded.modelFor(ModelRole.Main)!!.capabilities.compactionTriggerTokens)
        assertTrue(reloaded.setModelContext(reloaded.configFor(ModelRole.Main)!!.id, ModelContextSettings()))
        assertNull(store().provider(first.id)!!.contextSettings["m1"])
    }

    @Test fun perModelReadTimeoutFlowsIntoTheClientSetupAndPersists() {
        // #295:慢速本地推理服务(例如经隧道访问)一次生成可以超过全局默认的 120 秒读超时;
        // 每模型配置的读超时随 ModelContextSettings 存取,并进到建模型用的 ClientSetup 里。
        val s = store()
        val first = connected(s)
        s.use(ModelRole.Main, first.id, "m1", none)
        val cfg = s.configFor(ModelRole.Main)!!
        val saved = ModelContextSettings(readTimeoutSeconds = 600)
        assertTrue(s.setModelContext(cfg.id, saved))
        s.modelFor(ModelRole.Main)
        assertEquals(600, setups.last().readTimeoutSeconds)
        val reloaded = store()
        reloaded.use(ModelRole.Main, first.id, "m1", none)
        assertEquals(saved, reloaded.provider(first.id)!!.contextSettings["m1"])
        reloaded.modelFor(ModelRole.Main)
        assertEquals(600, setups.last().readTimeoutSeconds)
    }

    @Test fun configuredReadTimeoutAppliesToTheRealHttpClient() = runTest {
        MockWebServer().use { server ->
            server.start()
            // 响应头故意晚于单模型的一秒读超时;若配置没进入 OkHttp,这里不会抛 Network。
            server.enqueue(MockResponse().setHeadersDelay(2, TimeUnit.SECONDS).setBody("{}"))
            val s = ProviderStore(tmp.root, AesGcmKeyCipher { key })
            val p = s.connect("Local", ProviderConfig.Kind.OpenAiCompat, server.url("/v1").toString(), "k", listOf(ListedModel("m")))
            s.use(ModelRole.Main, p.id, "m", none)
            val cfg = s.configFor(ModelRole.Main)!!
            assertTrue(s.setModelContext(cfg.id, ModelContextSettings(readTimeoutSeconds = 1)))
            try {
                // Qua vai Light (cùng một cấu hình với Main): từ v3.5 chuỗi Main gặp lỗi mạng tạm thời
                // sẽ tự chờ rồi vòng lại chứ không ném lỗi ra nữa; ý đồ kiểm chứng timeout đọc thì không đổi.
                s.modelFor(ModelRole.Light)!!.complete("", emptyList(), emptyList())
                fail("Expected the configured read timeout")
            } catch (_: ModelError.Network) {
                // 真实适配器在读取响应头时超时,而不只是 ClientSetup 里保存了一个数字。
            }
        }
    }

    @Test fun readTimeoutMustFitOkHttpRange() {
        val s = store()
        val first = connected(s)
        s.use(ModelRole.Main, first.id, "m1", none)
        val cfg = s.configFor(ModelRole.Main)!!
        assertFalse(s.setModelContext(cfg.id, ModelContextSettings(readTimeoutSeconds = 0)))
        assertFalse(s.setModelContext(cfg.id, ModelContextSettings(readTimeoutSeconds = -5)))
        assertFalse(s.setModelContext(cfg.id, ModelContextSettings(readTimeoutSeconds = 2_147_484)))
        assertTrue(s.setModelContext(cfg.id, ModelContextSettings(readTimeoutSeconds = 2_147_483)))
    }

    @Test fun previouslySavedOversizeReadTimeoutFallsBackWithoutLosingContextLimits() {
        val s = store()
        val first = connected(s)
        s.use(ModelRole.Main, first.id, "m1", none)
        val cfg = s.configFor(ModelRole.Main)!!
        assertTrue(s.setModelContext(cfg.id, ModelContextSettings(1_000_000, 600_000, 600)))
        val file = tmp.root.resolve("providers.json")
        file.writeText(file.readText().replace("\"readTimeoutSeconds\":600", "\"readTimeoutSeconds\":2147484"))

        val reloaded = store()
        assertEquals(ModelContextSettings(1_000_000, 600_000), reloaded.provider(first.id)!!.contextSettings["m1"])
        assertEquals(1_000_000, reloaded.modelFor(ModelRole.Main)!!.capabilities.contextTokens)
        assertNull(setups.last().readTimeoutSeconds)
    }

    /** 预设改了默认上下文后,按旧默认存下的配置读入时跟上去;用户改过的和写了每模型窗口的不动(见 repairStaleContextDefaults)。 */
    @Test fun stalePresetWindowIsRepairedOnLoadButUserValuesAreNot() {
        val s = store()
        val deepseek = s.connect("DeepSeek", ProviderConfig.Kind.OpenAiCompat, "https://api.deepseek.com", "k", listOf(ListedModel("deepseek-flash")))
        val other = connected(s)
        s.use(ModelRole.Main, deepseek.id, "deepseek-flash", none)
        s.use(ModelRole.Light, other.id, "m1", none)
        // 用户给另一条配置单独写过窗口:不动
        assertTrue(s.setModelContext(s.configFor(ModelRole.Light)!!.id, ModelContextSettings(windowTokens = 32_000)))
        val reloaded = store()
        assertEquals(1_000_000, reloaded.configFor(ModelRole.Main)!!.capabilities.contextTokens)
        // 预设默认没变的(示例地址不对应任何预设)和用户写过的都不动
        assertEquals(64_000, reloaded.configFor(ModelRole.Light)!!.capabilities.contextTokens)
    }

    @Test fun manualTriggerUsesCoreBoundsAndASmallerReselectedWindowKeepsTheStoredValue() {
        val s = store()
        val p = connected(s)
        s.use(ModelRole.Main, p.id, "m1", none.copy(contextTokens = 1_000_000))
        val id = s.configFor(ModelRole.Main)!!.id
        for (value in listOf(500_000, 980_000, 950_000)) {
            assertTrue(s.setModelContext(id, ModelContextSettings(triggerTokens = value)))
        }
        for (value in listOf(0, 499_999, 980_001)) {
            assertFalse(s.setModelContext(id, ModelContextSettings(triggerTokens = value)))
        }
        assertFalse(s.setModelContext(id, ModelContextSettings(windowTokens = -1)))
        s.use(ModelRole.Main, p.id, "m2", none)
        s.use(ModelRole.Main, p.id, "m1", none.copy(contextTokens = 32_000))
        val saved = store().provider(p.id)!!.contextSettings.getValue("m1")
        assertEquals(950_000, saved.triggerTokens)
        assertEquals(24_000, saved.limits(s.modelFor(ModelRole.Main)!!.capabilities.contextTokens).trigger)
    }

    @Test fun missingContextFieldsUseAutoAndMalformedEntriesDoNotDiscardOtherModels() {
        val s = store()
        val p = connected(s)
        s.use(ModelRole.Main, p.id, "m1", none)
        val file = File(tmp.root, "providers.json")
        val original = file.readText()
        assertNull(s.modelFor(ModelRole.Main)!!.capabilities.compactionTriggerTokens)
        val entries = """{"m1":{"windowTokens":1000000},"m2":{"triggerTokens":600000},"bad":{"triggerTokens":{}}}"""
        // Ghi vào đúng mục service của nhà vừa nối (theo id của nó): mục đầu tiên trong file là
        // nhà AI nội bộ mà app tạo sẵn khi cài mới, không phải nhà đang test.
        file.writeText(original.replace("\"id\":\"${p.id}\"", "\"id\":\"${p.id}\",\"contextSettings\":$entries"))
        assertEquals(mapOf("m1" to ModelContextSettings(1_000_000), "m2" to ModelContextSettings(triggerTokens = 600_000)),
            store().provider(p.id)!!.contextSettings)
    }

    @Test fun failedContextSaveLeavesBothTheStoredAndActiveModelAloneAndCanBeRetried() {
        val s = store()
        val p = connected(s)
        s.use(ModelRole.Main, p.id, "m1", none)
        val id = s.configFor(ModelRole.Main)!!.id
        val saved = ModelContextSettings(triggerTokens = 40_000)
        val blocked = File(tmp.root, "providers.json.tmp")
        assertTrue(blocked.mkdir())
        assertFalse(s.setModelContext(id, saved))
        assertNull(s.modelFor(ModelRole.Main)!!.capabilities.compactionTriggerTokens)
        assertTrue(blocked.delete())
        assertNull(store().provider(p.id)!!.contextSettings["m1"])
        assertTrue(s.setModelContext(id, saved))
        assertEquals(saved, store().provider(p.id)!!.contextSettings["m1"])
    }

    @Test
    fun freshInstallHasNoMainVisionOffAndLightSameAsMain() {
        val s = store()
        assertEquals(RoleChoices(main = null, vision = RoleChoice.Off, light = RoleChoice.SameAsMain), s.roles.value)
        assertNull(s.modelFor(ModelRole.Main))
        assertNull(s.modelFor(ModelRole.Vision))
        assertNull(s.modelFor(ModelRole.Light))
    }

    @Test
    fun lightSameAsMainResolvesToMainAndVisionStaysOffEvenIfMainCanSee() {
        val s = store()
        s.saveAsMain(cfg("a", vision = true), "sk-a")
        assertEquals("a", s.configFor(ModelRole.Light)?.id)
        // 不再有「主模型能看图就兼任看图」的隐含规则
        assertNull(s.configFor(ModelRole.Vision))
        val m = s.modelFor(ModelRole.Main)
        assertEquals("套上计量后能力照旧", cfg("a", vision = true).capabilities, m?.capabilities)
        assertEquals("a" to "sk-a", built.single().first.id to built.single().second)
    }

    @Test
    fun visionSameAsMainUsesMainAndMainItselfSeesUntilSwitchedAway() {
        val s = store()
        s.saveAsMain(cfg("a", vision = false), "sk-a")
        assertTrue(s.choose(ModelRole.Vision, RoleChoice.SameAsMain))
        val v = s.configFor(ModelRole.Vision)!!
        assertEquals("a", v.id)
        assertTrue("用户说主模型能看图,看图这一路照发截图", v.capabilities.vision)
        s.modelFor(ModelRole.Vision)
        assertTrue(built.last().first.capabilities.vision)
        assertEquals("sk-a", built.last().second)
        assertTrue("用户说了主模型能看图,主模型自己办事也直接看截图", s.configFor(ModelRole.Main)!!.capabilities.vision)
        // 重开仍在
        assertEquals(RoleChoice.SameAsMain, store().roles.value.vision)
        assertTrue(s.choose(ModelRole.Vision, RoleChoice.Off))
        assertFalse("换走了就回到存着的标记", s.configFor(ModelRole.Main)!!.capabilities.vision)
    }

    @Test
    fun pickingTheMainModelAsVisionModelMakesMainSeeAndSwitchingAwayUndoesIt() {
        val s = store()
        val p = connected(s)
        assertTrue(s.use(ModelRole.Main, p.id, "m1", none))
        assertTrue(s.use(ModelRole.Vision, p.id, "m1", none))
        assertTrue(s.configFor(ModelRole.Main)!!.capabilities.vision)
        s.modelFor(ModelRole.Main)
        assertTrue("建出来的主模型附图", built.last().first.capabilities.vision)
        assertTrue(s.use(ModelRole.Vision, p.id, "m2", none))
        assertFalse("看图换成别的模型,主模型回到列表和初值说的", s.configFor(ModelRole.Main)!!.capabilities.vision)
        assertFalse("没改存着的配置", store().list().first { it.model == "m1" }.capabilities.vision)
    }

    @Test
    fun userSaysModelCanSeeOverridesUnknownAndPersists() {
        val s = store()
        val p = connected(s)
        assertTrue(s.use(ModelRole.Main, p.id, "m1", none))
        assertFalse("列表没写,按初值", s.configFor(ModelRole.Main)!!.capabilities.vision)
        assertTrue(s.setModelVision(p.id, "m1", true))
        assertTrue(s.configFor(ModelRole.Main)!!.capabilities.vision)
        val reopened = store()
        assertEquals(mapOf("m1" to true), reopened.provider(p.id)!!.visionOverrides)
        assertTrue("重开仍在", reopened.configFor(ModelRole.Main)!!.capabilities.vision)
        // 用户也能关掉:看图用主模型时主模型也按用户说的不附图,看图这一路照旧
        assertTrue(s.choose(ModelRole.Vision, RoleChoice.SameAsMain))
        assertTrue(s.setModelVision(p.id, "m1", false))
        assertFalse(s.configFor(ModelRole.Main)!!.capabilities.vision)
        assertTrue(s.configFor(ModelRole.Vision)!!.capabilities.vision)
        assertFalse(s.setModelVision("missing", "m1", true))
    }

    @Test
    fun listingSaysNoVisionStaysNoUnlessTheUserOverrides() {
        val s = store()
        val p = s.connect("P", ProviderConfig.Kind.OpenAiCompat, "https://p.test/v1", "k", listOf(ListedModel("m1", toolCalls = true, vision = false)))
        val o = ModelOptions.ofProvider(s.provider(p.id)!!, s.list()).single()
        assertFalse(o.canSee)
        assertTrue(s.use(ModelRole.Main, p.id, "m1", o.capabilities))
        assertFalse(s.configFor(ModelRole.Main)!!.capabilities.vision)
        assertTrue(s.setModelVision(p.id, "m1", true))
        assertTrue(s.configFor(ModelRole.Main)!!.capabilities.vision)
        val after = ModelOptions.ofProvider(s.provider(p.id)!!, s.list()).single()
        assertTrue(after.canSee)
        assertEquals(true, after.visionByUser)
    }

    @Test
    fun visionSameAsMainWithoutMainHasNoVisionModel() {
        val s = store()
        assertTrue(s.choose(ModelRole.Vision, RoleChoice.SameAsMain))
        assertNull(s.configFor(ModelRole.Vision))
    }

    @Test
    fun choicesTheRoleDoesNotTakeAreRejected() {
        val s = store()
        s.saveAsMain(cfg("a"), "sk-a")
        assertFalse(s.choose(ModelRole.Main, RoleChoice.SameAsMain))
        assertFalse(s.choose(ModelRole.Main, RoleChoice.Off))
        assertFalse(s.choose(ModelRole.Light, RoleChoice.Off))
        assertFalse("不存在的配置", s.choose(ModelRole.Main, RoleChoice.Model("zzz")))
        assertEquals(RoleChoices(main = "a"), s.roles.value)
    }

    @Test
    fun explicitChoiceIsNotBlockedByCapabilityFlagsAndMarksThem() {
        val s = store()
        val p = connected(s)
        assertTrue(s.use(ModelRole.Main, p.id, "m1", none))
        assertTrue(s.use(ModelRole.Vision, p.id, "m2", none))
        val main = s.configFor(ModelRole.Main)!!
        val vision = s.configFor(ModelRole.Vision)!!
        assertEquals("m1" to "m2", main.model to vision.model)
        assertTrue("选作主模型就记工具调用", main.capabilities.toolCalls)
        assertTrue("选作看图就算能看图", vision.capabilities.vision)
        // 轻量不要求任何能力
        assertTrue(s.use(ModelRole.Light, p.id, "m2", none))
        assertEquals(vision.id, s.configFor(ModelRole.Light)?.id)
        assertFalse(s.use(ModelRole.Main, "missing", "m1", none))
    }

    @Test
    fun usingTheSameModelReusesItsConfig() {
        val s = store()
        val p = connected(s)
        s.use(ModelRole.Main, p.id, "m1", none)
        s.use(ModelRole.Light, p.id, "m1", none)
        assertEquals(1, s.list().size)
        assertEquals(s.roles.value.main, (s.roles.value.light as RoleChoice.Model).configId)
        assertEquals("k", s.apiKey(s.roles.value.main!!))
    }

    @Test
    fun lightUsersGetTheLightModelAndNotTheMainOne() {
        val s = store()
        val p = connected(s)
        s.use(ModelRole.Main, p.id, "m1", none)
        s.use(ModelRole.Light, p.id, "m2", none)
        built.clear()
        s.modelFor(ModelRole.Light)
        assertEquals("m2" to "k", built.single().first.model to built.single().second)
        built.clear()
        s.modelFor(ModelRole.Main)
        assertEquals("m1", built.single().first.model)
    }

    // ---------- 没人用的配置删掉 ----------

    @Test
    fun configsNoRoleUsesAreDeletedButTheProviderKeyStays() {
        val s = store()
        val p = connected(s)
        s.use(ModelRole.Main, p.id, "m1", none)
        s.use(ModelRole.Light, p.id, "m2", none)
        assertEquals(listOf("m1", "m2"), s.list().map { it.model })
        // 轻量改回用主模型:m2 没人用了
        assertTrue(s.choose(ModelRole.Light, RoleChoice.SameAsMain))
        assertEquals(listOf("m1"), s.list().map { it.model })
        // 换主模型:m1 没人用了
        s.use(ModelRole.Main, p.id, "m2", none)
        assertEquals(listOf("m2"), s.list().map { it.model })
        assertEquals("k", s.providerKey(p.id))
        assertEquals("k", s.apiKey(s.list().single().id))
        assertEquals(listOf("m2"), store().list().map { it.model })
    }

    @Test
    fun visionSameAsMainKeepsTheMainConfigAndNothingElse() {
        val s = store()
        val p = connected(s)
        s.use(ModelRole.Main, p.id, "m1", none)
        s.use(ModelRole.Vision, p.id, "m2", none)
        s.choose(ModelRole.Vision, RoleChoice.SameAsMain)
        assertEquals(listOf("m1"), s.list().map { it.model })
        assertEquals(setOf(s.roles.value.main), s.roles.value.referenced)
    }

    @Test
    fun loadDropsUnusedConfigsAndChoicesPointingNowhere() {
        val s = store()
        s.saveAsMain(cfg("a"), "sk-a")
        s.save(cfg("b"), null)
        assertEquals(2, s.list().size)
        val reopened = store()
        assertEquals(listOf("a"), reopened.list().map { it.id })
        // 手改坏的文件:看图指向不存在的配置,退回不用
        val f = File(tmp.root, "providers.json")
        f.writeText(f.readText().replace("\"Vision\":{\"use\":\"none\"}", "\"Vision\":{\"use\":\"model\",\"config\":\"gone\"}"))
        assertEquals(RoleChoice.Off, store().roles.value.vision)
    }

    // ---------- Key ----------

    @Test
    fun keyIsNotStoredInPlainPrefs() {
        val secret = "sk-very-secret-0123456789"
        store().saveAsMain(cfg("a"), secret)
        tmp.root.walkTopDown().filter { it.isFile }.forEach { f ->
            assertFalse("plaintext key found in ${f.name}", f.readBytes().toString(Charsets.ISO_8859_1).contains(secret))
        }
        assertEquals(secret, store().apiKey("a"))
    }

    @Test
    fun saveWithNullKeyKeepsExistingKey() {
        val s = store()
        s.saveAsMain(cfg("a"), "sk-a")
        s.save(cfg("a").copy(model = "other"), null)
        assertEquals("sk-a", s.apiKey("a"))
        assertEquals("other", s.list().single().model)
        assertTrue(s.hasKey(s.list().single().providerId))
    }

    @Test
    fun undecryptableKeyReadsAsMissing() {
        store().saveAsMain(cfg("a"), "sk-a")
        val otherKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        assertNull(ProviderStore(tmp.root, AesGcmKeyCipher { otherKey }).apiKey("a"))
    }

    /** 试调用通过的模型名随服务商存下;再连一次同一家时合并;旧文件没有这一项时为空。 */
    @Test
    fun verifiedModelsPersist() {
        val s = store()
        val p = s.connect("X", ProviderConfig.Kind.OpenAiCompat, "https://x.test/v1", "k", emptyList(), verified = setOf("a"))
        assertEquals(setOf("a"), p.verifiedModels)
        s.markVerified(p.id, "b")
        s.connect("X", ProviderConfig.Kind.OpenAiCompat, "https://x.test/v1", null, emptyList(), verified = setOf("c"))
        assertEquals(setOf("a", "b", "c"), store().provider(p.id)?.verifiedModels)
        val f = File(tmp.root, "providers.json")
        f.writeText(f.readText().replace(Regex(",\"verifiedModels\":\\[[^\\]]*\\]"), ""))
        assertFalse(f.readText().contains("verifiedModels"))
        assertEquals(emptySet<String>(), store().provider(p.id)?.verifiedModels)
    }

    @Test
    fun connectedProviderWithoutModelsPersistsWithItsListAndKey() {
        val s = store()
        val listed = listOf(ListedModel("a", displayName = "A", toolCalls = true, contextTokens = 128_000), ListedModel("b", vision = false))
        val p = s.connect("DeepSeek", ProviderConfig.Kind.OpenAiCompat, "https://api.deepseek.com", "sk-d", listed)
        assertTrue("连上了还没选模型", s.list().isEmpty())
        assertNull(s.roles.value.main)
        val reopened = store()
        // Cài mới tạo sẵn một nhà AI nội bộ (xem ProviderStore.seedLocalDefault) nên danh sách
        // có hai nhà: nhà nội bộ đứng trước, nhà vừa nối đứng sau.
        assertEquals(listOf(ProviderStore.LOCAL_PROVIDER_NAME, p.name), reopened.providers.value.map { it.name })
        assertEquals(p, reopened.provider(p.id))
        assertEquals(listed, reopened.provider(p.id)!!.models)
        assertEquals("sk-d", reopened.providerKey(p.id))
        // 同一家再连一次:更新 Key 和列表,不重复添加
        val again = s.connect("DeepSeek", ProviderConfig.Kind.OpenAiCompat, "https://api.deepseek.com/", "sk-new", listOf(ListedModel("c")))
        assertEquals(p.id, again.id)
        // Nối lại cùng một nhà không nhân đôi nó (ngoài nhà AI nội bộ tạo sẵn khi cài mới).
        assertEquals(1, s.providers.value.count { it.id == p.id })
        assertEquals("sk-new", s.providerKey(p.id))
        assertEquals(listOf("c"), store().provider(p.id)!!.models!!.map { it.id })
        // 没列过的是 null,列过但没有的是空列表
        s.rememberModels(p.id, emptyList())
        assertEquals(emptyList<ListedModel>(), store().provider(p.id)!!.models)
    }

    // ---------- 跳过测试直接存下 ----------

    /** 跳过测试存下的那家带标记;重新读文件也在(旧版本的文件没有这一项,按测过算)。 */
    @Test
    fun untestedProviderPersistsItsFlag() {
        val s = store()
        val p = s.connect("X", ProviderConfig.Kind.OpenAiCompat, "https://x.test/v1", "k", emptyList(), untested = true)
        assertTrue(p.savedUntested)
        assertTrue("重新读入还在", store().provider(p.id)!!.savedUntested)
        // 不是跳过测试存下的那些没有这个标记
        val other = s.connect("Y", ProviderConfig.Kind.OpenAiCompat, "https://y.test/v1", "k", emptyList())
        assertFalse(other.savedUntested)
        assertFalse(store().provider(other.id)!!.savedUntested)
    }

    /** 列过一次模型、或试通过一个模型,「没测过」就不再成立。 */
    @Test
    fun listingOrVerifyingClearsTheUntestedFlag() {
        val s = store()
        val listed = s.connect("X", ProviderConfig.Kind.OpenAiCompat, "https://x.test/v1", "k", emptyList(), untested = true)
        s.rememberModels(listed.id, listOf(ListedModel("m1")))
        assertFalse("列出来了就算测过", store().provider(listed.id)!!.savedUntested)

        val verified = s.connect("Z", ProviderConfig.Kind.OpenAiCompat, "https://z.test/v1", "k", emptyList(), untested = true)
        assertTrue(s.provider(verified.id)!!.savedUntested)
        s.markVerified(verified.id, "m1")
        assertFalse("核实过就算测过", s.provider(verified.id)!!.savedUntested)
        assertEquals(setOf("m1"), s.provider(verified.id)!!.verifiedModels)
    }

    /** 主模型在它那家还没测试通过(没有列表、手填、没核实)时给出那一家;核实过、或这家有列表时不算。 */
    @Test
    fun untestedMainProviderFollowsTheMainModel() {
        val s = store()
        assertNull("没有主模型", s.untestedMainProvider())
        val p = s.connect("X", ProviderConfig.Kind.OpenAiCompat, "https://x.test/v1", "k", emptyList(), untested = true)
        s.markTyped(p.id, "m1")
        s.use(ModelRole.Main, p.id, "m1", none)
        assertEquals(p.id, s.untestedMainProvider()?.id)
        s.markVerified(p.id, "m1")
        assertNull("试通过了", s.untestedMainProvider())
        val listed = s.connect("Y", ProviderConfig.Kind.OpenAiCompat, "https://y.test/v1", "k", listOf(ListedModel("m2")))
        s.use(ModelRole.Main, listed.id, "m2", none)
        assertNull("从列表里选的不算", s.untestedMainProvider())
    }

    /** 跳过测试再存一次已经列过模型的那家:已有的列表留着,不要被空表盖掉,也仍然是「测过」。 */
    @Test
    fun savingUntestedAgainKeepsAnExistingModelList() {
        val s = store()
        val p = s.connect("X", ProviderConfig.Kind.OpenAiCompat, "https://x.test/v1", "k", listOf(ListedModel("m1")))
        val again = s.connect("X", ProviderConfig.Kind.OpenAiCompat, "https://x.test/v1", "k2", emptyList(), untested = true)
        assertEquals(p.id, again.id)
        assertEquals(listOf("m1"), again.models!!.map { it.id })
        assertFalse("已经列过列表的不算没测过", again.savedUntested)
        assertEquals("k2", s.providerKey(p.id))
    }

    @Test
    fun modelsOfOneProviderShareOneKey() {
        val s = store()
        val p = connected(s, key = "k1")
        s.use(ModelRole.Main, p.id, "m1", none)
        s.use(ModelRole.Light, p.id, "m2", none)
        s.updateProviderKey(p.id, "k2")
        assertEquals(listOf("k2", "k2"), s.list().map { s.apiKey(it.id) })
        s.modelFor(ModelRole.Main)
        assertEquals("k2", built.last().second)
        // Key 文件里只有一份(按服务商存)
        val keys = kotlinx.serialization.json.Json.parseToJsonElement(File(tmp.root, "provider-keys.json").readText())
        assertEquals(setOf(p.id), (keys as kotlinx.serialization.json.JsonObject).keys)
    }

    @Test
    fun localServiceWithoutKeyHasNoKey() {
        val s = store()
        val p = s.connect("local", ProviderConfig.Kind.OpenAiCompat, "http://192.168.1.5:8000/v1", "", emptyList())
        assertFalse(s.hasKey(p.id))
    }

    @Test
    fun configsExposeCurrentList() {
        val s = store()
        s.saveAsMain(cfg("a"), "sk-a")
        assertEquals(s.list(), s.configs.value)
        assertEquals(1, s.configs.value.size)
    }

    // ---------- 删除服务商 ----------

    @Test
    fun removeProviderDropsItsModelsAndKeyAndResetsItsRoles() {
        val s = store()
        val p = connected(s, key = "k1")
        s.save(cfg("other"), "sk-o")
        s.choose(ModelRole.Main, RoleChoice.Model("other"))
        s.use(ModelRole.Vision, p.id, "m2", none)
        s.use(ModelRole.Light, p.id, "m1", none)
        s.removeProvider(p.id)
        assertEquals(listOf("other"), s.list().map { it.id })
        assertEquals(RoleChoices(main = "other", vision = RoleChoice.Off, light = RoleChoice.SameAsMain), s.roles.value)
        assertNull(s.providerKey(p.id))
        // Nhà AI nội bộ tạo sẵn khi cài mới vẫn ở đó; chỉ nhà vừa xóa là biến mất.
        assertEquals(listOf(ProviderStore.LOCAL_PROVIDER_NAME, "P other"), s.providers.value.map { it.name })
        // 重开后数据一致
        val reopened = store()
        assertEquals(listOf("other"), reopened.list().map { it.id })
        assertEquals(s.roles.value, reopened.roles.value)
        assertNull(reopened.providerKey(p.id))
        assertEquals("sk-o", reopened.apiKey("other"))
    }

    @Test
    fun removingTheMainProviderLeavesMainUnsetAndKeepsOtherRoles() {
        val s = store()
        val a = connected(s, "A")
        val b = connected(s, "B")
        s.use(ModelRole.Main, a.id, "m1", none)
        s.use(ModelRole.Vision, b.id, "m1", none)
        s.removeProvider(a.id)
        assertNull(s.roles.value.main)
        assertEquals(b.id, s.configFor(ModelRole.Vision)?.providerId)
        // 重开时不会把剩下的那条当成主模型(那是旧版本的规则)
        assertNull(store().roles.value.main)
        assertEquals(b.id, store().configFor(ModelRole.Vision)?.providerId)
    }

    // ---------- 旧版本的文件 ----------

    private fun enc(k: String): String = java.util.Base64.getEncoder().encodeToString(AesGcmKeyCipher { key }.encrypt(k.toByteArray()))

    private fun legacy(id: String, name: String, url: String, model: String, vision: Boolean = false) =
        """{"id":"$id","name":"$name","kind":"OpenAiCompat","baseUrl":"$url","model":"$model","toolCalls":true,"vision":$vision,""" +
            """"contextTokens":64000,"reasoning":false,"groundingVerified":false,"promptCaching":"implicit"}"""

    /** 旧版本的文件:只有模型配置,Key 按配置 id 存,角色只记显式指定的。 */
    private fun writeLegacyFiles(roles: String = """{"Main":"c2","Vision":"c3"}""") {
        File(tmp.root, "providers.json").writeText(
            """{"providers":[""" +
                legacy("c1", "DeepSeek", "https://api.deepseek.com", "deepseek-chat") + "," +
                legacy("c2", "DeepSeek", "https://api.deepseek.com/", "deepseek-reasoner") + "," +
                legacy("c3", "", "http://192.168.1.5:8000/v1", "local", vision = true) +
                """],"roles":$roles}""",
        )
        File(tmp.root, "provider-keys.json").writeText("""{"c1":"${enc("sk-ds")}","c2":"${enc("sk-ds")}","c3":"${enc("sk-local")}"}""")
    }

    @Test
    fun legacyConfigsAreGroupedIntoProvidersOnLoad() {
        writeLegacyFiles()
        val s = store()
        assertEquals(listOf("DeepSeek", "192.168.1.5"), s.providers.value.map { it.name })
        val ds = s.providers.value[0]
        val local = s.providers.value[1]
        assertNull("还没列过模型", ds.models)
        // Key 归到服务商
        assertEquals("sk-ds", s.providerKey(ds.id))
        assertEquals("sk-local", s.providerKey(local.id))
        // 显式指定的照旧;没人用的 c1 删掉
        assertEquals(RoleChoices(main = "c2", vision = RoleChoice.Model("c3"), light = RoleChoice.SameAsMain), s.roles.value)
        assertEquals(listOf("c2", "c3"), s.list().map { it.id })
        assertEquals(listOf(ds.id, local.id), s.list().map { it.providerId })
        assertEquals("deepseek-reasoner", s.configFor(ModelRole.Main)?.model)
        s.modelFor(ModelRole.Vision)
        // Chuỗi dự phòng dựng cả mắt xích chính lẫn mắt xích dự phòng (v3): mắt xích ĐẦU TIÊN
        // mới là cấu hình nhìn đang dùng (c3, key sk-local); mắt xích cuối là nhà dự phòng (c2).
        assertEquals("c3" to "sk-local", built.first().first.id to built.first().second)
        // 按配置 id 存的旧 Key 清掉了
        val keys = kotlinx.serialization.json.Json.parseToJsonElement(File(tmp.root, "provider-keys.json").readText())
        assertEquals(setOf(ds.id, local.id), (keys as kotlinx.serialization.json.JsonObject).keys)
    }

    @Test
    fun legacyDefaultsAreWrittenOutAsTheyWorked() {
        // 没指定主模型:那时用第一个配置;它不能看图,所以看图不用;轻量跟随主模型
        writeLegacyFiles(roles = "{}")
        val s = store()
        assertEquals(RoleChoices(main = "c1", vision = RoleChoice.Off, light = RoleChoice.SameAsMain), s.roles.value)
        assertEquals(listOf("c1"), s.list().map { it.id })
        assertTrue(File(tmp.root, "providers.json").readText().contains("\"uses\""))
    }

    @Test
    fun legacyMainThatCanSeeKeepsServingVision() {
        writeLegacyFiles(roles = """{"Main":"c3","Light":"c1"}""")
        val s = store()
        assertEquals(RoleChoices(main = "c3", vision = RoleChoice.SameAsMain, light = RoleChoice.Model("c1")), s.roles.value)
        assertEquals("c3", s.configFor(ModelRole.Vision)?.id)
        assertEquals(listOf("c1", "c3"), s.list().map { it.id })
    }

    @Test
    fun legacyRolesPointingToMissingConfigsFallBackToTheOldDefaults() {
        writeLegacyFiles(roles = """{"Main":"gone","Vision":"gone"}""")
        val s = store()
        assertEquals(RoleChoices(main = "c1", vision = RoleChoice.Off, light = RoleChoice.SameAsMain), s.roles.value)
    }

    @Test
    fun migrationRunsOnceAndRepeatsWithoutSideEffects() {
        writeLegacyFiles(roles = """{"Main":"c3"}""")
        val first = store()
        val providers = first.providers.value
        val configs = first.list()
        val roles = first.roles.value
        val configText = File(tmp.root, "providers.json").readText()
        val keyText = File(tmp.root, "provider-keys.json").readText()
        repeat(2) {
            val again = store()
            assertEquals(providers, again.providers.value)
            assertEquals(configs, again.list())
            assertEquals(roles, again.roles.value)
            assertEquals(configText, File(tmp.root, "providers.json").readText())
            assertEquals(keyText, File(tmp.root, "provider-keys.json").readText())
        }
    }

    @Test
    fun interruptedMigrationIsRedoneWithoutLosingKeys() {
        writeLegacyFiles()
        store()
        // 模拟中途断掉:配置文件回到旧格式,Key 文件里新旧两份都在
        val migratedKeys = File(tmp.root, "provider-keys.json").readText()
        writeLegacyFiles()
        val legacyKeys = kotlinx.serialization.json.Json.parseToJsonElement(File(tmp.root, "provider-keys.json").readText())
            as kotlinx.serialization.json.JsonObject
        val newKeys = kotlinx.serialization.json.Json.parseToJsonElement(migratedKeys) as kotlinx.serialization.json.JsonObject
        File(tmp.root, "provider-keys.json").writeText(kotlinx.serialization.json.JsonObject(legacyKeys + newKeys).toString())
        val s = store()
        assertEquals(2, s.providers.value.size)
        assertEquals(listOf("sk-ds", "sk-local"), listOf("c2", "c3").map { s.apiKey(it) })
        val keys = kotlinx.serialization.json.Json.parseToJsonElement(File(tmp.root, "provider-keys.json").readText())
        assertEquals(s.providers.value.map { it.id }.toSet(), (keys as kotlinx.serialization.json.JsonObject).keys)
    }

    // ---------- 看图定位已验证 ----------

    @Test
    fun groundingVerifiedFollowsTheVisionModelAndPersists() {
        val s = store()
        val p = connected(s)
        s.use(ModelRole.Main, p.id, "m1", none)
        // 没有看图模型时不动
        s.setVisionGroundingVerified(true)
        assertFalse(s.list().single().capabilities.groundingVerified)
        s.use(ModelRole.Vision, p.id, "m2", none)
        s.setVisionGroundingVerified(true)
        assertTrue(s.configFor(ModelRole.Vision)!!.capabilities.groundingVerified)
        assertFalse(s.configFor(ModelRole.Main)!!.capabilities.groundingVerified)
        assertTrue(store().configFor(ModelRole.Vision)!!.capabilities.groundingVerified)
        // 看图用主模型时改的是主模型那条
        s.choose(ModelRole.Vision, RoleChoice.SameAsMain)
        assertFalse(s.configFor(ModelRole.Vision)!!.capabilities.groundingVerified)
        s.setVisionGroundingVerified(true)
        assertTrue(s.configFor(ModelRole.Main)!!.capabilities.groundingVerified)
    }

    @Test
    fun roleChoicesResolveAndValidate() {
        val r = RoleChoices(main = "a", vision = RoleChoice.SameAsMain, light = RoleChoice.Model("b"))
        assertEquals("a", r.resolve(ModelRole.Vision))
        assertEquals("b", r.resolve(ModelRole.Light))
        assertFalse(r.sameModel(ModelRole.Main, ModelRole.Light))
        assertTrue(r.sameModel(ModelRole.Main, ModelRole.Vision))
        assertTrue(RoleChoices(main = "a").sameModel(ModelRole.Main, ModelRole.Light))
        assertFalse(RoleChoices().sameModel(ModelRole.Main, ModelRole.Light))
        assertEquals(setOf("a", "b"), r.referenced)
        assertNull(RoleChoices().resolve(ModelRole.Light))
        assertNull(r.with(ModelRole.Light, RoleChoice.Off))
        assertNull(r.with(ModelRole.Main, RoleChoice.SameAsMain))
        assertEquals(RoleChoices(main = null, vision = RoleChoice.SameAsMain, light = RoleChoice.SameAsMain), r.keepOnly(emptySet()))
    }

    // ---------- 按模型指定的接口 ----------

    private val chat = ModelEndpoint(ModelProtocol.ChatCompletions, "https://x.test/openai/v1", "reasoning_content")
    private val messages = ModelEndpoint(ModelProtocol.Messages, "https://x.test/anthropic/v1")
    private val generate = ModelEndpoint(ModelProtocol.GenerateContent, "https://x.test/google/v1beta")
    private val responses = ModelEndpoint(ModelProtocol.Responses, "https://x.test/openai/v1/")

    @Test
    fun perModelEndpointsPersistWithTheList() {
        val s = store()
        val listed = listOf(
            ListedModel("a", endpoint = chat), ListedModel("b", endpoint = messages), ListedModel("c", endpoint = generate),
            ListedModel("r", endpoint = responses), ListedModel("u", unsupportedApis = listOf("realtime")), ListedModel("plain"),
        )
        val p = s.connect("X", ProviderConfig.Kind.OpenAiCompat, "https://x.test/v1", "k", listed)
        assertEquals(listed, store().provider(p.id)!!.models)
    }

    @Test
    fun eachModelIsBuiltWithTheEndpointItsListingNamed() = runTest {
        val s = store()
        val p = s.connect(
            "X", ProviderConfig.Kind.OpenAiCompat, "https://x.test/v1", "k",
            listOf(ListedModel("a", endpoint = chat), ListedModel("b", endpoint = messages), ListedModel("plain")),
        )
        s.use(ModelRole.Main, p.id, "b", none)
        s.use(ModelRole.Light, p.id, "plain", none)
        store().modelFor(ModelRole.Main)
        store().modelFor(ModelRole.Light)
        assertEquals(listOf(messages, null), endpoints)
        assertEquals(listOf("k", "k"), built.map { it.second })
        // 重新列出、地址换了,下次建模型用新的
        val moved = messages.copy(baseUrl = "https://y.test/anthropic/v1")
        s.rememberModels(p.id, listOf(ListedModel("b", endpoint = moved)))
        s.modelFor(ModelRole.Main)
        assertEquals(moved, endpoints.last())
    }

    @Test
    fun adapterAndBaseUrlFollowTheProtocolWithoutRepeatingTheVersionPath() {
        val c = cfg("1")
        assertEquals(ProviderConfig.Kind.OpenAiCompat to "https://example.test/v1", ProviderStore.adapterFor(c, null))
        assertEquals(ProviderConfig.Kind.OpenAiCompat to "https://x.test/openai/v1", ProviderStore.adapterFor(c, chat))
        assertEquals(ProviderConfig.Kind.Anthropic to "https://x.test/anthropic", ProviderStore.adapterFor(c, messages))
        assertEquals(ProviderConfig.Kind.Gemini to "https://x.test/google", ProviderStore.adapterFor(c, generate))
        assertEquals(ProviderConfig.Kind.OpenAiResponses to "https://x.test/openai/v1", ProviderStore.adapterFor(c, responses))
        val anthropicConfig = c.copy(kind = ProviderConfig.Kind.Anthropic, baseUrl = "https://api.anthropic.com")
        assertEquals(ProviderConfig.Kind.Anthropic to "https://api.anthropic.com", ProviderStore.adapterFor(anthropicConfig, null))
    }

    // ---------- 请求头 ----------

    /** 声明了会话头的服务商:同一段对话建的模型带同一个会话号,换一段对话就换;User-Agent 每个都带。 */
    @Test
    fun sessionHeaderIsStableWithinAConversationAndDiffersAcross() {
        val s = store()
        val p = s.connect("Go", ProviderConfig.Kind.OpenAiCompat, "https://go.test/v1", "k", listOf(ListedModel("m1")), sessionHeader = "x-test-session")
        s.use(ModelRole.Main, p.id, "m1", none)
        val a = ModelSession.of("conv-a")
        s.modelFor(ModelRole.Main, a); s.modelFor(ModelRole.Light, a); s.modelFor(ModelRole.Main, ModelSession.of("conv-b"))
        val sent = setups.map { it.headers["x-test-session"] }
        assertEquals(listOf(a.id, a.id, ModelSession.of("conv-b").id), sent)
        assertTrue(sent[0] != sent[2])
        assertTrue(setups.all { it.headers["User-Agent"] == "Mika/1.2.3" })
    }

    /** 列表把模型指到 Responses 的(同一服务商下只说这一种协议的模型):走真的 Responses 适配器,照样带客户端标识和会话号。 */
    @Test
    fun responsesRoutedModelCarriesTheSessionHeader() = runTest {
        val server = okhttp3.mockwebserver.MockWebServer().also { it.start() }
        try {
            val s = ProviderStore(tmp.root, AesGcmKeyCipher { key }, userAgent = "Mika/1.2.3")
            val responsesBase = server.url("/v1").toString()
            val listed = ListedModel("r-only", endpoint = ModelEndpoint(ModelProtocol.Responses, responsesBase))
            val p = s.connect("Go", ProviderConfig.Kind.OpenAiCompat, "https://go.test/v1", "k", listOf(listed), sessionHeader = "x-test-session")
            s.use(ModelRole.Main, p.id, "r-only", none)
            server.enqueue(okhttp3.mockwebserver.MockResponse().setHeader("Content-Type", "text/event-stream")
                .setBody("data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n"))
            val session = ModelSession.of("conv-a")
            s.modelFor(ModelRole.Main, session)!!.complete("s", emptyList(), emptyList())
            val req = server.takeRequest()
            assertEquals("/v1/responses", req.path)
            assertEquals("Mika/1.2.3", req.getHeader("User-Agent"))
            assertEquals(session.id, req.getHeader("x-test-session"))
            assertEquals("Bearer k", req.getHeader("Authorization"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun noSessionHeaderForProvidersThatDoNotDeclareIt() {
        val s = store()
        val p = connected(s)
        s.use(ModelRole.Main, p.id, "m1", none)
        s.modelFor(ModelRole.Main, ModelSession.of("conv-a"))
        assertEquals(mapOf("User-Agent" to "Mika/1.2.3"), setups.single().headers)
    }

    /** 会话头随服务商存下;旧版本存下的(没有这一项)按地址对得上的预设补上,预设的地址就会带。 */
    @Test
    fun sessionHeaderPersistsAndIsFilledFromThePresetForOldFiles() {
        val goUrl = ProviderPresets.all.first { it.sessionHeader != null }
        val s = store()
        val p = s.connect(goUrl.label, goUrl.kind, goUrl.baseUrl, "k", emptyList())
        assertEquals(goUrl.sessionHeader, p.sessionHeader)
        assertEquals(goUrl.sessionHeader, store().provider(p.id)?.sessionHeader)
        val f = File(tmp.root, "providers.json")
        f.writeText(f.readText().replace(",\"sessionHeader\":\"${goUrl.sessionHeader}\"", ""))
        assertFalse(f.readText().contains("sessionHeader"))
        assertEquals(goUrl.sessionHeader, store().provider(p.id)?.sessionHeader)
        assertTrue("written back", f.readText().contains("sessionHeader"))
    }

    /** 试调用走真的适配器:带客户端标识和声明的会话头、带一个试用的工具;回了工具调用才算通过,服务端的报错原样带回。 */
    @Test
    fun probeGoesThroughTheRealAdapterWithHeaders() = runTest {
        val server = okhttp3.mockwebserver.MockWebServer().also { it.start() }
        try {
            val s = ProviderStore(tmp.root, AesGcmKeyCipher { key }, userAgent = "Mika/1.2.3")
            val url = server.url("/v1").toString()
            server.enqueue(okhttp3.mockwebserver.MockResponse().setHeader("Content-Type", "application/json").setBody(
                """{"choices":[{"message":{"role":"assistant","content":null,"tool_calls":[{"id":"c1","type":"function",""" +
                    """"function":{"name":"get_time","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}""",
            ))
            assertEquals(ProbeResult.ToolCalled, s.probe(ProviderConfig.Kind.OpenAiCompat, url, "sk", "x-test-session", "m", null, none))
            val req = server.takeRequest()
            assertEquals("/v1/chat/completions", req.path)
            assertEquals("Mika/1.2.3", req.getHeader("User-Agent"))
            assertTrue(req.getHeader("x-test-session").orEmpty().isNotEmpty())
            assertEquals("Bearer sk", req.getHeader("Authorization"))
            val body = req.body.readUtf8()
            assertTrue(body, body.contains("\"tools\"") && body.contains("get_time"))
            assertFalse("Chat Completions 不给回复上限", body.contains("max_tokens"))

            server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(400).setBody("""{"error":{"type":"MissingSessionID"}}"""))
            val e = s.probe(ProviderConfig.Kind.OpenAiCompat, url, "sk", null, "m", null, none) as ProbeResult.Failed
            assertTrue(e.error.message.orEmpty(), e.error.message.orEmpty().contains("MissingSessionID"))
            assertNull(server.takeRequest().getHeader("x-test-session"))

            // Responses 不给回复上限;回了函数调用就算通过
            server.enqueue(okhttp3.mockwebserver.MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                "data: {\"type\":\"response.output_item.done\",\"item\":{\"type\":\"function_call\",\"call_id\":\"c1\",\"name\":\"get_time\",\"arguments\":\"{}\"}}\n\n" +
                    "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n",
            ))
            assertEquals(ProbeResult.ToolCalled, s.probe(ProviderConfig.Kind.OpenAiResponses, url, "sk", null, "m", null, none))
            val responses = server.takeRequest()
            assertEquals("/v1/responses", responses.path)
            assertEquals("Mika/1.2.3", responses.getHeader("User-Agent"))
            val responsesBody = responses.body.readUtf8()
            assertFalse(responsesBody.contains("max_output_tokens"))
            assertTrue(responsesBody.contains("get_time"))
        } finally {
            server.shutdown()
        }
    }

    /** 接口通、模型只回了话不调用工具:不是失败,但要分得出来。 */
    @Test
    fun probeThatGetsOnlyTextReportsNoToolCall() = runTest {
        val server = okhttp3.mockwebserver.MockWebServer().also { it.start() }
        try {
            val s = ProviderStore(tmp.root, AesGcmKeyCipher { key }, userAgent = "Mika/1.2.3")
            server.enqueue(okhttp3.mockwebserver.MockResponse().setHeader("Content-Type", "application/json")
                .setBody("""{"choices":[{"message":{"role":"assistant","content":"It is noon."},"finish_reason":"stop"}]}"""))
            assertEquals(ProbeResult.NoToolCall, s.probe(ProviderConfig.Kind.OpenAiCompat, server.url("/v1").toString(), "sk", null, "m", null, none))
        } finally {
            server.shutdown()
        }
    }

    /** 试调用给 Messages 的回复上限留得够一次工具调用(16 个 token 装不下)。 */
    @Test
    fun probeLeavesRoomForAToolCall() = runTest {
        val server = okhttp3.mockwebserver.MockWebServer().also { it.start() }
        try {
            val s = ProviderStore(tmp.root, AesGcmKeyCipher { key }, userAgent = "Mika/1.2.3")
            server.enqueue(okhttp3.mockwebserver.MockResponse().setHeader("Content-Type", "application/json").setBody(
                """{"content":[{"type":"tool_use","id":"t1","name":"get_time","input":{}}],"stop_reason":"tool_use","usage":{"input_tokens":1,"output_tokens":1}}""",
            ))
            assertEquals(ProbeResult.ToolCalled, s.probe(ProviderConfig.Kind.Anthropic, server.url("/").toString(), "sk", null, "m", null, none))
            val body = server.takeRequest().body.readUtf8()
            assertTrue(body, body.contains("\"max_tokens\":1024"))
            assertTrue(body.contains("get_time"))
        } finally {
            server.shutdown()
        }
    }

    // ---------- 用量 ----------

    @Test
    fun everyModelHandedOutIsMeteredUnderTheRoleItWasAskedFor() = runTest {
        val seen = mutableListOf<Pair<UsageSource, Usage?>>()
        val s = ProviderStore(tmp.root, AesGcmKeyCipher { key }, usage = { src, u -> seen += src to u }, modelFactory = { cfg, _, _, _ -> FakeModel(cfg.capabilities) })
        val p = connected(s, name = "甲")
        s.use(ModelRole.Main, p.id, "m1", none)
        s.choose(ModelRole.Vision, RoleChoice.SameAsMain)
        s.use(ModelRole.Light, p.id, "m2", none)
        s.modelFor(ModelRole.Main)!!.complete("s", emptyList(), emptyList())
        s.modelFor(ModelRole.Vision)!!.complete("s", emptyList(), emptyList())
        s.modelFor(ModelRole.Light)!!.complete("s", emptyList(), emptyList())
        assertEquals(
            listOf(
                UsageSource(p.id, "甲", "m1", UsagePurpose.Main),
                UsageSource(p.id, "甲", "m1", UsagePurpose.Vision),
                UsageSource(p.id, "甲", "m2", UsagePurpose.Light),
            ),
            seen.map { it.first },
        )
        assertEquals(Usage(3, 2), seen.first().second)
    }

    @Test fun dailyTokenBudgetPersistsClearsAndRejectsInvalidValues() {
        val s = store()
        val p = connected(s)
        assertNull(s.provider(p.id)!!.dailyTokenBudget)
        assertTrue(s.setDailyTokenBudget(p.id, 10_000))
        assertEquals(10_000L, store().provider(p.id)!!.dailyTokenBudget)
        for (invalid in listOf(0L, 9_999L, 100_000_001L)) {
            assertFalse(s.setDailyTokenBudget(p.id, invalid))
            assertEquals(10_000L, s.provider(p.id)!!.dailyTokenBudget)
        }
        assertTrue(s.setDailyTokenBudget(p.id, null))
        assertNull(store().provider(p.id)!!.dailyTokenBudget)
        assertFalse(s.setDailyTokenBudget("missing", 10_000))
    }

    @Test fun malformedSavedDailyBudgetLoadsAsUnlimited() {
        val s = store()
        val p = connected(s)
        assertTrue(s.setDailyTokenBudget(p.id, 10_000))
        val file = File(tmp.root, "providers.json")
        file.writeText(file.readText().replace("\"dailyTokenBudget\":10000", "\"dailyTokenBudget\":1"))
        assertNull(store().provider(p.id)!!.dailyTokenBudget)
    }

    @Test fun failedDailyBudgetSaveLeavesTheActiveAndPersistedValuesAlone() {
        val s = store()
        val p = connected(s)
        assertTrue(s.setDailyTokenBudget(p.id, 10_000))
        val blocked = File(tmp.root, "providers.json.tmp")
        assertTrue(blocked.mkdir())
        assertFalse(s.setDailyTokenBudget(p.id, 20_000))
        assertEquals(10_000L, s.provider(p.id)!!.dailyTokenBudget)
        assertTrue(blocked.delete())
        assertEquals(10_000L, store().provider(p.id)!!.dailyTokenBudget)
    }

    /**
     * 每日预算只拦 nó 那家:主模型那家到预算后, lần gọi chính tự chuyển sang nhà kế tiếp
     * (nhà đó vẫn trong ngân sách của nó) để hoàn thành; nhà hết ngân sách không phục vụ
     * lần nào và không bị ghi một lần gọi ảo nào; các lần gọi của nhà khác vẫn chạy bình thường.
     * Đây là hành vi của chuỗi dự phòng v3: DailyBudgetExceeded được xếp vào diện có thể
     * chuyển nhà (xem FailoverChatModel — «hết hạn mức» thì sang nhà kế tiếp). Không còn nhà
     * dự phòng thì nhiệm vụ được giữ chờ lượt mở lại, không bị từ chối dừng việc
     * (xem dailyBudgetWaitsForResetWhenNoFailoverProviderRemains).
     */
    @Test fun dailyBudgetRejectsOnlyItsOwnProviderWithoutAffectingOtherCalls() = runTest {
        val used = mutableMapOf<String, Long>()
        val seen = mutableListOf<UsageSource>()
        val s = ProviderStore(
            tmp.root, AesGcmKeyCipher { key }, dailyUsage = { used[it] ?: 0 },
            usage = { source, _ -> seen += source },
            modelFactory = { cfg, _, _, _ -> FakeModel(cfg.capabilities) },
        )
        val limited = connected(s, name = "Limited")
        val available = connected(s, name = "Available")
        s.use(ModelRole.Main, limited.id, "m1", none)
        s.use(ModelRole.Light, available.id, "deepseek-v4.1-flash", none)
        assertTrue(s.setDailyTokenBudget(limited.id, 10_000))
        assertTrue(s.setDailyTokenBudget(available.id, 10_000))
        used[limited.id] = 10_000
        used[available.id] = 9_999

        // Nhà chính hết ngân sách: lần gọi tự chuyển sang nhà kế tiếp và hoàn thành;
        // nhà hết ngân sách không phục vụ, không bị ghi gọi ảo.
        s.modelFor(ModelRole.Main)!!.complete("s", emptyList(), emptyList())
        assertEquals(listOf(available.id), seen.map { it.providerId })
        s.modelFor(ModelRole.Light)!!.complete("s", emptyList(), emptyList())
        assertEquals(listOf(available.id, available.id), seen.map { it.providerId })
    }

    /**
     * Không còn nhà dự phòng: hết ngân sách ngày thì KHÔNG ném lỗi dừng tác vụ chờ bấm tay —
     * nhiệm vụ giữ tại chỗ chờ lượt mở lại (anh chốt 23/12/2026), lượt mở là tự chạy tiếp,
     * và chỉ lần gọi thật thành công mới được ghi usage.
     */
    @Test fun dailyBudgetWaitsForResetWhenNoFailoverProviderRemains() = runTest {
        val used = mutableMapOf<String, Long>()
        val seen = mutableListOf<UsageSource>()
        var waits = 0
        lateinit var limitedId: String
        val s = ProviderStore(
            tmp.root, AesGcmKeyCipher { key }, dailyUsage = { used[it] ?: 0 },
            usage = { source, _ -> seen += source },
            // Lượt ngày mở lại trong lúc chờ: ngân sách đã dùng về 0.
            neverStopDelayer = { waits++; used[limitedId] = 0 },
            modelFactory = { cfg, _, _, _ -> FakeModel(cfg.capabilities) },
        )
        val limited = connected(s, name = "Limited")
        limitedId = limited.id
        s.use(ModelRole.Main, limited.id, "m1", none)
        assertTrue(s.setDailyTokenBudget(limited.id, 10_000))
        used[limited.id] = 10_000

        s.modelFor(ModelRole.Main)!!.complete("s", emptyList(), emptyList())
        // Hai lần chờ: chờ lượt ngày mở lại ở lớp bọc, rồi chuỗi dựng lại tôn trọng
        // cooldown đã lưu đĩa của chính key đó trước khi gọi lại (Phòng AI 3.12).
        assertEquals(2, waits)
        assertEquals(listOf(limited.id), seen.map { it.providerId })
    }

    // ---------- Nhiều key cho một nhà (v3.3: ô dán key + xoay vòng) ----------

    @Test fun appendProviderKeyAddsAndDedups() {
        val s = store()
        val p = connected(s, key = "k1")
        assertEquals(2, s.appendProviderKey(p.id, "k2"))
        assertEquals(-2, s.appendProviderKey(p.id, "k2"))
        assertEquals(-1, s.appendProviderKey(p.id, "k1"))
        assertEquals(0, s.appendProviderKey("không-có-nhà-này", "k3"))
        assertEquals(listOf("k1", "k2"), s.providerKeys(p.id))
        assertEquals("k1", s.providerKey(p.id))
        assertEquals(2, s.keyCount(p.id))
        // Ghi xuống rồi mở lại vẫn đủ hai key, đúng thứ tự
        assertEquals(listOf("k1", "k2"), store().providerKeys(p.id))
        // Đổi key (thay cả danh sách) vẫn là một key như cũ
        s.updateProviderKey(p.id, "k9")
        assertEquals(listOf("k9"), s.providerKeys(p.id))
    }

    @Test fun legacySingleStringKeyFileLoadsAsOneElementList() {
        val s = store()
        val p = connected(s, key = "sk-legacy")
        // File do bản cũ ghi chỉ có chuỗi đơn (định dạng keysJson cho 1 key giữ nguyên như cũ)
        val keys = kotlinx.serialization.json.Json.parseToJsonElement(File(tmp.root, "provider-keys.json").readText())
        assertTrue(keys is kotlinx.serialization.json.JsonObject)
        assertEquals(listOf("sk-legacy"), store().providerKeys(p.id))
    }

    @Test fun modelForBuildsOnlyOneKeyLinkPerProvider() {
        val s = store()
        val p = connected(s, key = "k1")
        s.appendProviderKey(p.id, "k2")
        s.use(ModelRole.Main, p.id, "m1", none)
        built.clear()
        val model = s.modelFor(ModelRole.Main)
        // Chuỗi chính bọc NeverStopChatModel (tự nối vô hạn, không chờ bấm); mắt xích dựng ngay.
        assertTrue(model is NeverStopChatModel)
        // Mỗi nhà đúng một key hợp lệ trong chuỗi; key còn lại chỉ là kho dự trữ, không trải mắt xích.
        assertEquals(listOf("k1"), built.map { it.second })
    }

    @Test fun quotaKeyIsKeptAndChainRotatesToAnotherProvider() = runTest {
        val called = mutableListOf<String?>()
        val s = ProviderStore(tmp.root, AesGcmKeyCipher { key }, userAgent = "Mika/1.2.3", modelFactory = { cfg, apiKey, _, _ ->
            object : ChatModel {
                override val capabilities: Capabilities = cfg.capabilities
                override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                    called += apiKey
                    if (apiKey == "k1") throw ModelError.QuotaExceeded()
                    return ModelReply(emptyList(), StopReason.EndTurn, Usage(3, 2))
                }
            }
        })
        val p = s.connect("P", ProviderConfig.Kind.OpenAiCompat, "https://p.test/v1", "k1", listOf(ListedModel("deepseek-v4.1-flash")))
        val q = s.connect("Q", ProviderConfig.Kind.OpenAiCompat, "https://q.test/v1", "k2", listOf(ListedModel("deepseek-v4.1-flash")))
        s.use(ModelRole.Main, p.id, "deepseek-v4.1-flash", none)
        val reply = s.modelFor(ModelRole.Main)!!.complete("s", emptyList(), emptyList())
        // Hết lượt chỉ chờ reset: giữ key nhà P, xoay sang nhà Q (mỗi nhà một key).
        assertEquals(listOf("k1", "k2"), called)
        assertEquals(listOf("k1"), s.providerKeys(p.id))
        assertEquals(listOf("k2"), s.providerKeys(q.id))
        assertEquals(Usage(3, 2), reply.usage)
    }

    // ---------- Trạng thái key (v3.4: hiện hãng + key đang chạy, chip từng key, thông báo chuyển key) ----------

    @Test fun servingLinkTextsAlwaysCarryProviderAndKeyOrdinal() {
        val link = ServingLink("p1", "Gemini", 3, 10, "gemini-3.8-flash")
        assertEquals("Gemini · key 3/10 · gemini-3.8-flash", link.statusText())
        assertEquals("Gemini · key 3/10", link.shortText())
        assertEquals("Gemini key 3", link.fromText())
        // Mắt xích không dùng key (AI nội bộ): chỉ hãng + model
        assertEquals("AI nội bộ · m.gguf", ServingLink("p2", "AI nội bộ", 0, 0, "m.gguf").statusText())
    }

    @Test fun failoverNoticeNamesProviderAndKeyOnBothSides() {
        val gemini2 = ServingLink("g", "Gemini", 2, 10, "gemini-3.8-flash")
        val groq1 = ServingLink("q", "Groq", 1, 9, "openai/gpt-oss-120b")
        assertEquals(
            "Gemini key 2 hết lượt → đã chuyển sang Groq · key 1/9",
            failoverNoticeText(gemini2, groq1, ModelError.RateLimited(null)),
        )
        assertEquals(
            "Gemini key 2 hết lượt → đã chuyển sang Groq · key 1/9",
            failoverNoticeText(gemini2, groq1, ModelError.QuotaExceeded()),
        )
        assertEquals(
            "Gemini key 2 lỗi xác thực (key chết) → đã bỏ qua, chuyển sang Groq · key 1/9",
            failoverNoticeText(gemini2, groq1, ModelError.Auth()),
        )
        // Lỗi hạ tầng không phải hết lượt / key chết: không thông báo
        assertNull(failoverNoticeText(gemini2, groq1, ModelError.Server(500)))
        // "Chuyển" về đúng key cũ: không thông báo
        assertNull(failoverNoticeText(gemini2, gemini2, ModelError.QuotaExceeded()))
    }

    @Test fun keyChipMappingCoversServingReadyCooldownAndAuth() {
        val now = 1_000_000L
        assertEquals(KeyChip.Serving, keyChipUi(null, isServing = true, now).chip)
        assertEquals(KeyChip.Ready, keyChipUi(null, isServing = false, now).chip)
        // Hết lượt: gợi ý tự thử lại sau vài giây (anh chốt 20:29 23/12/2026)
        val perMinute = KeyLinkStatus(lastErrorKind = "RateLimited", lastErrorAtMs = now, cooldownUntilMs = now + 3_000L)
        val c1 = keyChipUi(perMinute, isServing = false, now)
        assertEquals(KeyChip.Cooldown, c1.chip)
        assertEquals("Hết lượt", c1.label)
        assertEquals("tự thử lại sau ~3 giây", c1.hint)
        // Hết lượt theo ngày: mở lại ~15:00
        val daily = KeyLinkStatus(lastErrorKind = "QuotaExceeded", lastErrorAtMs = now, cooldownUntilMs = now + 600_000L)
        assertEquals("mở lại ~15:00", keyChipUi(daily, isServing = false, now).hint)
        // Cooldown đã qua: coi như sẵn sàng lại
        val expired = KeyLinkStatus(lastErrorKind = "RateLimited", lastErrorAtMs = now - 120_000L, cooldownUntilMs = now - 60_000L)
        assertEquals(KeyChip.Ready, keyChipUi(expired, isServing = false, now).chip)
        // Key chết đứng trên «hết lượt»
        val auth = KeyLinkStatus(lastErrorKind = "Auth", lastErrorAtMs = now, cooldownUntilMs = now + 600_000L)
        assertEquals(KeyChip.AuthError, keyChipUi(auth, isServing = false, now).chip)
    }

    @Test fun failoverModelReportsAttemptFailureAndSwitch() = runTest {
        val caps = Capabilities(toolCalls = true, vision = false, contextTokens = 64_000, reasoning = false)
        fun scripted(fail: ModelError?) = object : ChatModel {
            override val capabilities: Capabilities = caps
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                fail?.let { throw it }
                return ModelReply(emptyList(), StopReason.EndTurn, Usage(1, 1))
            }
        }
        val ids = listOf(
            ServingLink("g", "Gemini", 1, 2, "m1"),
            ServingLink("g", "Gemini", 2, 2, "m1"),
        )
        val attempts = mutableListOf<Int>()
        val failures = mutableListOf<Pair<Int, Long>>()
        val switches = mutableListOf<Pair<Int, Int>>()
        val model = FailoverChatModel(
            listOf(scripted(ModelError.RateLimited(null)), scripted(null)),
            nowMs = { 5_000L },
            linkIds = ids,
            onAttempt = { attempts += it.keyIndex },
            onFailed = { link, _, until -> failures += link.keyIndex to until },
            onSwitch = { from, to, _ -> switches += from.keyIndex to to.keyIndex },
        )
        model.complete("s", emptyList(), emptyList())
        assertEquals(listOf(1, 2), attempts)
        // RateLimited không có retryAfter: bỏ qua 3 giây kể từ mốc cố định 5_000
        assertEquals(listOf(1 to 8_000L), failures)
        assertEquals(listOf(1 to 2), switches)
    }

    @Test fun simpleTaskGroqFastLightFirstAndChainLogged() = runTest {
        // 3.63: viec don gian Groq gpt-oss dau hang that + log CHAIN ly do tung nha.
        val caps = Capabilities(toolCalls = true, vision = false, contextTokens = 64_000, reasoning = false)
        val calls = mutableListOf<String>()
        fun named(name: String) = object : ChatModel {
            override val capabilities: Capabilities = caps
            override val name: String = name
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                calls += name
                return ModelReply(listOf(Part.ToolCall("1", "do_steps", "{}")), StopReason.ToolUse, Usage(1, 1))
            }
        }
        val lines = mutableListOf<String>()
        val model = FailoverChatModel(
            listOf(named("elite"), named("groq")), nowMs = { 5_000L }, neverStop = true,
            linkIds = listOf(ServingLink("e", "Elite", 1, 1, "deepseek-v4"), ServingLink("g", "Groq", 1, 1, "openai/gpt-oss-120b")),
            simpleOnlyLinks = setOf(1),
        )
        model.callHints = CallHints(forceToolCall = true, simpleTask = true, onProviderTiming = { lines += it })
        model.complete("s", emptyList(), listOf(ToolSpec("do_steps", "d", "{}")))
        assertEquals(listOf("groq"), calls)
        assertTrue(lines.any { it.startsWith("CHAIN simple=true") && "Groq:openai/gpt-oss-120b[nhanh]" in it })
    }

    @Test fun rotateAfterGiveUpSkipsProviderThatGaveUp() = runTest {
        // Anh chốt 26/12/2026: mô hình bỏ cuộc bằng chữ/chưa hoàn thành thì xoay nhà kế
        // tiếp trong cùng nhiệm vụ, không dừng chờ anh.
        val caps = Capabilities(toolCalls = true, vision = false, contextTokens = 64_000, reasoning = false)
        val calls = mutableListOf<String>()
        fun named(name: String) = object : ChatModel {
            override val capabilities: Capabilities = caps
            override val name: String = name
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                calls += name
                return ModelReply(emptyList(), StopReason.EndTurn, Usage(1, 1))
            }
        }
        val model = FailoverChatModel(
            listOf(named("nha-a"), named("nha-b")), nowMs = { 5_000L }, neverStop = true,
        )
        model.complete("s", emptyList(), emptyList())
        model.rotateAfterGiveUp()
        model.complete("s", emptyList(), emptyList())
        assertEquals(listOf("nha-a", "nha-b"), calls)
    }

    @Test fun failoverModelStaysSilentForFirstSelectionAndSelfRecovery() = runTest {
        val caps = Capabilities(toolCalls = true, vision = false, contextTokens = 64_000, reasoning = false)
        var calls = 0
        val flaky = object : ChatModel {
            override val capabilities: Capabilities = caps
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                calls++
                if (calls == 1) throw ModelError.QuotaExceeded()
                return ModelReply(emptyList(), StopReason.EndTurn, Usage(1, 1))
            }
        }
        val switches = mutableListOf<Int>()
        val model = FailoverChatModel(
            listOf(flaky), nowMs = { 0L },
            linkIds = listOf(ServingLink("g", "Gemini", 1, 1, "m1")),
            onSwitch = { _, _, _ -> switches += 1 },
        )
        // Lượt đầu: key duy nhất sập, không còn key nào khác → lỗi văng ra, không có thông báo chuyển
        try {
            model.complete("s", emptyList(), emptyList())
            fail("phải văng lỗi hết hạn mức")
        } catch (e: ModelError.QuotaExceeded) {
            // đúng như mong đợi
        }
        // Lượt sau: mọi mắt xích đang cooldown nên thử lại tất cả — vẫn chính key đó chạy ngon: tự hồi, không thông báo
        model.complete("s", emptyList(), emptyList())
        assertTrue(switches.isEmpty())
    }

    @Test fun singleKeyMainIsStillTracked() = runTest {
        val s = store()
        val p = connected(s, key = "only")
        s.use(ModelRole.Main, p.id, "m1", none)
        val model = s.modelFor(ModelRole.Main)
        assertTrue(model is NeverStopChatModel)
        model!!.complete("s", emptyList(), emptyList())
        assertEquals(1, s.servingMain.value?.keyIndex)
        assertEquals(1, s.servingMain.value?.keyCount)
    }

    @Test fun keyStatusesAreTrackedNoticedAndPersistedAcrossStoreInstances() = runTest {
        val s = ProviderStore(tmp.root, AesGcmKeyCipher { key }, userAgent = "Mika/1.2.3", modelFactory = { cfg, apiKey, _, _ ->
            object : ChatModel {
                override val capabilities: Capabilities = cfg.capabilities
                override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                    if (apiKey == "k1") throw ModelError.QuotaExceeded()
                    return ModelReply(emptyList(), StopReason.EndTurn, Usage(3, 2))
                }
            }
        })
        val p = s.connect(
            "Gemini", ProviderConfig.Kind.Gemini, "https://generativelanguage.googleapis.com/v1beta",
            "k1", listOf(ListedModel("m1")),
        )
        val q = s.connect(
            "Gemini2", ProviderConfig.Kind.Gemini, "https://generativelanguage.googleapis.com/v1beta",
            "k2", listOf(ListedModel("deepseek-v4.1-flash")),
        )
        s.use(ModelRole.Main, p.id, "m1", none)

        val notices = mutableListOf<String>()
        val collectJob = launch { s.failoverNotices.collect { notices += it } }
        delay(10) // cho bên thu kịp đăng ký trước khi chạy (thời gian ảo của runTest)
        s.modelFor(ModelRole.Main)!!.complete("s", emptyList(), emptyList())
        runCurrent() // SharedFlow phát bằng tryEmit: bên thu chỉ chạy khi lịch ảo nhường CPU; không có dòng này thì notices vẫn rỗng lúc kiểm tra
        collectJob.cancel()

        // Thông báo chuyển key: hãng + số key ở cả hai vế
        assertEquals(listOf("Gemini key 1 hết lượt → đã chuyển sang Gemini2 · key 1/1"), notices)
        // Đang chạy: Gemini key 2/2
        val serving = s.servingMain.value
        assertEquals("Gemini2", serving?.providerName)
        assertEquals(1, serving?.keyIndex)
        assertEquals(1, serving?.keyCount)
        // Key 1 ghi lỗi hết hạn mức + cooldown còn hiệu lực; key 2 sạch lỗi và đã được dùng
        val st = s.keyStatuses.value[p.id]
        assertEquals("QuotaExceeded", st?.get(0)?.lastErrorKind)
        assertTrue(st!![0].cooldownUntilMs > System.currentTimeMillis())
        assertNull(s.keyStatuses.value[q.id]?.get(0)?.lastErrorKind)
        assertTrue(s.keyStatuses.value[q.id]!![0].lastUsedAtMs > 0)
        // Key hết lượt được giữ lại chờ reset, không bị xóa như key Auth.
        assertEquals(listOf("k1"), s.providerKeys(p.id))
        val rows = s.keyRows(p.id)
        assertEquals(1, rows.size)
        assertEquals("…k1", rows[0].tail)
        assertEquals(KeyChip.Cooldown, rows[0].chip.chip)
        // Mở lại store trên cùng thư mục: trạng thái key vẫn còn
        assertEquals("QuotaExceeded", store().keyStatuses.value[p.id]?.get(0)?.lastErrorKind)
        // Thay toàn bộ key (đổi key) thì trạng thái của key cũ bị xoá, không dính sang key mới
        s.updateProviderKey(p.id, "k9")
        assertNull(s.keyStatuses.value[p.id])
    }

    // ---------- v3.5: kiểm tra trước key, cổng key chết, đồng hồ key ì, cơ chế không dừng ----------

    @Test fun preCheckRecordsStatusForEveryKey() = runTest {
        var listerResult: (String?) -> ModelListResult = { key ->
            when (key) {
                "dead" -> ModelListResult.Failed(ListFailure.Auth)
                "limited" -> ModelListResult.Failed(ListFailure.RateLimited)
                else -> ModelListResult.Ok(listOf(ListedModel("m1")))
            }
        }
        val s = ProviderStore(
            tmp.root, AesGcmKeyCipher { key }, userAgent = "Mika/1.2.3",
            modelLister = { _, _, apiKey, _ -> listerResult(apiKey) },
            modelFactory = { cfg, _, _, _ -> FakeModel(cfg.capabilities) },
        )
        val p = s.connect("P", ProviderConfig.Kind.OpenAiCompat, "https://p.test/v1", "dead", listOf(ListedModel("m1")))
        assertEquals(2, s.appendProviderKey(p.id, "good"))
        assertEquals(3, s.appendProviderKey(p.id, "limited"))

        assertEquals(3, s.checkAllKeys())
        assertFalse(s.checkingKeys.value)
        assertTrue(s.keyCheckNote.value!!.contains("Đã kiểm 3 nhà"))
        assertTrue(s.keyCheckNote.value!!.contains("sống 1"))
        assertTrue(s.keyCheckNote.value!!.contains("chết 1"))
        // Auth thật: xóa hẳn key dead. RateLimited: giữ key limited chờ reset.
        assertEquals(listOf("good", "limited"), s.providerKeys(p.id))
        val st = s.keyStatuses.value[p.id]!!
        assertNull(st[0].lastErrorKind)
        assertEquals("RateLimited", st[1].lastErrorKind)
        assertTrue(st[1].cooldownUntilMs > System.currentTimeMillis())
        val rows = s.keyRows(p.id)
        assertEquals("Sống", rows[0].chip.label)
        assertTrue(st[0].lastCheckedAtMs > 0)
        assertEquals(KeyChip.Cooldown, rows[1].chip.chip)

        listerResult = { ModelListResult.Ok(listOf(ListedModel("m1"))) }
        assertEquals(2, s.checkAllKeys())
        val st2 = s.keyStatuses.value[p.id]!!
        assertNull(st2[0].lastErrorKind)
        assertNull(st2[1].lastErrorKind)
        assertEquals(0L, st2[1].cooldownUntilMs)
    }

    @Test fun dailyResetHintFollowsEachProvider() = runTest {
        var listerResult: ModelListResult = ModelListResult.Ok(listOf(ListedModel("m1")))
        val s = ProviderStore(
            tmp.root, AesGcmKeyCipher { key }, userAgent = "Mika/1.2.3",
            modelLister = { _, _, _, _ -> listerResult },
            modelFactory = { cfg, _, _, _ -> FakeModel(cfg.capabilities) },
        )
        val g = s.connect("Gemini", ProviderConfig.Kind.Gemini, "https://generativelanguage.googleapis.com/v1beta", "k1", listOf(ListedModel("m1")))
        val o = s.connect("OpenRouter", ProviderConfig.Kind.OpenAiCompat, "https://openrouter.ai/api/v1", "k2", listOf(ListedModel("m1")))
        // Cả hai hãng đều báo hết lượt ngày ở đợt kiểm tra trước
        listerResult = ModelListResult.Failed(ListFailure.Quota)
        s.checkAllKeys()
        // Chip phải hiện đúng giờ reset của TỪNG hãng (v3.5-C), không phải một giờ chung cho tất cả
        assertEquals("sống lại lúc 15:00", s.keyRows(g.id)[0].chip.hint)
        assertEquals("sống lại lúc 07:00", s.keyRows(o.id)[0].chip.hint)
    }

    @Test fun preCheckFallsBackToProbeWhenListingUnsupported() = runTest {
        val s = ProviderStore(
            tmp.root, AesGcmKeyCipher { key }, userAgent = "Mika/1.2.3",
            modelLister = { _, _, _, _ -> ModelListResult.Failed(ListFailure.NotSupported) },
            modelFactory = { cfg, _, _, _ -> FakeModel(cfg.capabilities) },
        )
        val p = s.connect("P", ProviderConfig.Kind.OpenAiCompat, "https://p.test/v1", "k1", listOf(ListedModel("m1")))
        // Hãng không cho liệt kê → gọi thử tối thiểu; trả lời được (dù không gọi công cụ) cũng tính là key sống
        assertEquals(1, s.checkAllKeys())
        assertNull(s.keyStatuses.value[p.id]?.get(0)?.lastErrorKind)
    }

    @Test fun knownDeadKeyIsSkippedFromTheFirstAttempt() = runTest {
        val attempts = mutableListOf<String?>()
        // v3.6: nhà đã có model cấu hình thì kiểm tra trước GỌI THẬT từng key — lỗi giả lập theo key
        // ngay tại lần gọi (thay cho đường liệt kê của v3.5): k1 chết xác thực, k2 bị giới hạn theo phút.
        var generateError: (String?) -> ModelError? = { key ->
            when (key) {
                "k1" -> ModelError.Auth()
                "k2" -> ModelError.RateLimited(null)
                else -> null
            }
        }
        var onKeyWait: () -> Unit = {}
        val s = ProviderStore(
            tmp.root, AesGcmKeyCipher { key }, userAgent = "Mika/1.2.3",
            modelLister = { _, _, _, _ -> ModelListResult.Ok(listOf(ListedModel("m1"))) },
            neverStopDelayer = { onKeyWait() },
            modelFactory = { cfg, apiKey, _, _ ->
                object : ChatModel {
                    override val capabilities: Capabilities = cfg.capabilities
                    override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                        generateError(apiKey)?.let { throw it }
                        attempts += apiKey
                        return ModelReply(emptyList(), StopReason.EndTurn, Usage(1, 1))
                    }
                }
            },
        )
        val p = s.connect("P", ProviderConfig.Kind.OpenAiCompat, "https://p.test/v1", "k1", listOf(ListedModel("m1")))
        assertEquals(2, s.appendProviderKey(p.id, "k2"))
        s.use(ModelRole.Main, p.id, "m1", none)

        // Kiểm tra trước: k1 chết vì xác thực (cổng Dead), k2 bị giới hạn theo phút (cổng Cooling)
        s.checkAllKeys()
        // k1 bị bỏ qua hẳn; k2 đang cooldown nhưng là mắt xích duy nhất còn lại nên được thử và chạy ngon.
        // Bộ đếm chỉ tính lần gọi của tác vụ (đợt kiểm tra trước cũng đi qua modelFactory này).
        attempts.clear()
        generateError = { null }
        s.modelFor(ModelRole.Main)!!.complete("s", emptyList(), emptyList())
        assertEquals(listOf("k2"), attempts)

        // Cả hai key đều chết: KHÔNG dừng chờ bấm — nhiệm vụ giữ tại chỗ chờ key mới; anh dán
        // key k3 trong lúc chờ là chuỗi dựng lại nhặt ngay k3 chạy tiếp (anh chốt 23/12/2026).
        attempts.clear()
        generateError = { key -> if (key == "k3") null else ModelError.Auth() }
        s.checkAllKeys()
        var waits = 0
        onKeyWait = { waits++; s.appendProviderKey(p.id, "k3") }
        s.modelFor(ModelRole.Main)!!.complete("s", emptyList(), emptyList())
        assertEquals(1, waits)
        assertEquals(listOf("k3"), attempts)
    }

    /** v3.6 (mục 2): nhà đã có model cấu hình thì kiểm tra trước phải GỌI THẬT — key «sống giả» (liệt kê qua nhưng gọi bị từ chối quyền) bị ghi chết ngay, không đợi tới lúc chạy việc. */
    @Test fun preCheckUsesRealCallWhenAModelIsConfigured() = runTest {
        val s = ProviderStore(
            tmp.root, AesGcmKeyCipher { key }, userAgent = "Mika/1.2.3",
            modelLister = { _, _, _, _ -> ModelListResult.Ok(listOf(ListedModel("m1"))) },
            modelFactory = { cfg, apiKey, _, _ ->
                object : ChatModel {
                    override val capabilities: Capabilities = cfg.capabilities
                    override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                        if (apiKey == "bad") throw ModelError.Auth()
                        return ModelReply(emptyList(), StopReason.EndTurn, Usage(1, 1))
                    }
                }
            },
        )
        val p = s.connect("P", ProviderConfig.Kind.OpenAiCompat, "https://p.test/v1", "bad", listOf(ListedModel("m1")))
        assertEquals(2, s.appendProviderKey(p.id, "good"))
        s.use(ModelRole.Main, p.id, "m1", none)

        assertEquals(2, s.checkAllKeys())
        // Gọi thật lộ Auth: xóa hẳn bad, chỉ còn good.
        assertEquals(listOf("good"), s.providerKeys(p.id))
        assertNull(s.keyStatuses.value[p.id]?.get(0)?.lastErrorKind)
    }

    /** v3.6 (mục 1): nhà cloud đã nối nhưng KHÔNG giữ vai nào vẫn tự vào chuỗi CHÍNH làm dự phòng — nhà chính chết là tự lùi xuống, khỏi chuyển tay. */
    @Test fun unassignedConnectedProviderJoinsMainChainAsFallback() = runTest {
        val attempts = mutableListOf<String>()
        val s = ProviderStore(
            tmp.root, AesGcmKeyCipher { key }, userAgent = "Mika/1.2.3",
            modelFactory = { cfg, _, _, _ ->
                object : ChatModel {
                    override val capabilities: Capabilities = cfg.capabilities
                    override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                        attempts += cfg.providerId
                        if (cfg.model == "dead-m") throw ModelError.Auth()
                        return ModelReply(emptyList(), StopReason.EndTurn, Usage(1, 1))
                    }
                }
            },
        )
        val a = s.connect("A", ProviderConfig.Kind.OpenAiCompat, "https://a.test/v1", "ka", listOf(ListedModel("dead-m")))
        val b = s.connect("B", ProviderConfig.Kind.OpenAiCompat, "https://b.test/v1", "kb", listOf(ListedModel("deepseek-v4.1-flash"), ListedModel("m2")))
        s.use(ModelRole.Main, a.id, "dead-m", none)

        // B không giữ vai nào; trước v3.6 tác vụ chết theo A, nay tự lùi xuống B
        // (mắt xích của B tổng hợp từ danh sách model đã nhớ của nó: m1 đứng đầu)
        s.modelFor(ModelRole.Main)!!.complete("s", emptyList(), emptyList())
        assertEquals(listOf(a.id, b.id), attempts)
    }

    /** v3.6 (mục 1): đoạn pool CHỈ nối vào chuỗi Chính — chuỗi Nhẹ giữ nguyên (chỉ các cấu hình có vai). Hai nửa dùng hai store riêng: lỗi xác thực ghi ở nửa này sẽ đóng cổng Dead cho nửa kia. */
    @Test fun poolProvidersDoNotJoinLightChain() = runTest {
        val attempts = mutableListOf<String>()
        fun scenario(dir: java.io.File): Pair<ProviderStore, List<String>> {
            val s = ProviderStore(
                dir, AesGcmKeyCipher { key }, userAgent = "Mika/1.2.3",
                modelFactory = { cfg, _, _, _ ->
                    object : ChatModel {
                        override val capabilities: Capabilities = cfg.capabilities
                        override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                            attempts += cfg.providerId
                            if (cfg.model == "deepseek-v4-ok-m") return ModelReply(emptyList(), StopReason.EndTurn, Usage(1, 1))
                            throw ModelError.Auth()
                        }
                    }
                },
            )
            val a = s.connect("A", ProviderConfig.Kind.OpenAiCompat, "https://a.test/v1", "ka", listOf(ListedModel("dead-a")))
            val b = s.connect("B", ProviderConfig.Kind.OpenAiCompat, "https://b.test/v1", "kb", listOf(ListedModel("deepseek-v4-dead-b")))
            val c = s.connect("C", ProviderConfig.Kind.OpenAiCompat, "https://c.test/v1", "kc", listOf(ListedModel("deepseek-v4-ok-m")))
            s.use(ModelRole.Main, a.id, "dead-a", none)
            s.use(ModelRole.Light, b.id, "deepseek-v4-dead-b", none)
            return Pair(s, listOf(a.id, b.id, c.id))
        }

        // Chuỗi Nhẹ = [B, A] (vai Nhẹ + vai Chính như cũ), C không được mượn → sập, C không bị gọi
        val (s1, ids1) = scenario(tmp.newFolder("light"))
        try {
            s1.modelFor(ModelRole.Light)!!.complete("s", emptyList(), emptyList())
            fail("chuỗi Nhẹ không có nhà sống thì phải sập")
        } catch (e: ModelError.Auth) {
            // đúng: lỗi cuối của chuỗi có vai
        }
        assertEquals(listOf(ids1[1], ids1[0]), attempts)

        // Chuỗi Chính có thêm C ở cuối hàng pool → lùi xuống C và hoàn thành
        attempts.clear()
        val (s2, ids2) = scenario(tmp.newFolder("main"))
        s2.modelFor(ModelRole.Main)!!.complete("s", emptyList(), emptyList())
        assertEquals(ids2, attempts)
    }

    /** v3.6 (mục 3): dán một key OpenRouter → tự tạo hai mục anh em ghim model khôn, cùng key; dán lại không tạo trùng. */
    @Test fun openRouterFanOutCreatesPinnedSmartSiblingsOnce() {
        val s = store()
        val listed = listOf(
            ListedModel("nvidia/nemotron-3-ultra-550b-a55b:free"),
            ListedModel("google/gemma-4-31b-it:free"),
            ListedModel("liquid/lfm-3-1.7b:free"),
        )
        s.connect("OpenRouter", ProviderConfig.Kind.OpenAiCompat, "https://openrouter.ai/api/v1", "sk-or-x", listed)

        assertEquals(2, s.fanOutOpenRouter("sk-or-x", listed))
        val siblings = s.providers.value.filter { it.name.startsWith("OpenRouter ·") }
        assertEquals(listOf("OpenRouter · Nemotron", "OpenRouter · Gemma"), siblings.map { it.name })
        // Mỗi mục anh em ghim đúng một model và mang cùng key với nhà gốc
        assertEquals(listOf("nvidia/nemotron-3-ultra-550b-a55b:free"), siblings[0].models!!.map { it.id })
        assertEquals(listOf("google/gemma-4-31b-it:free"), siblings[1].models!!.map { it.id })
        assertEquals(listOf("sk-or-x"), s.providerKeys(siblings[0].id))
        assertEquals(listOf("sk-or-x"), s.providerKeys(siblings[1].id))

        // Dán lại cùng key: không tạo trùng mục nào
        assertEquals(0, s.fanOutOpenRouter("sk-or-x", listed))
        assertEquals(3, s.providers.value.count { it.baseUrl.contains("openrouter") })
    }

    /** v3.6 (mục 3): model khôn nào không có trong danh sách vừa liệt kê bằng key đó thì bỏ qua, không tạo mục chết. */
    @Test fun openRouterFanOutSkipsModelsMissingFromTheLiveList() {
        val s = store()
        val listed = listOf(ListedModel("nvidia/nemotron-3-ultra-550b-a55b:free"))
        s.connect("OpenRouter", ProviderConfig.Kind.OpenAiCompat, "https://openrouter.ai/api/v1", "sk-or-x", listed)
        assertEquals(1, s.fanOutOpenRouter("sk-or-x", listed))
        assertEquals(listOf("OpenRouter · Nemotron"), s.providers.value.filter { it.name.startsWith("OpenRouter ·") }.map { it.name })
    }

    /** v3.6 (mục 3 + smart-first): nhà OpenRouter gốc đang giữ vai Chính bằng model tí hon tự chọn hồi trước → vai Chính trỏ lại model khôn đầu bảng ngay trên nhà gốc; model đó không tạo anh em trùng, Gemma vẫn được tạo. */
    @Test fun openRouterFanOutRepointsTinyMainToTheTopSmartModel() {
        val s = store()
        val listed = listOf(
            ListedModel("liquid/lfm-3-1.7b:free"),
            ListedModel("nvidia/nemotron-3-ultra-550b-a55b:free"),
            ListedModel("google/gemma-4-31b-it:free"),
        )
        val p = s.connect("OpenRouter", ProviderConfig.Kind.OpenAiCompat, "https://openrouter.ai/api/v1", "sk-or-x", listed)
        s.use(ModelRole.Main, p.id, "liquid/lfm-3-1.7b:free", none)

        s.fanOutOpenRouter("sk-or-x", listed)

        assertEquals("nvidia/nemotron-3-ultra-550b-a55b:free", s.configFor(ModelRole.Main)?.model)
        assertEquals(p.id, s.configFor(ModelRole.Main)?.providerId)
        assertEquals(listOf("OpenRouter · Gemma"), s.providers.value.filter { it.name.startsWith("OpenRouter ·") }.map { it.name })
    }

    /** v3.6 (mục 1 + 3, smart-first): trong đoạn pool của chuỗi Chính, các mục OpenRouter khôn đứng TRƯỚC nhà pool thường — kể cả khi nhà thường được nối sớm hơn. */
    @Test fun poolChainPutsSmartOpenRouterBeforeOtherPoolProviders() = runTest {
        val attempts = mutableListOf<String>()
        val s = ProviderStore(
            tmp.root, AesGcmKeyCipher { key }, userAgent = "Mika/1.2.3",
            modelFactory = { cfg, _, _, _ ->
                object : ChatModel {
                    override val capabilities: Capabilities = cfg.capabilities
                    override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                        attempts += cfg.providerId
                        if (cfg.model == "deepseek-v4-ok-m") return ModelReply(emptyList(), StopReason.EndTurn, Usage(1, 1))
                        throw ModelError.Auth()
                    }
                }
            },
        )
        val a = s.connect("A", ProviderConfig.Kind.OpenAiCompat, "https://a.test/v1", "ka", listOf(ListedModel("dead-a")))
        val x = s.connect("X", ProviderConfig.Kind.OpenAiCompat, "https://x.test/v1", "kx", listOf(ListedModel("deepseek-v4-ok-m")))
        val orListed = listOf(
            ListedModel("liquid/lfm-3-1.7b:free"),
            ListedModel("nvidia/nemotron-3-ultra-550b-a55b:free"),
            ListedModel("google/gemma-4-31b-it:free"),
        )
        val orp = s.connect("OpenRouter", ProviderConfig.Kind.OpenAiCompat, "https://openrouter.ai/api/v1", "sk-or-x", orListed)
        s.fanOutOpenRouter("sk-or-x", orListed)
        val nemotron = s.providers.value.single { it.name == "OpenRouter · Nemotron" }
        val gemma = s.providers.value.single { it.name == "OpenRouter · Gemma" }
        s.use(ModelRole.Main, a.id, "dead-a", none)

        s.modelFor(ModelRole.Main)!!.complete("s", emptyList(), emptyList())
        // Thứ tự thử: A (vai Chính) → nhà OpenRouter gốc (tổng hợp ra Nemotron) → Nemotron → Gemma → X thường nối trước nhưng xếp cuối đoạn pool
        assertEquals(listOf(a.id, x.id), attempts) // rác Nemotron/Gemma bị lọc khỏi chuỗi chính 25/12/2026
    }

    @Test fun slowCallIsCutAndNextLinkServes() = runTest {
        val caps = Capabilities(toolCalls = true, vision = false, contextTokens = 64_000, reasoning = false)
        val attempts = mutableListOf<Int>()
        val failures = mutableListOf<String>()
        val hanging = object : ChatModel {
            override val capabilities: Capabilities = caps
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                attempts += 1
                delay(240_000) // ì hơn ngưỡng byte đầu tiên 180 giây (thời gian ảo của runTest)
                return ModelReply(emptyList(), StopReason.EndTurn, Usage(9, 9))
            }
        }
        val fast = object : ChatModel {
            override val capabilities: Capabilities = caps
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                attempts += 2
                return ModelReply(emptyList(), StopReason.EndTurn, Usage(3, 2))
            }
        }
        val ids = listOf(ServingLink("g", "Gemini", 1, 2, "m1"), ServingLink("g", "Gemini", 2, 2, "m1"))
        val model = FailoverChatModel(
            listOf(hanging, fast),
            nowMs = { testScheduler.currentTime },
            linkIds = ids,
            onFailed = { link, e, _ -> failures += "${link.keyIndex}:${keyErrorKind(e)}" },
        )
        val reply = model.complete("s", emptyList(), emptyList())
        assertEquals(Usage(3, 2), reply.usage)
        assertEquals(listOf(1, 2), attempts)
        // Key ì bị cắt được ghi là lỗi mạng (hạ tầng, cooldown ngắn), không phải key chết
        assertEquals(listOf("1:Network"), failures)
    }

    @Test fun streamingActivityResetsTheSlowCutoff() = runTest {
        val caps = Capabilities(toolCalls = true, vision = false, contextTokens = 64_000, reasoning = false)
        val attempts = mutableListOf<Int>()
        val slowButAlive = object : StreamingChatModel {
            override val capabilities: Capabilities = caps
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply =
                ModelReply(emptyList(), StopReason.EndTurn, Usage(1, 1))
            override suspend fun completeStreaming(
                system: String, messages: List<Message>, tools: List<ToolSpec>, onText: (String) -> Unit,
            ): ModelReply {
                attempts += 1
                // Tổng 60 giây > ngưỡng đứt 30 giây, nhưng cứ 20 giây lại có chữ mới → không bị cắt
                repeat(3) { delay(10_000); onText("đoạn ${it + 1}") }
                return ModelReply(listOf(Part.Text("xong")), StopReason.EndTurn, Usage(5, 5))
            }
        }
        val other = object : ChatModel {
            override val capabilities: Capabilities = caps
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                attempts += 2
                return ModelReply(emptyList(), StopReason.EndTurn, Usage(3, 2))
            }
        }
        val model = FailoverChatModel(listOf(slowButAlive, other), nowMs = { testScheduler.currentTime })
        val reply = model.completeStreaming("s", emptyList(), emptyList()) {}
        assertEquals(Usage(5, 5), reply.usage)
        assertEquals(listOf(1), attempts)
    }

    @Test fun streamingStallBeforeFirstTextIsCutAndFailsOver() = runTest {
        val caps = Capabilities(toolCalls = true, vision = false, contextTokens = 64_000, reasoning = false)
        val attempts = mutableListOf<Int>()
        val stalled = object : StreamingChatModel {
            override val capabilities: Capabilities = caps
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply =
                ModelReply(emptyList(), StopReason.EndTurn, Usage(1, 1))
            override suspend fun completeStreaming(
                system: String, messages: List<Message>, tools: List<ToolSpec>, onText: (String) -> Unit,
            ): ModelReply {
                attempts += 1
                delay(240_000) // chưa ra chữ nào đã ì quá ngưỡng byte đầu tiên 180 giây
                return ModelReply(emptyList(), StopReason.EndTurn, Usage(9, 9))
            }
        }
        val fast = object : ChatModel {
            override val capabilities: Capabilities = caps
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                attempts += 2
                return ModelReply(emptyList(), StopReason.EndTurn, Usage(3, 2))
            }
        }
        val model = FailoverChatModel(listOf(stalled, fast), nowMs = { testScheduler.currentTime })
        val reply = model.completeStreaming("s", emptyList(), emptyList()) {}
        assertEquals(Usage(3, 2), reply.usage)
        assertEquals(listOf(1, 2), attempts)
    }

    @Test fun temporaryExhaustionWaitsAndCyclesFromTheFirstLink() = runTest {
        val caps = Capabilities(toolCalls = true, vision = false, contextTokens = 64_000, reasoning = false)
        var clock = 0L
        val attempts = mutableListOf<Int>()
        val waits = mutableListOf<Long>()
        fun scripted(index: Int, succeedsFromMs: Long?) = object : ChatModel {
            override val capabilities: Capabilities = caps
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                attempts += index
                if (succeedsFromMs == null || clock < succeedsFromMs) throw ModelError.RateLimited(null)
                return ModelReply(emptyList(), StopReason.EndTurn, Usage(1, 1))
            }
        }
        val ids = listOf(ServingLink("g", "Gemini", 1, 2, "m1"), ServingLink("g", "Gemini", 2, 2, "m1"))
        val model = FailoverChatModel(
            listOf(scripted(1, 3_000L), scripted(2, null)),
            nowMs = { clock },
            linkIds = ids,
            neverStop = true,
            onWait = { waits += it },
            delayer = { clock += it },
        )
        model.complete("s", emptyList(), emptyList())
        // Vòng 1 cả hai key đều bị giới hạn → xoay ngay, hết key chờ 3 giây → vòng 2 TỪ KEY ĐẦU thành công (anh chốt 20:29: không chờ 1 phút)
        assertEquals(listOf(1, 2, 1), attempts)
        assertEquals(listOf(3_000L), waits)
    }

    // Tiêm rớt thượng nguồn (anh chốt 20:29 23/12/2026): key 1 sập xoay key 2 NGAY không
    // chờ; cả hai cùng sập thì vòng lại sau 2 giây, tuyệt đối không ngủ 1 phút.
    @Test fun upstreamDropRotatesKeyImmediatelyAndCyclesInSeconds() = runTest {
        val caps = Capabilities(toolCalls = true, vision = false, contextTokens = 64_000, reasoning = false)
        var clock = 0L
        val attempts = mutableListOf<Int>()
        val waits = mutableListOf<Long>()
        var round = 0
        fun scripted(index: Int) = object : ChatModel {
            override val capabilities: Capabilities = caps
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                attempts += index
                if (index == 1) round++
                if (round < 3) throw ModelError.Upstream(400, "Upstream request failed")
                return ModelReply(emptyList(), StopReason.EndTurn, Usage(1, 1))
            }
        }
        val model = FailoverChatModel(
            listOf(scripted(1), scripted(2)), nowMs = { clock }, neverStop = true,
            onWait = { waits += it }, delayer = { clock += it },
        )
        model.complete("s", emptyList(), emptyList())
        assertEquals(listOf(1, 2, 1, 2, 1), attempts)
        assertEquals(listOf(2_000L, 2_000L), waits)
        assertEquals(4_000L, clock)
    }

    @Test fun neverStopSingleLinkRateLimitedEventuallySucceeds() = runTest {
        val caps = Capabilities(toolCalls = true, vision = false, contextTokens = 64_000, reasoning = false)
        var clock = 0L
        var calls = 0
        val only = object : ChatModel {
            override val capabilities: Capabilities = caps
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                calls++
                if (calls < 3) throw ModelError.RateLimited(null)
                return ModelReply(emptyList(), StopReason.EndTurn, Usage(1, 1))
            }
        }
        val model = FailoverChatModel(
            listOf(only), nowMs = { clock }, neverStop = true,
            delayer = { clock += it },
        )
        // Đúng cảnh người dùng gặp: MỘT key duy nhất bị giới hạn theo phút — app tự chờ rồi thử lại, không dừng bắt bấm tay
        model.complete("s", emptyList(), emptyList())
        assertEquals(3, calls)
        assertEquals(6_000L, clock)
    }

    // Trạm trả Retry-After 44 phút (2.640.000ms): cooldown kẹp trần 5 giây, thử lại ngay
    // vài giây (anh chốt 20:29 23/12/2026: không chờ 1 phút hay lâu hơn).
    @Test fun rateLimitedRetryAfterCappedAtFiveSeconds() = runTest {
        assertEquals(5_000L, keyCooldownMs(ModelError.RateLimited(2_640_000L)))
        val caps = Capabilities(toolCalls = true, vision = false, contextTokens = 64_000, reasoning = false)
        var clock = 0L
        var calls = 0
        val only = object : ChatModel {
            override val capabilities: Capabilities = caps
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                calls++
                if (calls < 2) throw ModelError.RateLimited(2_640_000L)
                return ModelReply(emptyList(), StopReason.EndTurn, Usage(1, 1))
            }
        }
        val model = FailoverChatModel(
            listOf(only), nowMs = { clock }, neverStop = true,
            delayer = { clock += it },
        )
        model.complete("s", emptyList(), emptyList())
        assertEquals(2, calls)
        assertEquals(5_000L, clock)
    }

    // Anh chốt 23/12/2026: mọi key chết thì giữ nhiệm vụ chờ key mới, tự chạy tiếp — không
    // dừng ở trạng thái Chưa hoàn thành chờ bấm Tiếp tục/Bắt đầu lại.
    @Test fun allAuthFailureWaitsForNewKeyThenResumes() = runTest {
        val attempts = mutableListOf<String?>()
        var waits = 0
        lateinit var s: ProviderStore
        var pid = ""
        s = ProviderStore(tmp.root, AesGcmKeyCipher { key }, userAgent = "Mika/1.2.3",
            neverStopDelayer = { waits++; s.appendProviderKey(pid, "k3") },
            modelFactory = { cfg, apiKey, _, _ ->
                object : ChatModel {
                    override val capabilities: Capabilities = cfg.capabilities
                    override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                        attempts += apiKey
                        if (apiKey != "k3") throw ModelError.Auth()
                        return ModelReply(emptyList(), StopReason.EndTurn, Usage(1, 1))
                    }
                }
            })
        val p = s.connect("P", ProviderConfig.Kind.OpenAiCompat, "https://p.test/v1", "k1", listOf(ListedModel("m1")))
        pid = p.id
        assertEquals(2, s.appendProviderKey(p.id, "k2"))
        s.use(ModelRole.Main, p.id, "m1", none)
        s.modelFor(ModelRole.Main)!!.complete("s", emptyList(), emptyList())
        // Mỗi nhà một key trong chuỗi: k1 Auth bị xóa, dựng lại mới thử k2; k2 Auth cũng bị xóa rồi k3 chạy.
        assertEquals(listOf("k1", "k2", "k3"), attempts)
        assertEquals(listOf("k3"), s.providerKeys(p.id))
        assertEquals(2, waits)
    }

    // Hết lượt ngày ở mọi key cũng vậy: giữ nhiệm vụ chờ, key mới dán vào là tự chạy tiếp.
    @Test fun allDailyQuotaFailureWaitsForNewKeyThenResumes() = runTest {
        fun storeThrowing(dir: File, errors: Map<String, ModelError>, onWait: (ProviderStore, String) -> Unit): Pair<ProviderStore, () -> Int> {
            var waits = 0
            lateinit var s: ProviderStore
            var pid = ""
            s = ProviderStore(dir, AesGcmKeyCipher { key }, userAgent = "Mika/1.2.3",
                neverStopDelayer = { waits++; onWait(s, pid) },
                modelFactory = { cfg, apiKey, _, _ ->
                    object : ChatModel {
                        override val capabilities: Capabilities = cfg.capabilities
                        override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                            errors[apiKey]?.let { throw it }
                            return ModelReply(emptyList(), StopReason.EndTurn, Usage(1, 1))
                        }
                    }
                })
            val p = s.connect("P", ProviderConfig.Kind.OpenAiCompat, "https://p.test/v1", "k1", listOf(ListedModel("m1")))
            pid = p.id
            assertEquals(2, s.appendProviderKey(p.id, "k2"))
            s.use(ModelRole.Main, p.id, "m1", none)
            return s to { waits }
        }
        val appendK3: (ProviderStore, String) -> Unit = { st, pid -> st.appendProviderKey(pid, "k3") }
        // Cả hai key đều hết lượt ngày của nhà cung cấp
        val (s1, waits1) = storeThrowing(tmp.newFolder("a"),
            mapOf("k1" to ModelError.QuotaExceeded(), "k2" to ModelError.QuotaExceeded()), appendK3)
        s1.modelFor(ModelRole.Main)!!.complete("s", emptyList(), emptyList())
        // Key quota được giữ lại chờ reset; chuỗi chờ/dựng lại tới khi k3 chạy, không dừng.
        assertTrue(waits1() >= 1)
        // Một key chết + key còn lại hết lượt ngày: vẫn chờ key mới chứ không dừng.
        val (s2, waits2) = storeThrowing(tmp.newFolder("b"),
            mapOf("k1" to ModelError.Auth(), "k2" to ModelError.QuotaExceeded()), appendK3)
        s2.modelFor(ModelRole.Main)!!.complete("s", emptyList(), emptyList())
        // Mỗi nhà một key trong chuỗi: có thể chờ hơn một nhịp (key quota giữ chờ reset) rồi mới tới key mới.
        assertTrue(waits2() >= 1)
    }

    // Trạm chập lỗi thượng nguồn (kể cả gói trong 4xx): tự xoay sang key kế tiếp và suy luận
    // LUÔN max — tuyệt đối không hạ, kể cả mức đã lưu là Thấp (anh chốt 23/12/2026).
    @Test fun upstreamErrorRotatesKeyAndNeverDowngradesReasoning() = runTest {
        val attempts = mutableListOf<String?>()
        val efforts = mutableListOf<String?>()
        val s = ProviderStore(tmp.root, AesGcmKeyCipher { key }, userAgent = "Mika/1.2.3",
            modelFactory = { cfg, apiKey, _, setup ->
                efforts += setup.reasoningEffort
                object : ChatModel {
                    override val capabilities: Capabilities = cfg.capabilities
                    override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                        attempts += apiKey
                        if (apiKey == "k1") throw ModelError.Upstream(400, "Upstream request failed")
                        return ModelReply(emptyList(), StopReason.EndTurn, Usage(1, 1))
                    }
                }
            })
        val listed = listOf(ListedModel("m1", reasoningEfforts = listOf("low", "medium", "high", "xhigh", "max")))
        val p = s.connect("P", ProviderConfig.Kind.OpenAiCompat, "https://p.test/v1", "k1", listed)
        assertEquals(2, s.appendProviderKey(p.id, "k2"))
        s.use(ModelRole.Main, p.id, "m1", none)
        assertTrue(s.setReasoningEffort(ModelRole.Main, "low"))
        attempts.clear(); efforts.clear()
        s.modelFor(ModelRole.Main)!!.complete("s", emptyList(), emptyList())
        assertEquals("k1", attempts.first())
        assertEquals("k2", attempts.last())
        assertTrue(efforts.isNotEmpty() && efforts.all { it == "max" })
    }

    // ---------- Phòng AI 3.12: idle hai ngưỡng, cooldown đĩa, lỗi vĩnh viễn, trần 120 giây ----------

    @Test fun firstByteWaitUpTo12SecondsIsNotCut() = runTest {
        val caps = Capabilities(toolCalls = true, vision = false, contextTokens = 64_000, reasoning = false)
        // Suy luận mức tối đa: 90 giây chưa có hồi âm vẫn là bình thường, không cắt ở 60 giây như cũ.
        val slowThinker = object : ChatModel {
            override val capabilities: Capabilities = caps
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                delay(10_000)
                return ModelReply(emptyList(), StopReason.EndTurn, Usage(7, 7))
            }
        }
        val model = FailoverChatModel(listOf(slowThinker), nowMs = { testScheduler.currentTime })
        assertEquals(Usage(7, 7), model.complete("s", emptyList(), emptyList()).usage)
    }

    @Test fun streamStallAfterFirstTextIsCutAt12Seconds() = runTest {
        val caps = Capabilities(toolCalls = true, vision = false, contextTokens = 64_000, reasoning = false)
        val attempts = mutableListOf<Int>()
        val stallsMidStream = object : StreamingChatModel {
            override val capabilities: Capabilities = caps
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply =
                ModelReply(emptyList(), StopReason.EndTurn, Usage(1, 1))
            override suspend fun completeStreaming(
                system: String, messages: List<Message>, tools: List<ToolSpec>, onText: (String) -> Unit,
            ): ModelReply {
                attempts += 1
                delay(10_000) // chữ đầu tiên trong ngưỡng nghẽn 35 giây
                onText("đoạn đầu")
                delay(120_000) // rồi im lặng: quá ngưỡng stream-idle 30 giây thì cắt
                return ModelReply(emptyList(), StopReason.EndTurn, Usage(9, 9))
            }
        }
        val fast = object : ChatModel {
            override val capabilities: Capabilities = caps
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                attempts += 2
                return ModelReply(listOf(Part.Text("xong")), StopReason.EndTurn, Usage(3, 2))
            }
        }
        val shown = mutableListOf<String>()
        val model = FailoverChatModel(listOf(stallsMidStream, fast), nowMs = { testScheduler.currentTime })
        val reply = model.completeStreaming("s", emptyList(), emptyList()) { shown += it }
        assertEquals(Usage(3, 2), reply.usage)
        assertEquals(listOf(1, 2), attempts)
        // Nháp dở bị xoá trước khi mắt xích kế trả lời, không in trùng.
        assertEquals(listOf("đoạn đầu", "", "xong"), shown)
    }

    @Test fun onlyPreflightAliveGoesFirst() {
        val now = 1_000_000L
        assertEquals(LinkGate.Ready, linkGateOf(KeyLinkStatus(lastCheckedAtMs = now - 1_000), now))
        assertEquals(LinkGate.Cooling, linkGateOf(null, now))
        assertEquals(LinkGate.Cooling, linkGateOf(KeyLinkStatus(lastErrorKind = "QuotaExceeded", cooldownUntilMs = now + 5_000), now))
        assertEquals(LinkGate.Dead, linkGateOf(KeyLinkStatus(lastErrorKind = "Auth"), now))
    }

    @Test fun tricklingTextCutAt45SecondProgressCap() = runTest {
        val caps = Capabilities(toolCalls = true, vision = false, contextTokens = 64_000, reasoning = false)
        val attempts = mutableListOf<Int>()
        val trickle = object : StreamingChatModel {
            override val capabilities: Capabilities = caps
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>) =
                ModelReply(emptyList(), StopReason.EndTurn, Usage(1, 1))
            override suspend fun completeStreaming(system: String, messages: List<Message>, tools: List<ToolSpec>, onText: (String) -> Unit): ModelReply {
                attempts += 1
                repeat(10) { delay(5_000); onText("chữ lắt nhắt $it") }
                return ModelReply(emptyList(), StopReason.EndTurn, Usage(9, 9))
            }
        }
        val fast = object : ChatModel {
            override val capabilities: Capabilities = caps
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                attempts += 2
                return ModelReply(listOf(Part.Text("xong")), StopReason.EndTurn, Usage(3, 2))
            }
        }
        val model = FailoverChatModel(listOf(trickle, fast), nowMs = { testScheduler.currentTime })
        assertEquals(Usage(3, 2), model.completeStreaming("s", emptyList(), listOf(ToolSpec("check_result", "d", "{}"))) {}.usage)
        assertEquals(listOf(1, 2), attempts)
        assertTrue(testScheduler.currentTime in 45_000..46_000)
    }

    @Test fun rebuiltChainRespectsDiskCooldownCappedAtFiveSeconds() = runTest {
        val caps = Capabilities(toolCalls = true, vision = false, contextTokens = 64_000, reasoning = false)
        var clock = 1_000_000L
        var calls = 0
        val waits = mutableListOf<Long>()
        val only = object : ChatModel {
            override val capabilities: Capabilities = caps
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                calls++
                return ModelReply(emptyList(), StopReason.EndTurn, Usage(1, 1))
            }
        }
        // Cooldown đĩa còn 10 phút: chuỗi dựng lại chờ kẹp trần 5 giây,
        // và tuyệt đối không gõ key ngay lúc mới dựng.
        val model = FailoverChatModel(
            listOf(only), nowMs = { clock }, neverStop = true,
            linkGates = listOf(LinkGate.Cooling),
            linkCooldownUntilMs = listOf(clock + 600_000L),
            onWait = { waits += it },
            delayer = { clock += it },
        )
        model.complete("s", emptyList(), emptyList())
        assertEquals(1, calls)
        assertEquals(listOf(5_000L), waits)
        assertEquals(1_005_000L, clock)
    }

    @Test fun permanentConfigErrorsDoNotLoopForever() = runTest {
        val caps = Capabilities(toolCalls = true, vision = false, contextTokens = 64_000, reasoning = false)
        for (error in listOf<ModelError>(ModelError.ModelNotFound("m-x"), ModelError.ReasoningEffortRejected("invalid"))) {
            var clock = 0L
            var calls = 0
            val only = object : ChatModel {
                override val capabilities: Capabilities = caps
                override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                    calls++
                    throw error
                }
            }
            val model = FailoverChatModel(
                listOf(only), nowMs = { clock }, neverStop = true,
                delayer = { clock += it },
            )
            try {
                model.complete("s", emptyList(), emptyList())
                fail("phải ném lỗi cấu hình vĩnh viễn thay vì vòng chờ vô hạn: $error")
            } catch (e: ModelError) {
                assertTrue(e === error)
            }
            // Đúng một lần thử, không chờ cooldown, không dựng lại vòng nào.
            assertEquals(1, calls)
            assertEquals(0L, clock)
        }
    }

    @Test fun permanentLinkDoesNotBlockTemporaryLinkRecovery() = runTest {
        val caps = Capabilities(toolCalls = true, vision = false, contextTokens = 64_000, reasoning = false)
        var clock = 0L
        val attempts = mutableListOf<Int>()
        var secondCalls = 0
        val badModel = object : ChatModel {
            override val capabilities: Capabilities = caps
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                attempts += 1
                throw ModelError.ModelNotFound("m-x")
            }
        }
        val recovering = object : ChatModel {
            override val capabilities: Capabilities = caps
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                attempts += 2
                secondCalls++
                if (secondCalls == 1) throw ModelError.RateLimited(null)
                return ModelReply(emptyList(), StopReason.EndTurn, Usage(4, 4))
            }
        }
        val model = FailoverChatModel(
            listOf(badModel, recovering), nowMs = { clock }, neverStop = true,
            delayer = { clock += it },
        )
        // Mắt xích 1 lỗi vĩnh viễn nhưng mắt xích 2 chỉ bị giới hạn tạm thời: chờ rồi mắt xích 2 cứu được.
        assertEquals(Usage(4, 4), model.complete("s", emptyList(), emptyList()).usage)
        assertEquals(listOf(1, 2, 2), attempts)
    }

    @Test fun keyScoreRanksRealAgentLatencyFirst() {
        val fast = KeyLinkStatus(servedCount = 5, failCount = 0, servedLatencyMs = 20_000)
        val slowElite = KeyLinkStatus(servedCount = 5, failCount = 0, servedLatencyMs = 400_000)
        assertTrue(keyScore(fast, "deepseek-v4") > keyScore(slowElite, "gpt-6.3-astra"))
    }

    @Test fun toolStreamWithProgressGetsUpTo45Seconds() = runTest {
        val caps = Capabilities(toolCalls = true, vision = false, contextTokens = 64_000, reasoning = true)
        val progressing = object : StreamingChatModel {
            override val capabilities: Capabilities = caps
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>) =
                ModelReply(emptyList(), StopReason.EndTurn, Usage(1, 1))
            override suspend fun completeStreaming(system: String, messages: List<Message>, tools: List<ToolSpec>, onText: (String) -> Unit): ModelReply {
                repeat(4) { delay(10_000); onText("tiến triển ${it + 1}") }
                return ModelReply(listOf(Part.Text("xong")), StopReason.EndTurn, Usage(5, 5))
            }
        }
        val model = FailoverChatModel(listOf(progressing), nowMs = { testScheduler.currentTime })
        val seen = mutableListOf<String>()
        val reply = model.completeStreaming("s", emptyList(), listOf(ToolSpec("check_result", "verify", "{}"))) { seen += it }
        assertEquals(Usage(5, 5), reply.usage)
        assertEquals(4, seen.size)
    }

    // Nguyên văn lỗi 3.50 12:47 27/12: việc đơn giản Đồng hồ/Máy tính/test-346/check_result
    // chạy 3 phút 17 giây, nhà free stream reasoning giữ trần 45s không ra tool-call.
    // 3.51: việc đơn giản trần stream 20s cắt xoay nhà, ép tool-call lượt đầu truyền xuống
    // từng nhà, đo từng nhà báo ra Diễn biến, nhà thắng có tool-call.
    @Test fun simpleTaskCutsReasoningStreamAt20sForcesToolAndReportsTiming() = runTest {
        val caps = Capabilities(toolCalls = true, vision = false, contextTokens = 128_000, reasoning = false)
        var slowHints: CallHints? = null
        val slow = object : StreamingChatModel, HintedChatModel {
            override var callHints: CallHints = CallHints()
            override val capabilities: Capabilities = caps
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>) =
                ModelReply(emptyList(), StopReason.EndTurn, Usage(1, 1))
            override suspend fun completeStreaming(system: String, messages: List<Message>, tools: List<ToolSpec>, onText: (String) -> Unit): ModelReply {
                slowHints = callHints
                repeat(20) { delay(5_000); onText("suy luận ${it + 1}") }
                return ModelReply(listOf(Part.Text("muộn")), StopReason.EndTurn, Usage(5, 5))
            }
        }
        val fast = object : StreamingChatModel, HintedChatModel {
            override var callHints: CallHints = CallHints()
            override val capabilities: Capabilities = caps
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>) =
                ModelReply(listOf(Part.ToolCall("1", "check_result", "{}")), StopReason.ToolUse, Usage(5, 5))
            override suspend fun completeStreaming(system: String, messages: List<Message>, tools: List<ToolSpec>, onText: (String) -> Unit) =
                complete(system, messages, tools)
        }
        val timing = mutableListOf<String>()
        val model = FailoverChatModel(
            listOf(slow, fast), nowMs = { testScheduler.currentTime }, raceProviders = true,
            linkIds = listOf(
                ServingLink("slow", "Nhà chậm", 1, 1, "deepseek-v4"),
                ServingLink("fast", "Nhà nhanh", 1, 1, "astra-6.2"),
            ),
        )
        model.callHints = CallHints(forceToolCall = true, simpleTask = true, onProviderTiming = { timing += it })
        val reply = model.completeStreaming(
            "s", listOf(Message(com.wangzan101.mika.core.model.Role.User, listOf(Part.Text("Đồng hồ + Máy tính 13579+24680 + test-346.txt + check_result")), com.wangzan101.mika.core.model.Author.User)),
            listOf(ToolSpec("check_result", "verify", "{}")),
        ) {}
        assertTrue(reply.parts.any { it is Part.ToolCall })
        assertEquals(true, slowHints?.forceToolCall)
        assertEquals(true, slowHints?.simpleTask)
        assertTrue("nhà nhanh thắng, không chờ nhà chậm 75s: ${testScheduler.currentTime}", testScheduler.currentTime <= 15_000)
        assertTrue(timing.any { it.contains("Nhà nhanh") && it.contains("có gọi công cụ") && it.contains("nhà thắng") })
    }

    // 3.52 nguyên văn lỗi 3.51: nhà trả chữ/reasoning nhanh không được thắng lượt ép công cụ;
    // chỉ nhà ra tool-call mới thắng, nhà không tool bị ghi đo để hạ hàng.
    @Test fun forcedToolTextOnlyDoesNotWinRace() = runTest {
        val caps = Capabilities(toolCalls = true, vision = false, contextTokens = 128_000, reasoning = false)
        fun fake(reply: ModelReply, delayMs: Long) = object : StreamingChatModel {
            override val capabilities: Capabilities = caps
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply { delay(delayMs); return reply }
            override suspend fun completeStreaming(system: String, messages: List<Message>, tools: List<ToolSpec>, onText: (String) -> Unit) = complete(system, messages, tools)
        }
        val textOnly = fake(ModelReply(listOf(Part.Text("đang suy luận")), StopReason.EndTurn, Usage(1, 1)), 100)
        val tool = fake(ModelReply(listOf(Part.ToolCall("1", "check_result", "{}")), StopReason.ToolUse, Usage(1, 1)), 2_000)
        val timing = mutableListOf<String>()
        val model = FailoverChatModel(listOf(textOnly, tool), nowMs = { testScheduler.currentTime }, raceProviders = true,
            linkIds = listOf(ServingLink("a", "Inferaft", 1, 1, "deepseek-v4"), ServingLink("b", "Nhà tool", 1, 1, "astra-6.2")))
        model.callHints = CallHints(forceToolCall = true, simpleTask = true, onProviderTiming = { timing += it })
        val reply = model.completeStreaming("s", emptyList(), listOf(ToolSpec("check_result", "verify", "{}"))) {}
        assertTrue(reply.parts.any { it is Part.ToolCall })
        assertTrue(timing.any { it.contains("Inferaft") && it.contains("không gọi công cụ") })
        assertTrue(keyScore(KeyLinkStatus(noToolCount = 3, lastNoToolAtMs = System.currentTimeMillis()), "deepseek-v4") <
            keyScore(KeyLinkStatus(lastToolCallMs = 5_000), "deepseek-v4"))
    }


    // 3.68: viec kho/nao dua song song MOI nha elite cung luc, nha dung dau tien thang,
    // nha het luot/rong loai ngay ghi cooldown, khong xoay tuan tu cho nha cham.
    @Test fun hardTaskRacesAllEliteParallelFirstCorrectWinsQuotaDroppedImmediately() = runTest {
        val caps = Capabilities(toolCalls = true, vision = false, contextTokens = 128_000, reasoning = true)
        val started = mutableListOf<String>()
        fun fake(name: String, delayMs: Long, reply: ModelReply? = null, error: ModelError? = null) = object : ChatModel {
            override val capabilities: Capabilities = caps
            override val name: String = name
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                started += name; delay(delayMs)
                if (error != null) throw error
                return reply!!
            }
        }
        val ok = { t: String -> ModelReply(listOf(Part.Text(t)), StopReason.EndTurn, Usage(1, 1)) }
        val failures = mutableListOf<String>()
        val model = FailoverChatModel(
            listOf(
                fake("quota", 100, error = ModelError.QuotaExceeded()),
                fake("empty", 200, reply = ModelReply(emptyList(), StopReason.EndTurn, Usage(1, 1))),
                fake("slow1", 20_000, reply = ok("cham1")),
                fake("winner", 3_000, reply = ok("2B+2A lai 94 xac suat 1%")),
                fake("slow2", 25_000, reply = ok("cham2")),
                fake("slow3", 30_000, reply = ok("cham3")),
            ),
            nowMs = { testScheduler.currentTime }, raceProviders = true, neverStop = true,
            linkIds = (1..6).map { ServingLink("p$it", "Nha$it", 1, 1, if (it % 2 == 0) "deepseek-v4" else "astra-6.3") },
            onFailed = { link, _, _ -> failures += link.providerName },
        )
        model.callHints = CallHints(simpleTask = false)
        val reply = model.complete("s", emptyList(), emptyList())
        assertEquals(6, started.size) // mo het cung luc, khong hedge tung cum
        assertTrue(reply.parts.filterIsInstance<Part.Text>().any { "2B+2A" in it.text })
        assertTrue("thang som khong cho nha cham: ${testScheduler.currentTime}", testScheduler.currentTime <= 4_000)
        assertTrue("quota+rong loai ngay ghi cooldown: $failures", failures.containsAll(listOf("Nha1", "Nha2")))
        assertEquals(30_000L, FailoverChatModel.ELITE_FIRST_BYTE_MS)
    }

    @Test fun everyKeyCooldownIsCappedAtFiveSeconds() {
        assertEquals(5_000L, MAX_KEY_COOLDOWN_MS)
        assertEquals(5_000L, keyCooldownMs(ModelError.QuotaExceeded()))
        assertEquals(5_000L, keyCooldownMs(ModelError.Auth()))
        assertEquals(5_000L, keyCooldownMs(ModelError.ModelNotFound("m")))
        assertEquals(5_000L, keyCooldownMs(ModelError.ReasoningEffortRejected("x")))
        assertEquals(2_000L, keyCooldownMs(ModelError.Upstream(400, "Upstream request failed")))
        assertEquals(3_000L, NeverStopChatModel.DEFAULT_WAIT_MS)
        assertEquals(5_000L, FailoverChatModel.MAX_WAIT_MS)
        assertEquals(12_000L, FailoverChatModel.DEFAULT_FIRST_BYTE_TIMEOUT_MS)
        assertEquals(12_000L, FailoverChatModel.DEFAULT_STREAM_IDLE_TIMEOUT_MS)
        assertEquals(45_000L, FailoverChatModel.STREAM_PROGRESS_CAP_MS)
        assertEquals(9_000L, FailoverChatModel.SIMPLE_STREAM_CAP_MS) // 3.70 <10s
        assertEquals(1_000L, FailoverChatModel.SIMPLE_HEDGE_MS) // 3.63
        assertEquals(4_000L, FailoverChatModel.SIMPLE_FIRST_BYTE_MS) // 3.70
        assertEquals(9_000L, FailoverChatModel.SIMPLE_LONG_LANE_MS) // 3.70
        assertEquals(3_500L, FailoverChatModel.SIMPLE_RACE_IDLE_MS) // 3.70
        assertEquals(4_000L, FailoverChatModel.FAST_CHAT_FIRST_BYTE_MS) // 3.70 chat thuong
        assertEquals(9_000L, FailoverChatModel.FAST_CHAT_CAP_MS) // 3.70 chat thuong <10s tron
    }

    private class FakeModel(override val capabilities: Capabilities) : ChatModel {
        override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply =
            ModelReply(emptyList(), StopReason.EndTurn, Usage(3, 2))
    }
}
