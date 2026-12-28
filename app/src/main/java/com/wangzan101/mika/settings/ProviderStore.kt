package com.wangzan101.mika.settings

import android.content.Context
import com.wangzan101.mika.core.agent.AgentLoop
import com.wangzan101.mika.core.agent.ContextLimits
import com.wangzan101.mika.core.chatgpt.ChatGptAuth
import com.wangzan101.mika.core.chatgpt.ChatGptSession
import com.wangzan101.mika.core.chatgpt.ChatGptTokens
import com.wangzan101.mika.core.oauth.AccountSession
import com.wangzan101.mika.core.oauth.AccountTokens
import com.wangzan101.mika.core.oauth.OauthTokenResult
import com.wangzan101.mika.core.oauth.OpenRouterAuth
import com.wangzan101.mika.core.oauth.XaiAuth
import com.wangzan101.mika.core.model.AnthropicModel
import com.wangzan101.mika.core.model.BearerToken
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.ClientHeaders
import com.wangzan101.mika.core.model.GeminiModel
import com.wangzan101.mika.core.model.ListFailure
import com.wangzan101.mika.core.model.ListedModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelCatalog
import com.wangzan101.mika.core.model.ModelEndpoint
import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.model.ModelListResult
import com.wangzan101.mika.core.model.ModelProtocol
import com.wangzan101.mika.core.model.ModelRole
import com.wangzan101.mika.core.model.ModelSession
import com.wangzan101.mika.core.model.OpenAiCompatModel
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.PromptCaching
import com.wangzan101.mika.core.model.ResponsesModel
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.usage.TokenBudgetLimits
import com.wangzan101.mika.core.usage.UsagePurpose
import com.wangzan101.mika.core.usage.UsageSink
import com.wangzan101.mika.core.usage.UsageSource
import com.wangzan101.mika.core.usage.metered
import com.wangzan101.mika.local.LocalLlamaModel
import com.wangzan101.mika.local.LocalModelStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import com.wangzan101.mika.core.net.NetProxy
import okhttp3.OkHttpClient
import java.io.File
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * 一个模型接入:属于哪个服务商([providerId])、模型名、能力。接口类型、地址和名字照抄所属服务商(建模型时用);
 * Key 存在服务商上。这是存储内部的一层:用户只选「哪个用途用哪个模型」,配置随选择建、没人用就删。
 */
data class ProviderConfig(
    val id: String,
    val kind: Kind,
    val baseUrl: String,
    val model: String,
    val capabilities: Capabilities,
    /** 界面上显示的名字。 */
    val name: String = "",
    /** 所属 [Provider] 的 id;为空时由 [ProviderStore.save] 按接口类型、地址和名字归到对应服务商。 */
    val providerId: String = "",
) {
    /**
     * 接口类型。[OpenAiResponses] 用在模型列表给某个模型写明 Responses 协议时、预设「OpenAI」,以及添加自定义服务商时选了它;
     * [ChatGpt] 是用 ChatGPT 账号登录、用套餐额度调用的那一家:凭据是登录(见 [ChatGptSession]),不是 API Key。
     * [Xai] 同样是账号登录(设备码),凭据是登录不是 API Key,调用 xAI 自己的 Responses 接口。
     */
    enum class Kind {
        OpenAiCompat, Anthropic, Gemini, OpenAiResponses, ChatGpt, Xai, Local;

        /**
         * 这个接口类型发请求走哪种协议。用它筛掉接口写明了不支持的模型,见 [com.wangzan101.mika.ui.ModelSetupViewModel]
         * 的试调用。账号登录的两家(ChatGpt、Xai)都走 Responses;这两家不走那张表单的试调用(登录时已经核对过),
         * 所以这里只求写对,不影响筛谁。
         */
        val protocol: ModelProtocol
            get() = when (this) {
                OpenAiCompat -> ModelProtocol.ChatCompletions
                Anthropic -> ModelProtocol.Messages
                Gemini -> ModelProtocol.GenerateContent
                OpenAiResponses, ChatGpt, Xai -> ModelProtocol.Responses
                // AI noi bo chay ngay trong may (llama.cpp), khong qua HTTP; gan danh nghia
                // ChatCompletions de cac cho loc theo giao thuc khong loai nham.
                Local -> ModelProtocol.ChatCompletions
            }

        companion object {
            /** 模型单独指定的协议用哪种接口类型的适配器。 */
            fun of(protocol: ModelProtocol): Kind = when (protocol) {
                ModelProtocol.ChatCompletions -> OpenAiCompat
                ModelProtocol.Messages -> Anthropic
                ModelProtocol.GenerateContent -> Gemini
                ModelProtocol.Responses -> OpenAiResponses
            }

            /** 添加自定义服务商时可选的接口类型(填地址和 API Key 的)。Responses 排最后,和 README 里的次序一致。 */
            val withApiKey: List<Kind> = listOf(OpenAiCompat, Anthropic, Gemini, OpenAiResponses)
        }
    }
}

/**
 * 一个已连接的服务商:名字、接口类型、地址;Key 单独加密保存。
 * [models] 是最近一次列出的模型(「测试并保存」或刷新时记下,和配置存在同一个文件里);
 * 为 null 表示还没列过,空列表表示列过但服务不提供列表(或一个也没有)。
 * [sessionHeader] 是它要求放对话会话号的请求头名(来自预设,见 [ProviderPreset.sessionHeader]);不要的为 null。
 * [verifiedModels] 是在这家试调用(见 [ProviderStore.probe])得到过回复的模型名:不提供列表的服务商,模型名是手填的,
 * 没在这里的就没核实过(旧版本存下的都没有,那时不提供列表的服务商不试调用)。
 * [typedModels] 是用户手填、试调用通过后加进来的模型名(列表里没有、或这家列不出模型):刷新列表不丢,选模型时标「手填」。
 * [savedUntested] 是用户跳过测试直接存下的一家(见 [ProviderStore.connect]):既没列过模型、也没试调用过,
 * 所以 [models] 是空列表、[verifiedModels] 是空的,但那些「这家不提供列表」的说法对它不成立。
 * 之后成功列过一次模型或试通过一次就清掉(见 [ProviderStore.rememberModels]、[ProviderStore.markVerified])。
 */
data class Provider(
    val id: String,
    val name: String,
    val kind: ProviderConfig.Kind,
    val baseUrl: String,
    val models: List<ListedModel>? = null,
    val sessionHeader: String? = null,
    val verifiedModels: Set<String> = emptySet(),
    val typedModels: Set<String> = emptySet(),
    /**
     * Key 是怎么来的:用账号授权换来的(目前只有 [ProviderStore.OPENROUTER_SIGN_IN])为那一家的标记,用户自己填的为 null。
     * 标了的服务商详情里是账号登录的样子(退出登录、到对方页面删 Key),不是「更换 Key」。
     */
    val signIn: String? = null,
    val savedUntested: Boolean = false,
    /** 按模型名保留，用途切换后也能找回。 */
    val contextSettings: Map<String, ModelContextSettings> = emptyMap(),
    /** 用户说的某个模型能不能看图(按模型名):比列表和预设初值都算数,见 [ModelOptions.seesImages]。 */
    val visionOverrides: Map<String, Boolean> = emptyMap(),
    /** 这家每天所有模型、用途合计的已报告 Token 预算；null 不限制。 */
    val dailyTokenBudget: Long? = null,
) {
    val key: String get() = ProviderConnection.keyOf(kind, baseUrl, name)

    /**
     * [model] 在这家还没测试通过:这家没有可用的列表(不提供,或跳过测试存下时没列过),模型名是手填的,又没在
     * [verifiedModels] 里。账号登录的那几家模型名是固定的,不算。服务商页对这样在用的模型给「重新测试」。
     */
    fun untested(model: String): Boolean =
        kind != ProviderConfig.Kind.ChatGpt && kind != ProviderConfig.Kind.Xai && models?.isEmpty() == true && model !in verifiedModels
}

/** OkHttp 把超时换算为 Int 毫秒，秒数必须在换算后仍能存下。 */
internal val MODEL_READ_TIMEOUT_SECONDS = 1..(Int.MAX_VALUE / 1_000)

/** 留空的窗口沿用所选模型配置，留空的触发点交给核心自动计算，留空的读超时用全局默认(120 秒)。 */
data class ModelContextSettings(val windowTokens: Int? = null, val triggerTokens: Int? = null, val readTimeoutSeconds: Int? = null) {
    fun limits(modelWindow: Int): ContextLimits = ContextLimits.of(windowTokens ?: modelWindow, triggerTokens)

    fun validFor(modelWindow: Int): Boolean = (windowTokens == null || windowTokens > 0) &&
        (triggerTokens == null || (triggerTokens >= limits(modelWindow).minTrigger &&
            triggerTokens == limits(modelWindow).trigger)) &&
        (readTimeoutSeconds == null || readTimeoutSeconds in MODEL_READ_TIMEOUT_SECONDS)
}

/** 一个用途选了什么:一个具体模型、用主模型,或不用(只有看图可以不用)。 */
sealed interface RoleChoice {
    /** 用 [configId] 这条模型配置。 */
    data class Model(val configId: String) : RoleChoice
    data object SameAsMain : RoleChoice
    data object Off : RoleChoice
}

/**
 * 三个用途各选了什么,都是用户明说的,没有按能力推断的默认分配。
 * [main] 是主模型的配置 id,为 null 表示还没选;看图默认不用,轻量默认用主模型。
 */
data class RoleChoices(
    val main: String? = null,
    val vision: RoleChoice = RoleChoice.Off,
    val light: RoleChoice = RoleChoice.SameAsMain,
    /** 按用途保存,同一个模型可在不同用途选不同档位;「用主模型」连同它的档位一起跟随。 */
    val reasoningEfforts: Map<ModelRole, String> = emptyMap(),
) {
    /** 这个用途的选择;主模型没选时为 null。 */
    operator fun get(role: ModelRole): RoleChoice? = when (role) {
        ModelRole.Main -> main?.let(RoleChoice::Model)
        ModelRole.Vision -> vision
        ModelRole.Light -> light
    }

    /** 这个用途实际用的配置 id:「用主模型」取主模型的;不用、或主模型还没选时为 null。 */
    fun resolve(role: ModelRole): String? = when (val c = get(role)) {
        is RoleChoice.Model -> c.configId
        RoleChoice.SameAsMain -> main
        RoleChoice.Off, null -> null
    }

    /** 两个用途是否解析到同一条配置;任一用途没配时不算相同。 */
    fun sameModel(first: ModelRole, second: ModelRole): Boolean {
        val a = resolve(first) ?: return false
        return a == resolve(second)
    }

    /** 有用途在用的配置 id;其余的配置没人用,会被删掉。 */
    val referenced: Set<String> get() = ModelRole.entries.mapNotNull(::resolve).toSet()

    /** 改一个用途;这个用途不接受的选择(主模型只能是具体模型,轻量不能不用)返回 null。 */
    fun with(role: ModelRole, choice: RoleChoice): RoleChoices? = (when (role) {
        ModelRole.Main -> (choice as? RoleChoice.Model)?.let { copy(main = it.configId) }
        ModelRole.Vision -> copy(vision = choice)
        ModelRole.Light -> if (choice == RoleChoice.Off) null else copy(light = choice)
    })?.let { next ->
        if (get(role) == choice) next else next.copy(reasoningEfforts = reasoningEfforts - role)
    }

    fun reasoningEffort(role: ModelRole): String? = when (get(role)) {
        is RoleChoice.Model -> reasoningEfforts[role]
        RoleChoice.SameAsMain -> main?.let { reasoningEfforts[ModelRole.Main] }
        else -> null
    }

    /** 指向 [valid] 之外的选择退回默认:主模型变成没选,看图不用,轻量用主模型。 */
    fun keepOnly(valid: Set<String>): RoleChoices {
        fun RoleChoice.gone() = this is RoleChoice.Model && configId !in valid
        return RoleChoices(
            main = main?.takeIf { it in valid },
            vision = if (vision.gone()) RoleChoice.Off else vision,
            light = if (light.gone()) RoleChoice.SameAsMain else light,
            reasoningEfforts = reasoningEfforts.filterKeys { role -> (get(role) as? RoleChoice.Model)?.configId in valid },
        )
    }
}

/**
 * 建一个模型客户端时额外给的:[headers] 每个请求都带(客户端标识、会话号,见 [ClientHeaders]);
 * [maxOutputTokens] 限制回复长度(连接测试用),null 按适配器默认;[reasoningEffort] 是这个用途选的思考强度;
 * [thinkingTypes] 是模型列表写明这个模型接受的思考方式(见 [ListedModel.thinkingTypes]),没说为 null;
 * [readTimeoutSeconds] 是这条配置单独的读超时,慢速本地推理(#295)可调大,null 用全局默认(120 秒)。
 */
data class ClientSetup(
    val headers: Map<String, String> = emptyMap(),
    val maxOutputTokens: Int? = null,
    val reasoningEffort: String? = null,
    val thinkingTypes: List<String>? = null,
    val readTimeoutSeconds: Int? = null,
)

/** 「测试并保存」试调用(见 [ProviderStore.probe])的结果。 */
sealed interface ProbeResult {
    /** 模型调用了试用的工具:接口通,也会调用工具。 */
    data object ToolCalled : ProbeResult
    /** 接口通,模型只回了话、没调用工具:Mika 干活靠工具,这个模型当不了主模型。 */
    data object NoToolCall : ProbeResult
    /** 请求失败;[error] 带着服务端的报错。 */
    data class Failed(val error: ModelError) : ProbeResult
}

/**
 * 服务商、模型配置的存取与用途选择。配置存成 JSON 文件,API Key 经 [KeyCipher] 加密后另存一个文件,每个服务商一份。
 *
 * 用户只管两层:连了哪些服务商、每个用途([RoleChoices])用哪个模型。模型配置([ProviderConfig])是内部的一层:
 * 选模型时当场建,没有用途再用它就删掉(见 [prune];Key 按服务商存,删配置不动 Key)。
 * 用途选什么就是什么,不看能力标记;选具体模型时把对应标记记为 true(见 [choose])。
 *
 * 旧版本的文件:只有模型配置、Key 按配置 id 存的,读入时按 [ProviderConnection.keyOf] 归成服务商,
 * Key 取那组里任一条的,原来按配置 id 存的 Key 清掉(见 [migrate]);用途只记了显式指定的,
 * 读入时把那时实际生效的分配一次写明(见 [migrateRoles])。已迁移好的不再动,重复执行没有副作用。
 *
 * 拿来调用的模型只从 [modelFor] 出去,出去前一律套上计量(见 [metered]),每次调用都记到 [usage]:
 * 谁调用、调用几次都不用各自记账。
 */
class ProviderStore(
    dir: File,
    private val cipher: KeyCipher,
    private val usage: UsageSink = UsageSink { _, _ -> },
    /** 每次请求前实时查询这家当前本地日的已报告 Token；默认不启用每日限制。 */
    private val dailyUsage: (String) -> Long = { 0L },
    private val newId: () -> String = { UUID.randomUUID().toString() },
    /** 发给模型服务的 User-Agent;App 给 `Mika/<版本>`。 */
    private val userAgent: String = "Mika",
    /** 列模型:接口类型、地址、Key、每个请求都带的头。 */
    private val modelLister: suspend (ProviderConfig.Kind, String, String?, Map<String, String>) -> ModelListResult = ::listAvailable,
    /** 「用 ChatGPT 登录」的授权服务(换令牌、刷新、注销)。 */
    val chatGptAuth: ChatGptAuth = defaultChatGptAuth,
    /** xAI 订阅登录(设备码、刷新)。 */
    val xaiAuth: XaiAuth = defaultXaiAuth,
    /** OpenRouter 账号授权(换 Key)。 */
    val openRouterAuth: OpenRouterAuth = defaultOpenRouterAuth,
    /**
     * 建可调用的模型:配置、Key、服务商列表里给这个模型单独指定的接口(没有为 null,按配置的接口类型和地址)、请求头等。
     * 为 null 时用内置的适配器(测试里换成假的)。
     */
    modelFactory: ((ProviderConfig, String?, ModelEndpoint?, ClientSetup) -> ChatModel)? = null,
    /** Context của app, chỉ để xây mô hình AI nội bộ (Kind.Local); bản test để null. */
    private val appContext: Context? = null,
    /** Chờ key mới/lượt mở lại ở chuỗi chính không dừng (xem [NeverStopChatModel]); test thay bằng đồng hồ giả. */
    private val neverStopDelayer: suspend (Long) -> Unit = { delay(it) },
) {
    private val modelFactory: (ProviderConfig, String?, ModelEndpoint?, ClientSetup) -> ChatModel = modelFactory ?: ::buildModel
    /** 每个 ChatGPT 服务商一份:同一时刻只有一个在换令牌。 */
    private val chatGptTokens = mutableMapOf<String, ChatGptTokens>()
    /** 每个订阅账号一份,和 ChatGPT 一样同一时刻只有一个在换令牌。 */
    private val accountTokens = mutableMapOf<String, AccountTokens>()
    private val configFile = File(dir, CONFIG_FILE)
    private val keyFile = File(dir, KEY_FILE)
    private val keyStatusFile = File(dir, KEY_STATUS_FILE)
    private val chatGptHostFile = File(dir, CHATGPT_HOST_FILE)
    private val json = Json { ignoreUnknownKeys = true }

    private val _providers = MutableStateFlow<List<Provider>>(emptyList())
    /** 已连接的服务商,按连接的先后。 */
    val providers: StateFlow<List<Provider>> = _providers.asStateFlow()

    // 换 Key 时服务商列表可能没变，额度页用版本号作废旧结果。
    private val _providerKeyRevisions = MutableStateFlow<Map<String, Long>>(emptyMap())
    internal val providerKeyRevisions = _providerKeyRevisions.asStateFlow()

    private val _configs = MutableStateFlow<List<ProviderConfig>>(emptyList())
    val configs: StateFlow<List<ProviderConfig>> = _configs.asStateFlow()

    private val _roles = MutableStateFlow(RoleChoices())
    /** 三个用途各选了什么;指向的配置都在 [configs] 里。 */
    val roles: StateFlow<RoleChoices> = _roles.asStateFlow()

    /**
     * 服务商 id → 加密后的 Key 列表(按添加先后)。旧版本每家只有一把 Key,读入时自动变成只有一个元素的列表
     * (见 [load] 的兼容读法);写盘时只有一个元素仍写成单个字符串,和旧格式一致,多个才写成数组。
     * 多个 Key 是用户明确要求的(同一家多个账号轮着用,见 FailoverChatModel 的按 Key 轮换)。
     */
    private var keys: Map<String, List<String>> = emptyMap()

    private val _keyStatuses = MutableStateFlow<Map<String, List<KeyLinkStatus>>>(emptyMap())
    /**
     * Trạng thái từng key đã ghi nhận lúc chạy (Phòng AI v3.4): hãng → danh sách theo số thứ tự key —
     * lần dùng gần nhất, lỗi gần nhất, bị bỏ qua đến khi nào. Lưu xuống đĩa (file riêng cạnh file key)
     * để trang Cài đặt hiện chip trạng thái cả sau khi app khởi động lại. Chỉ ghi SỐ THỨ TỰ, không giá trị key.
     */
    val keyStatuses: StateFlow<Map<String, List<KeyLinkStatus>>> = _keyStatuses.asStateFlow()

    private val _servingMain = MutableStateFlow<ServingLink?>(null)
    /** Mắt xích đang chạy cho mô hình chính (chỉ trong bộ nhớ): dòng «Đang chạy: …» trên màn hình trò chuyện đọc ở đây. */
    val servingMain: StateFlow<ServingLink?> = _servingMain.asStateFlow()

    private val _failoverNotices = MutableSharedFlow<String>(extraBufferCapacity = 16)
    /** Câu thông báo mỗi khi chuỗi dự phòng của mô hình chính chuyển key vì hết lượt / key chết (xem [failoverNoticeText]). */
    val failoverNotices: SharedFlow<String> = _failoverNotices.asSharedFlow()

    private val _chainWaitNote = MutableStateFlow<String?>(null)
    /**
     * Câu chờ hiện trên màn hình trò chuyện trong lúc chuỗi mô hình chính đang chờ cooldown để vòng lại
     * (v3.5, cơ chế không dừng): đúng câu [AgentLoop.RETRY_WAIT_NOTE] của đường thử lại ở :core;
     * null = không phải đang chờ. Đặt khi chuỗi bắt đầu một lần chờ dài, xoá khi mắt xích chính được gọi lại / chạy ngon.
     */
    val chainWaitNote: StateFlow<String?> = _chainWaitNote.asStateFlow()

    /**
     * Phòng AI 3.12: chuỗi mô hình chính của một phiên (sessionId = [ModelSession.id] của hội
     * thoại) bắt đầu/kết thúc chờ cooldown. TaskService gắn vào đây để run đang chờ không chiếm
     * slot hàng đợi (waitingCooldown + promote), tin mới không bị chặn sau một run đang ngủ chờ key.
     */
    @Volatile var onChainWaiting: ((sessionId: String, waiting: Boolean) -> Unit)? = null

    /** Gần hết token xịn/chuỗi elite còn ít nhà sống: TaskService tự mở việc tìm+gắn nhà xịn hợp lệ. */
    @Volatile var onEliteReplenishmentNeeded: ((String) -> Unit)? = null
    @Volatile private var lastReplenishmentAtMs = 0L

    internal fun maybeRequestEliteReplenishment(reason: String, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastReplenishmentAtMs < 6 * 60 * 60 * 1000L) return
        val healthyEliteProviders = _providers.value.count { p ->
            val cfg = _configs.value.firstOrNull { it.providerId == p.id } ?: poolConfigFor(p)
            cfg != null && isEliteMainModel(cfg.model) && providerKeys(p.id).any { it.isNotBlank() } &&
                (_keyStatuses.value[p.id]?.firstOrNull()?.cooldownUntilMs ?: 0L) <= now
        }
        if (!force && healthyEliteProviders > 2) return
        lastReplenishmentAtMs = now
        onEliteReplenishmentNeeded?.invoke("$reason; nhà elite còn sống=$healthyEliteProviders")
    }

    private val _checkingKeys = MutableStateFlow(false)
    /** Đang kiểm tra trước toàn bộ key hay không (v3.5): nút «Kiểm tra tất cả key» trong Cài đặt đọc ở đây. */
    val checkingKeys: StateFlow<Boolean> = _checkingKeys.asStateFlow()

    private val _keyCheckNote = MutableStateFlow<String?>(null)
    /** Tiến trình/kết quả kiểm nhà sống hiện ngay trong Cài đặt, không để anh nhìn nút quay mù. */
    val keyCheckNote: StateFlow<String?> = _keyCheckNote.asStateFlow()

    /** Chỉ một đợt kiểm tra key chạy tại một thời điểm (nút bấm tay và đợt tự động khi mở app dùng chung). */
    private val keyCheckMutex = Mutex()

    /** Mốc đợt kiểm tra key gần nhất (tự động hay bấm tay đều tính), cho [autoCheckKeys] giãn cách. */
    @Volatile private var lastKeyCheckAtMs = 0L

    /** Đợt kiểm tra key tự động chạy trên phạm vi này (ngoài đường chat), sống theo tiến trình như chính store. */
    private val autoCheckScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        dir.mkdirs()
        load()
        loadKeyStatuses()
        purgeKnownDeadAuthKeys()
    }

    fun list(): List<ProviderConfig> = _configs.value

    fun provider(id: String): Provider? = _providers.value.firstOrNull { it.id == id }

    /**
     * 新增或替换同 id 的模型配置(新增的要再交给 [choose],否则下次读入时没人用会被删掉)。
     * 配置挂到 [ProviderConfig.providerId] 指的服务商下(接口类型、地址、名字以服务商的为准);
     * 没指或指的不存在,就按接口类型、地址和名字找对应的服务商,找不到新建一个。
     * [apiKey] 是那个服务商的 Key:null 表示不改,空串表示清除。
     */
    @Synchronized
    fun save(cfg: ProviderConfig, apiKey: String?) {
        val p = provider(cfg.providerId) ?: findOrAddProvider(ProviderConnection.displayName(cfg), cfg.kind, cfg.baseUrl)
        val attached = cfg.copy(providerId = p.id, kind = p.kind, baseUrl = p.baseUrl, name = p.name)
        val list = _configs.value
        val i = list.indexOfFirst { it.id == cfg.id }
        _configs.value = if (i >= 0) list.toMutableList().also { it[i] = attached } else list + attached
        if (apiKey != null) setKey(p.id, apiKey)
        writeConfig()
    }

    /** 这个模型配置所属服务商的 Key。 */
    fun apiKey(configId: String): String? =
        _configs.value.firstOrNull { it.id == configId }?.let { providerKey(it.providerId) }

    /** 服务商的 Key(列表里的第一把,给只需要一把 Key 的地方用)。解不开(例如密钥库被系统清掉)时当作没有 Key。 */
    fun providerKey(providerId: String): String? = providerKeys(providerId).firstOrNull()

    /** 服务商的全部 Key,按添加先后;解不开的那把跳过。没有为 null 的位置:解不开就当没有。 */
    fun providerKeys(providerId: String): List<String> {
        val enc = synchronized(this) { keys[providerId] } ?: return emptyList()
        return enc.mapNotNull { runCatching { String(cipher.decrypt(decode(it))) }.getOrNull() }
    }

    /** 服务商存了几把 Key。 */
    fun keyCount(providerId: String): Int = synchronized(this) { keys[providerId]?.size ?: 0 }

    /**
     * Các key đã lưu của một hãng, theo đúng thứ tự xoay vòng, để trang chi tiết nhà cung cấp liệt kê:
     * số thứ tự, đuôi đã che, chip trạng thái. Hãng đăng nhập bằng tài khoản (ChatGPT/xAI/OpenRouter)
     * không có danh sách này — "key" của chúng là phiên đăng nhập, trang chi tiết đã có phần tài khoản riêng.
     */
    fun keyRows(providerId: String): List<KeyRowUi> {
        val p = provider(providerId) ?: return emptyList()
        if (p.kind == ProviderConfig.Kind.ChatGpt || p.kind == ProviderConfig.Kind.Xai || p.signIn != null) return emptyList()
        val all = providerKeys(providerId).filter { it.isNotBlank() }
        val statuses = _keyStatuses.value[providerId].orEmpty()
        val serving = _servingMain.value
        val now = System.currentTimeMillis()
        return all.mapIndexed { i, key ->
            val isServing = serving != null && serving.providerId == providerId && serving.keyIndex == i + 1
            KeyRowUi(i + 1, keyTail(key), keyChipUi(statuses.getOrNull(i), isServing, now, dailyResetHint(p)))
        }
    }

    /**
     * Giờ lượt miễn phí theo ngày của TỪNG hãng mở lại (v3.5-C; giờ Việt Nam): Gemini reset theo nửa đêm
     * giờ Thái Bình Dương ≈ 15:00; OpenRouter reset 00:00 UTC = 07:00. Hãng chưa rõ giờ reset thì giữ
     * lệ cũ "~15:00" trong [keyChipUi].
     */
    private fun dailyResetHint(p: Provider): String = when {
        p.kind == ProviderConfig.Kind.Gemini -> "sống lại lúc 15:00"
        p.name.contains("OpenRouter", ignoreCase = true) || p.baseUrl.contains("openrouter", ignoreCase = true) ->
            "sống lại lúc 07:00"
        else -> "mở lại ~15:00"
    }

    /** Đọc trạng thái key đã lưu; file hỏng/thiếu thì bỏ qua. Phần vượt quá số key hiện còn (key đã thay/xoá) bị cắt. */
    private fun loadKeyStatuses() {
        if (!keyStatusFile.isFile) return
        runCatching {
            val root = json.parseToJsonElement(keyStatusFile.readText()).jsonObject
            _keyStatuses.value = root.mapValues { (pid, v) ->
                v.jsonArray.map { e ->
                    val o = e.jsonObject
                    KeyLinkStatus(
                        lastUsedAtMs = (o["u"] as? JsonPrimitive)?.longOrNull ?: 0L,
                        lastErrorKind = (o["e"] as? JsonPrimitive)?.content,
                        lastErrorAtMs = (o["t"] as? JsonPrimitive)?.longOrNull ?: 0L,
                        cooldownUntilMs = (o["c"] as? JsonPrimitive)?.longOrNull ?: 0L,
                        servedCount = (o["s"] as? JsonPrimitive)?.intOrNull ?: 0,
                        failCount = (o["f"] as? JsonPrimitive)?.intOrNull ?: 0,
                        servedLatencyMs = (o["l"] as? JsonPrimitive)?.longOrNull ?: 0L,
                        lastCheckedAtMs = (o["k"] as? JsonPrimitive)?.longOrNull ?: 0L,
                        lastFirstByteMs = (o["fb"] as? JsonPrimitive)?.longOrNull ?: -1L,
                        lastToolCallMs = (o["tc"] as? JsonPrimitive)?.longOrNull ?: 0L,
                        noToolCount = (o["nt"] as? JsonPrimitive)?.intOrNull ?: 0,
                        lastNoToolAtMs = (o["ntt"] as? JsonPrimitive)?.longOrNull ?: 0L,
                    )
                }.take(keys[pid]?.size ?: 0)
            }.filterValues { it.isNotEmpty() }
        }
    }

    private fun saveKeyStatuses() {
        val text = buildJsonObject {
            _keyStatuses.value.forEach { (pid, list) ->
                putJsonArray(pid) {
                    list.forEach { s ->
                        addJsonObject {
                            if (s.lastUsedAtMs > 0) put("u", s.lastUsedAtMs)
                            s.lastErrorKind?.let { put("e", it) }
                            if (s.lastErrorAtMs > 0) put("t", s.lastErrorAtMs)
                            if (s.cooldownUntilMs > 0) put("c", s.cooldownUntilMs)
                            if (s.servedCount > 0) put("s", s.servedCount)
                            if (s.failCount > 0) put("f", s.failCount)
                            if (s.servedLatencyMs > 0) put("l", s.servedLatencyMs)
                            if (s.lastCheckedAtMs > 0) put("k", s.lastCheckedAtMs)
                            if (s.lastFirstByteMs >= 0) put("fb", s.lastFirstByteMs)
                            if (s.lastToolCallMs > 0) put("tc", s.lastToolCallMs)
                            if (s.noToolCount > 0) put("nt", s.noToolCount)
                            if (s.lastNoToolAtMs > 0) put("ntt", s.lastNoToolAtMs)
                        }
                    }
                }
            }
        }.toString()
        runCatching { writeAtomically(keyStatusFile, text) }
    }

    /** Cập nhật trạng thái của key số [index] (1-based) của một hãng rồi lưu xuống đĩa; index không hợp lệ thì bỏ qua. */
    private fun updateKeyStatus(providerId: String, index: Int, change: (KeyLinkStatus) -> KeyLinkStatus) {
        if (index <= 0) return
        synchronized(this) {
            val count = keys[providerId]?.size ?: 0
            if (index > count) return
            val current = _keyStatuses.value[providerId].orEmpty()
            val size = maxOf(current.size, index)
            val next = (0 until size).map { i -> current.getOrElse(i) { KeyLinkStatus() } }
                .toMutableList().also { it[index - 1] = change(it[index - 1]) }
            _keyStatuses.value = _keyStatuses.value + (providerId to next)
            saveKeyStatuses()
        }
    }

    /** Key API chết xác thực thật thì xóa hẳn khỏi kho; phiên đăng nhập tài khoản không xóa theo đường này. */
    private fun canDeleteAuthKey(providerId: String): Boolean {
        val p = provider(providerId) ?: return false
        return p.kind != ProviderConfig.Kind.ChatGpt && p.kind != ProviderConfig.Kind.Xai && p.signIn == null
    }

    @Synchronized
    private fun removeProviderKeyAt(providerId: String, index: Int): Boolean {
        if (index <= 0 || !canDeleteAuthKey(providerId)) return false
        val all = providerKeys(providerId)
        if (index > all.size) return false
        setKeys(providerId, all.filterIndexed { i, _ -> i != index - 1 })
        val statuses = _keyStatuses.value[providerId].orEmpty()
        if (statuses.isNotEmpty()) {
            val next = statuses.filterIndexed { i, _ -> i != index - 1 }
            _keyStatuses.value = if (next.isEmpty()) _keyStatuses.value - providerId
                else _keyStatuses.value + (providerId to next)
            saveKeyStatuses()
        }
        return true
    }

    /** Dọn key đã biết chết Auth từ bản cũ ngay khi mở app; Quota/RateLimited chờ reset nên giữ nguyên. */
    private fun purgeKnownDeadAuthKeys() {
        for ((providerId, statuses) in _keyStatuses.value.toMap()) {
            statuses.indices.reversed().forEach { i ->
                if (statuses[i].lastErrorKind == "Auth") removeProviderKeyAt(providerId, i + 1)
            }
        }
    }

    /** [FailoverChatModel] báo một mắt xích bắt đầu được gọi: ghi lần dùng; là mô hình chính thì cập nhật dòng «Đang chạy». */
    private fun noteKeyAttempt(link: ServingLink, role: ModelRole) {
        if (role == ModelRole.Main) _servingMain.value = link
        updateKeyStatus(link.providerId, link.keyIndex) { it.copy(lastUsedAtMs = System.currentTimeMillis()) }
    }

    /** Mắt xích vừa chạy ngon: xoá lỗi/cooldown đã ghi cho key đó (nó đã khoẻ lại). */
    private fun noteKeyServed(link: ServingLink, latencyMs: Long = 0L) {
        updateKeyStatus(link.providerId, link.keyIndex) {
            it.copy(
                lastErrorKind = null, cooldownUntilMs = 0L,
                servedCount = it.servedCount + 1,
                servedLatencyMs = it.servedLatencyMs + latencyMs.coerceAtLeast(0L),
                lastCheckedAtMs = System.currentTimeMillis(),
            )
        }
    }

    /** Mắt xích vừa sập: ghi loại lỗi + thời điểm hết bị bỏ qua, để Cài đặt hiện chip «Hết lượt» / «Lỗi xác thực». */
    private fun noteKeyFailed(link: ServingLink, error: ModelError, cooldownUntilMs: Long) {
        // Anh chốt 26/12/2026: Auth thật = key chết, tự xóa hẳn để khỏi tốn nhịp xoay;
        // hết lượt/quota/rate-limit chỉ chờ reset nên GIỮ key, ghi cooldown như cũ.
        if (error is ModelError.Auth && removeProviderKeyAt(link.providerId, link.keyIndex)) {
            maybeRequestEliteReplenishment("${link.providerName} Auth, đã xóa key chết", force = true)
            return
        }
        val now = System.currentTimeMillis()
        updateKeyStatus(link.providerId, link.keyIndex) {
            it.copy(lastErrorKind = keyErrorKind(error), lastErrorAtMs = now, cooldownUntilMs = cooldownUntilMs, failCount = it.failCount + 1)
        }
        if (error is ModelError.QuotaExceeded || error is ModelError.DailyBudgetExceeded ||
            error is ModelError.RateLimited || error is ModelError.Auth
        ) maybeRequestEliteReplenishment("${link.providerName} ${keyErrorKind(error)}")
    }

    /** Chuỗi dự phòng của mô hình chính vừa chuyển key vì hết lượt / key chết: phát câu thông báo cho màn hình trò chuyện. */
    private fun noteKeySwitch(from: ServingLink, to: ServingLink, error: ModelError) {
        failoverNoticeText(from, to, error)?.let { _failoverNotices.tryEmit(it) }
    }

    // ---------- Kiểm tra trước key (Phòng AI v3.5: «check sẵn») ----------

    /** Kết quả kiểm tra một key: sống, sập (kèm lỗi thật), hoặc không kết luận được (lỗi cấu hình/mạng trung gian — giữ nguyên trạng thái đã ghi). */
    private sealed interface KeyCheck {
        data object Alive : KeyCheck
        data class Failed(val error: ModelError) : KeyCheck
        data object Inconclusive : KeyCheck
    }

    /**
     * Kiểm tra TỪNG key đã lưu của mọi hãng dùng API key (hãng đăng nhập bằng tài khoản bỏ qua,
     * đúng quy tắc liệt kê của [keyRows]): mỗi key được kiểm chứng MỘT lần theo [validateKey] —
     * nhà đã có model được cấu hình thì bằng một lần GỌI THẬT tối thiểu tới đúng model đó (v3.6);
     * nhà chưa có model nào được cấu hình thì mới nhìn qua đường liệt kê mô hình.
     * Kết quả ghi vào đúng kho trạng thái mà lúc chạy vẫn dùng ([updateKeyStatus]): sống → xoá lỗi/cooldown
     * đã ghi; hết lượt → đúng loại lỗi + cooldown theo bảng [keyCooldownMs]; key chết (401) → lỗi xác thực.
     * Nhờ vậy chip trong Cài đặt hiện đúng tình trạng TRƯỚC khi chạy việc, và cổng [gateFor] cho chuỗi
     * dự phòng bỏ qua key đã biết chết ngay từ lần thử đầu tiên. Trả về số key đã kiểm tra;
     * đang có đợt kiểm tra khác chạy thì thôi (trả 0).
     */
    suspend fun checkAllKeys(): Int {
        if (!keyCheckMutex.tryLock()) return 0
        lastKeyCheckAtMs = System.currentTimeMillis()
        _checkingKeys.value = true
        try {
            data class Job(val provider: Provider, val index: Int, val key: String)
            val jobs = _providers.value.flatMap { provider ->
                if (keyRows(provider.id).isEmpty()) emptyList()
                else providerKeys(provider.id).filter { it.isNotBlank() }
                    .mapIndexed { i, key -> Job(provider, i + 1, key) }
            }
            if (jobs.isEmpty()) {
                _keyCheckNote.value = "Chưa có nhà nào để kiểm"
                return 0
            }
            var done = 0; var alive = 0; var limited = 0; var dead = 0; var unknown = 0
            fun note(finished: Boolean = false) {
                val clock = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale("vi", "VN"))
                    .format(java.util.Date())
                _keyCheckNote.value = if (finished)
                    "Đã kiểm ${jobs.size} nhà lúc $clock · sống $alive · hết lượt $limited · chết $dead · chưa rõ $unknown"
                else
                    "Đang kiểm nhà sống $done/${jobs.size} · sống $alive · hết lượt $limited · chết $dead · chưa rõ $unknown"
            }
            note()
            val gate = Semaphore(6)
            val results = coroutineScope {
                jobs.map { job ->
                    async {
                        val result = gate.withPermit {
                            // Một nhà ì không được giữ cả đợt: 12 giây không hồi âm là chưa rõ,
                            // giữ key chờ lượt sau, không kết luận chết.
                            withTimeoutOrNull(KEY_CHECK_TIMEOUT_MS) { validateKey(job.provider, job.key) }
                                ?: KeyCheck.Inconclusive
                        }
                        synchronized(this@ProviderStore) {
                            done++
                            when (result) {
                                KeyCheck.Alive -> alive++
                                KeyCheck.Inconclusive -> unknown++
                                is KeyCheck.Failed -> if (result.error is ModelError.Auth) dead++ else limited++
                            }
                            note()
                        }
                        job to result
                    }
                }.awaitAll()
            }
            // Ghi ngược theo từng nhà: Auth bị xóa thật không làm lệch chỉ số key còn lại.
            results.groupBy { it.first.provider.id }.values.forEach { group ->
                group.sortedByDescending { it.first.index }.forEach { (job, result) ->
                    recordKeyCheck(job.provider.id, job.index, result)
                }
            }
            note(finished = true)
            return jobs.size
        } finally {
            _checkingKeys.value = false
            keyCheckMutex.unlock()
        }
    }

    /**
     * Tự kiểm tra key khi mở app (v3.5): chạy nền ngoài đường chat; bỏ qua nếu đợt kiểm tra gần nhất
     * (tự động hay bấm tay) cách đây chưa tới [AUTO_CHECK_MIN_INTERVAL_MS] — mở/đóng app liên tục không gọi thừa.
     */
    fun autoCheckKeys() {
        if (System.currentTimeMillis() - lastKeyCheckAtMs < AUTO_CHECK_MIN_INTERVAL_MS) return
        autoCheckScope.launch { runCatching { checkAllKeys() } }
    }

    /**
     * Một key còn sống hay không. Nhà đã có model được cấu hình (đang giữ một vai, hoặc còn cấu hình
     * đã lưu) thì kiểm tra bằng MỘT LẦN GỌI THẬT tối thiểu tới đúng model đó ([probeKeyCheck]) —
     * Phòng AI v3.6: chỉ nhìn đường liệt kê thì key «sống giả» vẫn qua được (liệt kê được nhưng gọi
     * thật bị từ chối quyền trên đúng model đang dùng), nên kết quả kiểm tra phải khớp lúc chạy thật.
     * Nhà chưa có model nào được cấu hình thì mới nhìn qua đường liệt kê mô hình của chính hãng đó
     * (rẻ, không tốn lượt gọi mô hình).
     */
    private suspend fun validateKey(p: Provider, key: String): KeyCheck {
        val cfg = checkConfigFor(p)
        return if (cfg != null) probeKeyCheck(p, key, cfg) else listKeyCheck(p, key)
    }

    /** Cấu hình dùng để kiểm tra key của nhà [p]: cấu hình đang giữ vai của nhà đó trước; không có thì cấu hình đầu đã lưu của nhà. */
    private fun checkConfigFor(p: Provider): ProviderConfig? =
        ModelRole.entries.firstNotNullOfOrNull { r -> configFor(r)?.takeIf { it.providerId == p.id } }
            ?: _configs.value.firstOrNull { it.providerId == p.id }

    /** Kiểm tra bằng đường liệt kê mô hình (chỉ dùng khi nhà chưa có model được cấu hình — xem [validateKey]). */
    private suspend fun listKeyCheck(p: Provider, key: String): KeyCheck =
        when (val r = listModels(p.kind, p.baseUrl, key, p.sessionHeader)) {
            is ModelListResult.Ok -> KeyCheck.Alive
            is ModelListResult.Failed -> when (r.reason) {
                ListFailure.Auth -> KeyCheck.Failed(ModelError.Auth())
                ListFailure.Quota -> KeyCheck.Failed(ModelError.QuotaExceeded())
                ListFailure.RateLimited -> KeyCheck.Failed(ModelError.RateLimited(null))
                ListFailure.Network, ListFailure.ProxyUnreachable -> KeyCheck.Failed(ModelError.Network())
                ListFailure.Server -> KeyCheck.Failed(ModelError.Server(500))
                ListFailure.NotSupported -> probeKey(p, key)
                // Địa chỉ sai / trả lời không đọc được / proxy từ chối: không phải lỗi của key — không kết luận.
                else -> KeyCheck.Inconclusive
            }
        }

    /** Hãng không cho liệt kê mô hình: kiểm tra bằng một lần gọi thử tối thiểu với đúng key đó, dùng mô hình đã cấu hình của hãng. */
    private suspend fun probeKey(p: Provider, key: String): KeyCheck {
        val cfg = checkConfigFor(p) ?: return KeyCheck.Inconclusive
        return probeKeyCheck(p, key, cfg)
    }

    /**
     * Kiểm tra một key bằng một lần gọi thật tối thiểu ([probe]) tới model [cfg] của chính hãng đó:
     * gọi được (kể cả chỉ trả lời chữ mà không gọi công cụ) = key sống. Lỗi nhà cung cấp trả về được
     * phân loại bằng đúng bảng [keyCooldownMs] như lúc chạy thật, nên trạng thái ghi ra khớp hành vi
     * của chuỗi dự phòng; riêng các lỗi không nói lên điều gì về key (trả lời không đọc được, proxy
     * chặn giữa đường) thì KHÔNG kết luận — không bao giờ vì chúng mà ghi key chết.
     */
    private suspend fun probeKeyCheck(p: Provider, key: String, cfg: ProviderConfig): KeyCheck =
        when (val r = probe(p.kind, p.baseUrl, key, p.sessionHeader, cfg.model, listedOf(cfg)?.endpoint, cfg.capabilities)) {
            is ProbeResult.Failed -> when (r.error) {
                is ModelError.BadResponse, is ModelError.Proxy -> KeyCheck.Inconclusive
                else -> KeyCheck.Failed(r.error)
            }
            else -> KeyCheck.Alive
        }

    /** Ghi kết quả kiểm tra trước của key số [index] (1-based): sống thì xoá lỗi/cooldown đã ghi; sập thì ghi loại lỗi + hạn cooldown (cùng bảng [keyCooldownMs] với lúc chạy). */
    private fun recordKeyCheck(providerId: String, index: Int, result: KeyCheck) {
        val now = System.currentTimeMillis()
        when (result) {
            KeyCheck.Inconclusive -> updateKeyStatus(providerId, index) {
                it.copy(lastCheckedAtMs = now)
            }
            KeyCheck.Alive -> updateKeyStatus(providerId, index) {
                it.copy(lastErrorKind = null, cooldownUntilMs = 0L, lastCheckedAtMs = now)
            }
            is KeyCheck.Failed -> {
                if (result.error is ModelError.Auth && removeProviderKeyAt(providerId, index)) {
                    maybeRequestEliteReplenishment("${provider(providerId)?.name ?: providerId} Auth, đã xóa key chết", force = true)
                } else {
                    // Quota/RateLimited/DailyBudget: hết lượt chờ reset, tuyệt đối giữ key.
                    updateKeyStatus(providerId, index) {
                        it.copy(
                            lastErrorKind = keyErrorKind(result.error), lastErrorAtMs = now,
                            cooldownUntilMs = now + keyCooldownMs(result.error), lastCheckedAtMs = now,
                        )
                    }
                }
            }
        }
    }

    /**
     * 给服务商再加一把 Key(ô «dán key» ở trang Mô hình, xem com.wangzan101.mika.settings.PasteKey):
     * 已经存着的一模一样的 Key 不重复加。返回值:加上后这家共有几把 Key(> 0);
     * Key 已存在时返回它现在的序号取负(第 2 把已存在返回 -2);服务商不存在或 Key 为空返回 0。
     */
    @Synchronized
    fun appendProviderKey(providerId: String, apiKey: String): Int {
        if (provider(providerId) == null) return 0
        val k = apiKey.trim()
        if (k.isEmpty()) return 0
        val existing = providerKeys(providerId)
        val at = existing.indexOf(k)
        if (at >= 0) return -(at + 1)
        setKeys(providerId, existing + k)
        return existing.size + 1
    }

    /** 只为仍匹配这次额度查询的服务商配置取 Key。 */
    @Synchronized
    internal fun allowanceKey(provider: Provider, revision: Long): String? =
        if (matchesAllowanceConnection(provider, revision)) providerKey(provider.id) else null

    internal fun matchesAllowanceConnection(provider: Provider, revision: Long): Boolean {
        val current = provider(provider.id) ?: return false
        return current.baseUrl == provider.baseUrl && current.kind == provider.kind && current.signIn == provider.signIn &&
            (_providerKeyRevisions.value[provider.id] ?: 0L) == revision
    }

    /** 这个服务商存了 Key 没有(本地服务可以不填)。 */
    fun hasKey(providerId: String): Boolean = synchronized(this) { providerId in keys }

    /**
     * 「测试并保存」连上了一个服务商:存下它(名字、接口类型、地址、Key)和列出的模型。
     * 接口类型、地址和名字都相同的服务商已经有了,就更新那一个(换 Key、换列表),不重复添加。
     * [apiKey] 为 null 时不改已存的 Key。[verified] 是这次试调用得到回复的模型名,记进 [Provider.verifiedModels];
     * [typed] 是其中用户手填的,记进 [Provider.typedModels]。
     * [signIn] 是 Key 的来历(见 [Provider.signIn]):用户自己填 Key 的为 null,授权来的为那一家的标记。
     * 两种来历各是各的服务商(地址、名字一样也不合并):授权不会顶掉用户自己填的 Key,退出登录也只删授权来的那把。
     * [untested] 为真是用户跳过测试直接存下的(见 [Provider.savedUntested]):一个模型都没列、也没试调用。
     * 已经有这一家、而且它列过模型或核实过时,不会因为这个参数被重新标成没测过。
     */
    @Synchronized
    fun connect(
        name: String, kind: ProviderConfig.Kind, baseUrl: String, apiKey: String?, models: List<ListedModel>,
        sessionHeader: String? = ProviderPresets.forBaseUrl(baseUrl)?.sessionHeader,
        verified: Set<String> = emptySet(),
        signIn: String? = null,
        typed: Set<String> = emptySet(),
        untested: Boolean = false,
    ): Provider {
        val found = findOrAddProvider(name, kind, baseUrl, signIn)
        // 跳过测试时没有列表可存:这家之前列过的留着,不要用空表把已有的列表盖掉
        val listed = if (untested && models.isEmpty()) found.models ?: models else models
        val p = found.copy(
            models = listed, sessionHeader = sessionHeader,
            verifiedModels = found.verifiedModels + verified, typedModels = found.typedModels + typed,
            // 这次没测、这家也没有核实过的模型、也没列过列表,才是「没测过」;别的情况一律按测过
            savedUntested = untested && verified.isEmpty() && found.verifiedModels.isEmpty() && listed.isEmpty(),
        )
        _providers.value = _providers.value.map { if (it.id == p.id) p else it }
        repairUnavailableReasoningEfforts()
        if (apiKey != null) setKey(p.id, apiKey)
        writeConfig()
        return p
    }

    /** 记下服务商最近一次列出的模型。列出来了,就说明「没测过」不再成立(跳过测试存下的那家在这里清掉标记)。 */
    @Synchronized
    fun rememberModels(providerId: String, models: List<ListedModel>) {
        if (provider(providerId) == null) return
        _providers.value = _providers.value.map {
            if (it.id == providerId) it.copy(models = models, savedUntested = false) else it
        }
        repairUnavailableReasoningEfforts()
        writeConfig()
    }

    /**
     * 记下 [model] 在这家试调用得到了回复(见 [Provider.verifiedModels])。
     * 试通过了就说明「没测过」不再成立,跳过测试存下的那家在这里清掉标记——这个模型本来就在
     * [Provider.verifiedModels] 里时也要清,不能直接返回。
     */
    @Synchronized
    fun markVerified(providerId: String, model: String) {
        val p = provider(providerId) ?: return
        if (model in p.verifiedModels && !p.savedUntested) return
        _providers.value = _providers.value.map {
            if (it.id == providerId) it.copy(verifiedModels = it.verifiedModels + model, savedUntested = false) else it
        }
        writeConfig()
    }

    /** 记下用户在这家手填的 [model](见 [Provider.typedModels])。 */
    @Synchronized
    fun markTyped(providerId: String, model: String) {
        val p = provider(providerId) ?: return
        if (model in p.typedModels) return
        _providers.value = _providers.value.map { if (it.id == providerId) it.copy(typedModels = it.typedModels + model) else it }
        writeConfig()
    }

    /** 换掉一个服务商的 Key(它下面的模型都用这一个)。 */
    @Synchronized
    fun updateProviderKey(providerId: String, apiKey: String) {
        if (provider(providerId) != null) setKey(providerId, apiKey)
    }

    /**
     * 删掉一个服务商:它下面的模型配置和 Key 一起删。用着它的用途退回默认(主模型变成没选,看图不用,轻量用主模型);
     * 界面上删除前已经说明哪些用途要重新选。删的是 ChatGPT 的,连注册到的 client_id 一起忘掉(本机标识留着):
     * 下次登录重新注册,可以换一个账号。
     */
    @Synchronized
    fun removeProvider(providerId: String) {
        if (provider(providerId)?.kind == ProviderConfig.Kind.ChatGpt) {
            writeAtomically(chatGptHostFile, buildJsonObject { put("hostId", chatGptRegistration().first) }.toString())
        }
        _providers.value = _providers.value.filterNot { it.id == providerId }
        _configs.value = _configs.value.filterNot { it.providerId == providerId }
        _roles.value = _roles.value.keepOnly(_configs.value.map { it.id }.toSet())
        prune()
        if (providerId in keys) setKey(providerId, "")
        _providerKeyRevisions.value -= providerId
        if (providerId in _keyStatuses.value) {
            _keyStatuses.value = _keyStatuses.value - providerId
            saveKeyStatuses()
        }
        writeConfig()
    }

    /**
     * 把服务商 [providerId] 下的 [model] 用作 [role]:这个模型还没有配置就按 [caps] 建一条,再交给 [choose]。
     * 服务商不存在时返回 false。
     */
    @Synchronized
    fun use(role: ModelRole, providerId: String, model: String, caps: Capabilities): Boolean {
        val p = provider(providerId) ?: return false
        val id = _configs.value.firstOrNull { it.providerId == p.id && it.model == model }?.id
            ?: newId().also { save(ProviderConfig(it, p.kind, p.baseUrl, model, caps, p.name, p.id), null) }
        return choose(role, RoleChoice.Model(id))
    }

    /**
     * Đặt một file mô hình GGUF đã tải (tên file trong thư mục models của app) làm mô hình
     * chính qua nhà cung cấp AI nội bộ; chưa có nhà cung cấp này thì tạo mới. Không cần API key.
     */
    @Synchronized
    fun useLocalModel(fileName: String): Boolean {
        val p = _providers.value.firstOrNull { it.kind == ProviderConfig.Kind.Local }
            ?: findOrAddProvider(LOCAL_PROVIDER_NAME, ProviderConfig.Kind.Local, "")
        return use(ModelRole.Main, p.id, fileName, LocalLlamaModel.DEFAULT_CAPABILITIES)
    }

    /**
     * 定一个用途:用户选什么就是什么,不看能力标记。选具体模型当主模型时把工具调用标记记为 true(运行时据此发工具定义);
     * 看图标记不改存着的,在 [configFor] 里按当下的选择推出来,换走了就跟着回去。之后没人用的配置删掉。
     * 配置不存在、或这个用途不接受这种选择(见 [RoleChoices.with])时返回 false。
     */
    @Synchronized
    fun choose(role: ModelRole, choice: RoleChoice): Boolean {
        if (choice is RoleChoice.Model && _configs.value.none { it.id == choice.configId }) return false
        val next = _roles.value.with(role, choice) ?: return false
        if (choice is RoleChoice.Model) {
            _configs.value = _configs.value.map { c ->
                if (c.id != choice.configId) c
                else if (role == ModelRole.Main) c.copy(capabilities = c.capabilities.copy(toolCalls = true))
                else c
            }
        }
        _roles.value = next
        prune()
        writeConfig()
        return true
    }

    /** 只改这个用途;不支持的协议、跟随主模型的用途或列表明确不支持的档位不接受。 */
    @Synchronized
    fun setReasoningEffort(role: ModelRole, effort: String?): Boolean {
        if (_roles.value[role] !is RoleChoice.Model) return false
        val cfg = configFor(role) ?: return false
        val listed = provider(cfg.providerId)?.models?.firstOrNull { it.id == cfg.model }
        val options = ReasoningOptions.of(cfg, listed)
        if (effort != null && (options == null || effort !in options.levels)) return false
        _roles.value = _roles.value.copy(reasoningEfforts =
            if (effort == null) _roles.value.reasoningEfforts - role else _roles.value.reasoningEfforts + (role to effort))
        writeConfig()
        return true
    }

    @Synchronized
    fun setModelContext(configId: String, settings: ModelContextSettings): Boolean {
        val cfg = _configs.value.firstOrNull { it.id == configId } ?: return false
        val p = provider(cfg.providerId) ?: return false
        if (!settings.validFor(cfg.capabilities.contextTokens)) return false
        val saved = if (settings == ModelContextSettings()) p.contextSettings - cfg.model
            else p.contextSettings + (cfg.model to settings)
        val updated = _providers.value.map { if (it.id == p.id) p.copy(contextSettings = saved) else it }
        try {
            writeAtomically(configFile, configJson(updated))
        } catch (_: Exception) {
            return false
        }
        _providers.value = updated
        return true
    }

    /** 修改这家每日 Token 预算；写盘失败时保留内存和盘上原值。 */
    @Synchronized
    fun setDailyTokenBudget(providerId: String, limit: Long?): Boolean {
        if (limit != null && !TokenBudgetLimits.valid(limit)) return false
        val p = provider(providerId) ?: return false
        val updated = _providers.value.map { if (it.id == p.id) p.copy(dailyTokenBudget = limit) else it }
        try {
            writeAtomically(configFile, configJson(updated))
        } catch (_: Exception) {
            return false
        }
        _providers.value = updated
        return true
    }

    /** 记下用户说的 [model] 能不能看图(见 [Provider.visionOverrides]);服务商不存在时返回 false。 */
    @Synchronized
    fun setModelVision(providerId: String, model: String, sees: Boolean): Boolean {
        val p = provider(providerId) ?: return false
        _providers.value = _providers.value.map { if (it.id == p.id) p.copy(visionOverrides = p.visionOverrides + (model to sees)) else it }
        writeConfig()
        return true
    }

    /** 看图模型的「看图定位已验证」(开发者选项里改);看图用主模型时改的是主模型那条配置。没有看图模型时不动。 */
    @Synchronized
    fun setVisionGroundingVerified(verified: Boolean) {
        val id = _roles.value.resolve(ModelRole.Vision) ?: return
        _configs.value = _configs.value.map { c ->
            if (c.id == id) c.copy(capabilities = c.capabilities.copy(groundingVerified = verified)) else c
        }
        writeConfig()
    }

    /**
     * 这个用途实际用的配置;没选、不用时为 null。看图标记按当下推出来,不看存着的列表数据有没有写:
     * 看图这一路总是 true(用户选了它来看图);别的用途按 [ModelOptions.seesImages]——用户在这个模型上说过的为准,
     * 没说过而看图也用这条配置(选了同一个模型,或「用主模型」)的,同样算能看,截图直接附给它,不必另调一次看图。
     */
    fun configFor(role: ModelRole): ProviderConfig? {
        val choices = _roles.value
        val cfg = choices.resolve(role)?.let { id -> _configs.value.firstOrNull { it.id == id } } ?: return null
        val sees = role == ModelRole.Vision || ModelOptions.seesImages(cfg.capabilities.vision,
            provider(cfg.providerId)?.visionOverrides?.get(cfg.model), usedForVision = choices.resolve(ModelRole.Vision) == cfg.id)
        return if (sees == cfg.capabilities.vision) cfg else cfg.copy(capabilities = cfg.capabilities.copy(vision = sees))
    }

    /** 主模型在它那家还没测试通过时给出那一家(见 [Provider.untested]);任务因模型失败时据此提示去「重新测试」。 */
    fun untestedMainProvider(): Provider? {
        val cfg = configFor(ModelRole.Main) ?: return null
        return provider(cfg.providerId)?.takeIf { it.untested(cfg.model) }
    }

    /**
     * 这个用途用的模型,套好计量;没选、不用时为 null。用量记在 [role] 名下:「用主模型」的看图、轻量调用
     * 记作看图、轻量,服务商和模型是主模型那条配置的。这是 App 里建可调用模型的唯一入口。
     * [session] 是这次调用属于的对话(同一段对话里建的模型都给同一个);服务商声明了会话头的,每个请求都带上它。
     */
    fun modelFor(role: ModelRole, session: ModelSession = ModelSession.fresh()): ChatModel? {
        val primary = configFor(role) ?: return null
        // Chuỗi mô hình CHÍNH không bao giờ dừng chờ bấm (anh chốt 23/12/2026): lỗi tạm thời tự
        // vòng lại trong chuỗi; mọi key chết/hết lượt ngày thì giữ nhiệm vụ chờ key mới/lượt mở
        // lại, mỗi vòng dựng lại chuỗi từ cấu hình mới nhất (xem [NeverStopChatModel]).
        // AI nội bộ là lựa chọn offline có chủ đích nên không bọc.
        if (role == ModelRole.Main && primary.kind != ProviderConfig.Kind.Local) {
            return NeverStopChatModel(
                build = { buildChainModel(role, session) },
                onWait = {
                    _chainWaitNote.value = AgentLoop.RETRY_WAIT_NOTE
                    onChainWaiting?.invoke(session.id, true)
                },
                delayer = neverStopDelayer,
            )
        }
        return buildChainModel(role, session)
    }

    /** Dựng chuỗi dự phòng theo cấu hình/key TẠI THỜI ĐIỂM GỌI; [modelFor] và vòng chờ key mới dùng chung. */
    private fun buildChainModel(role: ModelRole, session: ModelSession): ChatModel? {
        val primary = configFor(role) ?: return null
        // AI nội bộ làm chính = lựa chọn offline có chủ đích: không tự ý gọi thêm nhà cloud nào khác.
        if (primary.kind == ProviderConfig.Kind.Local) {
            if (role == ModelRole.Main) {
                _servingMain.value = ServingLink(
                    primary.providerId, provider(primary.providerId)?.name ?: primary.name, 0, 0, primary.model,
                )
            }
            return buildMetered(primary, role, session)
        }
        val chain = failoverChain(primary, role)
        // Mỗi nhà có thể có NHIỀU key (nhiều tài khoản của người dùng): chuỗi được trải ra
        // một mắt xích cho mỗi key, key của nhà trước nằm trước key của nhà sau. Nhờ vậy khi một key
        // hết hạn mức/bị giới hạn, FailoverChatModel tự chuyển sang KEY KẾ TIẾP CỦA CÙNG NHÀ trước,
        // hết key của nhà đó mới sang nhà kế tiếp; thời gian "bỏ qua" (cooldown) của nó tính theo từng
        // mắt xích = từng key, và nhà chỉ có 1 key thì hành vi y hệt như trước.
        // Suy luận LUÔN max — tuyệt đối không tự hạ khi trạm chập (anh chốt 23/12/2026, thay cơ
        // chế hạ mức cũ): trạm/key sập thì xoay key/nhóm khác, thử lại vô hạn ở mức tối đa của
        // từng model (ép ở buildMetered qua ReasoningOptions.forcedMax).
        val builtRaw = chain.flatMap { cfg -> keyLinks(cfg, role, session).map { (m, link) -> Triple(m, link, cfg) } }
        // Chấm key thông minh để chạy trước (26/12/2026): hạng model + tỉ lệ chạy ngon + tốc độ
        // đo thật; nhà chính anh chọn được cộng điểm ưu tiên, key yếu/sập nhiều xuống cuối hàng.
        val built = if (role == ModelRole.Main) {
            builtRaw.withIndex().sortedByDescending { (idx, t) ->
                val st = _keyStatuses.value[t.second.providerId]?.getOrNull(t.second.keyIndex - 1)
                keyScore(st, t.second.model) + if (t.third.providerId == primary.providerId) 60.0 else 0.0 - idx * 0.01
            }.map { it.value }
        } else builtRaw
        // Kể cả chuỗi chỉ có MỘT mắt xích cũng bọc FailoverChatModel (nó ủy thác thẳng cho mắt xích đó,
        // hành vi gọi y hệt): nhờ vậy trạng thái key — đang chạy key nào, key nào vừa sập — luôn được
        // ghi nhận (v3.4), thay vì chỉ ghi khi có từ hai mắt xích trở lên.
        // v3.5: mỗi mắt xích kèm CỔNG theo trạng thái key đã lưu (key chết bị bỏ qua từ lần thử đầu);
        // chuỗi mô hình CHÍNH bật cơ chế không dừng (chờ cooldown rồi vòng lại thay vì dừng chờ người dùng),
        // và báo câu chờ lên màn hình qua [chainWaitNote] — xoá câu chờ mỗi khi mắt xích chính lại được gọi / chạy ngon.
        return FailoverChatModel(
            built.map { it.first },
            linkIds = built.map { it.second },
            linkGates = built.map { gateFor(it.third, it.second) },
            // Chuỗi dựng lại tôn trọng cooldown đã lưu đĩa của từng key (3.12), không gõ lại ngay.
            linkCooldownUntilMs = built.map { cooldownUntilFor(it.third, it.second) },
            neverStop = role == ModelRole.Main,
            raceProviders = role == ModelRole.Main,
            simpleOnlyLinks = if (role == ModelRole.Main) built.indices.filter { isFastLightModel(built[it].third.model) }.toSet() else emptySet(),
            onAttempt = { link ->
                if (role == ModelRole.Main) {
                    _chainWaitNote.value = null
                    onChainWaiting?.invoke(session.id, false)
                }
                noteKeyAttempt(link, role)
            },
            onServed = { link, latencyMs ->
                if (role == ModelRole.Main) {
                    _chainWaitNote.value = null
                    onChainWaiting?.invoke(session.id, false)
                }
                noteKeyServed(link, latencyMs)
            },
            onTiming = { link, firstByteMs, totalMs, hasTool ->
                updateKeyStatus(link.providerId, link.keyIndex) {
                    it.copy(lastFirstByteMs = firstByteMs, lastToolCallMs = if (hasTool) totalMs else it.lastToolCallMs,
                        noToolCount = if (hasTool) 0 else if (totalMs >= 7_000L) it.noToolCount + 1 else it.noToolCount,
                        lastNoToolAtMs = if (!hasTool && totalMs >= 7_000L) System.currentTimeMillis() else it.lastNoToolAtMs)
                }
            },
            onFailed = ::noteKeyFailed,
            onSwitch = if (role == ModelRole.Main) ::noteKeySwitch else { _, _, _ -> },
            onWait = if (role == ModelRole.Main) { waitMs ->
                // Câu chờ chỉ hiện khi chờ đủ lâu; nhả slot hàng đợi thì ngay mọi lần chờ.
                if (waitMs >= FailoverChatModel.WAIT_NOTE_MIN_MS) _chainWaitNote.value = AgentLoop.RETRY_WAIT_NOTE
                onChainWaiting?.invoke(session.id, true)
            } else { _ -> },
            // Một chỗ chờ duy nhất cho cả chuỗi (cooldown trong chuỗi + chờ key mới ở lớp bọc):
            // máy thật là delay thật, test thay bằng đồng hồ giả qua neverStopDelayer.
            delayer = neverStopDelayer,
        )
    }

    /**
     * Cổng của một mắt xích theo trạng thái key ĐÃ LƯU (v3.5): key đã biết chết (lỗi xác thực) thì chuỗi
     * bỏ qua hẳn cho tới khi kiểm tra trước xác nhận nó sống lại, hoặc người dùng thay cả danh sách key
     * (đường thay key xoá trạng thái đã ghi). Hai nhà đăng nhập bằng tài khoản không có cổng:
     * «key» của chúng là phiên đăng nhập, hết hạn thì đường đăng nhập lại tự lo.
     */
    private fun gateFor(cfg: ProviderConfig, link: ServingLink): LinkGate {
        if (cfg.kind == ProviderConfig.Kind.ChatGpt || cfg.kind == ProviderConfig.Kind.Xai) return LinkGate.Ready
        val status = _keyStatuses.value[link.providerId]?.getOrNull(link.keyIndex - 1) ?: return LinkGate.Ready
        return linkGateOf(status, System.currentTimeMillis())
    }

    /** Hạn cooldown đã lưu đĩa của một mắt xích (epoch ms; 0 = không chờ) để chuỗi dựng lại tôn trọng (3.12). */
    private fun cooldownUntilFor(cfg: ProviderConfig, link: ServingLink): Long {
        if (cfg.kind == ProviderConfig.Kind.ChatGpt || cfg.kind == ProviderConfig.Kind.Xai) return 0L
        return _keyStatuses.value[link.providerId]?.getOrNull(link.keyIndex - 1)?.cooldownUntilMs ?: 0L
    }

    /** Các mắt xích của một cấu hình trong chuỗi dự phòng: mỗi key một mắt xích (theo thứ tự đã lưu), kèm danh tính mắt xích. */
    private fun keyLinks(cfg: ProviderConfig, role: ModelRole, session: ModelSession): List<Pair<ChatModel, ServingLink>> {
        val providerName = provider(cfg.providerId)?.name ?: cfg.name
        // Hai nhà đăng nhập bằng tài khoản: thứ lưu trong "key" là phiên đăng nhập duy nhất, không có nhiều key.
        if (cfg.kind == ProviderConfig.Kind.ChatGpt || cfg.kind == ProviderConfig.Kind.Xai) {
            return listOf(buildMetered(cfg, role, session) to ServingLink(cfg.providerId, providerName, 1, 1, cfg.model))
        }
        val all = providerKeys(cfg.providerId).filter { it.isNotBlank() }
        // Chuẩn anh 26/12/2026: mỗi nhà đúng MỘT key hợp lệ trong chuỗi xoay; nhiều nhà khác nhau
        // xoay mãi, không trải nhiều key/Gmail của cùng một nhà để lách hạn mức. Key cũ vẫn lưu,
        // chỉ chọn key điểm cao nhất (khỏe/nhanh/model xịn) làm key chính của nhà đó.
        val statuses = _keyStatuses.value[cfg.providerId].orEmpty()
        val now = System.currentTimeMillis()
        val usable = all.indices.filter { i ->
            val st = statuses.getOrNull(i)
            st == null || (st.lastErrorKind != "Auth" && st.cooldownUntilMs <= now)
        }
        val candidates = usable.ifEmpty { all.indices.toList() }
        val bestIndex = candidates.maxByOrNull { i -> keyScore(statuses.getOrNull(i), cfg.model) } ?: -1
        return listOf(
            buildMetered(cfg, role, session, keyOverride = all.getOrNull(bestIndex)) to
                ServingLink(cfg.providerId, providerName, if (bestIndex < 0) 0 else bestIndex + 1, all.size, cfg.model),
        )
    }

    /**
     * Chuỗi dự phòng cho cấu hình chính [primary]: nó đứng đầu, sau đó lần lượt các cấu hình
     * Main/Nhẹ/Nhìn của các nhà CLOUD khác đã có key sẵn (mỗi nhà tối đa một mắt xích).
     * AI nội bộ không làm mắt xích dự phòng — nó chậm, chỉ dùng khi được chọn làm mô hình chính.
     * Xem [FailoverChatModel]: nhà nào hết hạn mức/sập thì tự nhảy sang nhà kế tiếp.
     *
     * Phòng AI v3.6: RIÊNG chuỗi của mô hình CHÍNH còn nối tiếp MỌI nhà cloud khác đã nối (kể cả
     * chưa được gán vai nào — xem [poolConfigFor]) làm mắt xích dự phòng cuối hàng: nhà chính chết
     * là chuỗi tự lùi xuống các nhà còn lại, người dùng không phải gán vai hay chuyển tay nữa.
     * Đoạn nối thêm xếp các model «khôn» trong bảng [OPENROUTER_FAN_OUT] lên trước (đúng thứ tự
     * bảng), các nhà còn lại giữ thứ tự đã nối. Chuỗi Nhẹ/Nhìn giữ nguyên như cũ (chỉ các cấu hình
     * có vai), và mỗi nhà vẫn chỉ góp mặt một lần nên cặp (nhà, số thứ tự key) không bao giờ trùng.
     */
    private fun failoverChain(primary: ProviderConfig, role: ModelRole): List<ProviderConfig> {
        val out = mutableListOf(primary)
        val seenProviders = mutableSetOf(primary.providerId)
        for (r in listOf(ModelRole.Main, ModelRole.Light, ModelRole.Vision)) {
            val cfg = configFor(r) ?: continue
            if (cfg.kind == ProviderConfig.Kind.Local) continue
            if (cfg.providerId in seenProviders) continue
            // Lọc rác chuỗi CHÍNH (anh chốt 25/12/2026): mắt xích dự phòng chỉ Astra 6.2+ /
            // DeepSeek V4; Groq gpt-oss, Nemotron, Gemma... không được chạy thay model chính.
            if (role == ModelRole.Main && !isEliteMainModel(cfg.model) && !(r == ModelRole.Light && isFastLightModel(cfg.model))) continue // 3.61 nha nhe nhanh chi viec don gian
            if (cfg.kind != ProviderConfig.Kind.ChatGpt && cfg.kind != ProviderConfig.Kind.Xai &&
                apiKey(cfg.id).isNullOrBlank()
            ) continue
            seenProviders += cfg.providerId
            out += cfg
        }
        if (role == ModelRole.Main) {
            val pool = mutableListOf<ProviderConfig>()
            for (p in _providers.value) {
                if (p.id in seenProviders) continue
                if (p.kind == ProviderConfig.Kind.Local) continue
                val cfg = poolConfigFor(p) ?: continue
                if (!isEliteMainModel(cfg.model) && !isFastLightModel(cfg.model)) continue // 3.62 Groq gpt-oss o pool cung vao dua viec don gian
                seenProviders += p.id
                pool += cfg
            }
            // sortedBy ổn định: model trong bảng khôn lên trước theo thứ tự bảng, còn lại giữ thứ tự đã nối.
            pool.sortBy { cfg -> OPENROUTER_FAN_OUT.indexOfFirst { it.first == cfg.model }.let { if (it < 0) Int.MAX_VALUE else it } }
            out += pool
            // 3.63: Groq co key thi PHAI co mat xich gpt-oss trong chuoi viec don gian,
            // ke ca cau hinh da luu cua Groq dang tro model khac (llama...) bi loc elite loai.
            if (out.none { isFastLightModel(it.model) }) {
                for (p in _providers.value) {
                    if (p.id in seenProviders && out.any { it.providerId == p.id }) continue
                    val isGroq = "groq.com" in p.baseUrl.lowercase() || p.name.contains("groq", true)
                    val listedFast = p.models?.firstOrNull { isFastLightModel(it.id) }?.id
                    if (!isGroq && listedFast == null) continue
                    if (providerKeys(p.id).none { it.isNotBlank() }) continue
                    val base = _configs.value.firstOrNull { it.providerId == p.id }
                    val model = listedFast ?: "openai/gpt-oss-120b"
                    out += if (base != null) base.copy(model = model)
                        else ProviderConfig("pool:" + p.id, p.kind, p.baseUrl, model, ModelOptions.baseOf(p), p.name, p.id)
                    break
                }
            }
        }
        return out
    }

    /**
     * Cấu hình hiệu dụng của một nhà cloud đã nối nhưng không giữ vai nào, để chuỗi CHÍNH (v3.6)
     * lấy làm mắt xích dự phòng: có cấu hình đã lưu thì dùng cấu hình đầu của nhà đó; chưa có thì
     * TỔNG HỢP TẠM từ danh sách model nhà đó đã từng liệt kê (model tự chọn theo cùng lệ chọn model
     * mặc định của app — model khôn theo [ProviderPresets] đứng trước), KHÔNG ghi xuống đĩa (cấu hình
     * không vai vốn bị dọn khi nạp lại, xem [prune]; mắt xích chỉ cần tồn tại trong lần dựng chuỗi).
     * Nhà chưa có key (hãng đăng nhập bằng tài khoản: chưa có phiên đăng nhập), hoặc chưa từng liệt
     * kê được model nào, thì không dựng được mắt xích → null.
     */
    private fun poolConfigFor(p: Provider): ProviderConfig? {
        val hasKey = if (p.kind == ProviderConfig.Kind.ChatGpt || p.kind == ProviderConfig.Kind.Xai) {
            !providerKey(p.id).isNullOrBlank()
        } else {
            providerKeys(p.id).any { it.isNotBlank() }
        }
        if (!hasKey) return null
        _configs.value.firstOrNull { it.providerId == p.id }?.let { return it }
        if (p.models.isNullOrEmpty()) return null
        val options = ModelOptions.ofProvider(p, _configs.value)
        val model = ModelOptions.defaultMain(
            options.filter { o -> !ModelOptions.looksNonChat(o) },
            ModelOptions.familyOf(p.baseUrl), ModelOptions.preferredOf(p.baseUrl),
        ) ?: return null
        val caps = options.firstOrNull { it.id == model }?.capabilities ?: ModelOptions.baseOf(p)
        return ProviderConfig("pool:" + p.id, p.kind, p.baseUrl, model, caps, p.name, p.id)
    }

    /**
     * Dựng một mô hình đã bọc计量 từ đúng một cấu hình (thân cũ của [modelFor]).
     * [keyOverride] cho trước thì dùng đúng key đó (mắt xích xoay vòng key, xem [keyLinks]);
     * không cho thì dùng key đầu của nhà như trước nay.
     */
    private fun buildMetered(cfg: ProviderConfig, role: ModelRole, session: ModelSession, keyOverride: String? = null): ChatModel {
        val p = provider(cfg.providerId)
        val source = UsageSource(cfg.providerId, p?.name ?: cfg.name, cfg.model, UsagePurpose.of(role))
        val listed = listedOf(cfg)
        val settings = p?.contextSettings?.get(cfg.model)
        val configured = if (settings == null) cfg else cfg.copy(capabilities = cfg.capabilities.copy(
            contextTokens = settings.windowTokens ?: cfg.capabilities.contextTokens,
            compactionTriggerTokens = settings.triggerTokens,
        ))
        return modelFactory(configured, keyOverride ?: apiKey(cfg.id), listed?.endpoint, ClientSetup(
            headers(p?.sessionHeader, session, cfg.baseUrl),
            // LUÔN max cho TỪNG mắt xích (kể cả nhà/key dự phòng trong chuỗi xoay): mức cao nhất
            // chính model của mắt xích đó nhận, không hạ theo mức đã lưu (anh chốt 23/12/2026).
            reasoningEffort = ReasoningOptions.forcedMax(cfg, listed, _roles.value.reasoningEffort(role)),
            thinkingTypes = listed?.thinkingTypes, readTimeoutSeconds = settings?.readTimeoutSeconds,
        )).metered(source, usage, ::checkDailyBudget)
    }

    /** 每次实际请求前重查配置和账本；达到预算时不发请求，也不记一笔虚假调用。 */
    private fun checkDailyBudget(source: UsageSource) {
        val p = provider(source.providerId) ?: return
        val limit = p.dailyTokenBudget ?: return
        val used = dailyUsage(source.providerId)
        if (used * 100 >= limit * 80) maybeRequestEliteReplenishment("${p.name} đã dùng $used/$limit token ngày", force = used >= limit)
        if (used >= limit) throw ModelError.DailyBudgetExceeded(p.name, limit, used)
    }

    /**
     * 「测试并保存」的试调用:还没存下的服务商,按真实任务同一条路([modelFactory]、同样的请求头)建出 [model],
     * 带一个无参数的工具([PROBE_TOOL])、请它调用;回复限得很短(协议允许的话,见 [buildModel])。
     * 回了工具调用为 [ProbeResult.ToolCalled],只回了话为 [ProbeResult.NoToolCall],请求失败带着服务端的报错原样返回。
     * 不计量:这几个 token 不属于任何用途。会话号用新的,不属于任何对话。超时由调用方管。
     */
    suspend fun probe(
        kind: ProviderConfig.Kind, baseUrl: String, apiKey: String?, sessionHeader: String?,
        model: String, endpoint: ModelEndpoint?, caps: Capabilities,
    ): ProbeResult {
        val cfg = ProviderConfig(PROBE_ID, kind, baseUrl, model, caps.copy(toolCalls = true))
        val m = modelFactory(cfg, apiKey, endpoint, ClientSetup(headers(sessionHeader, ModelSession.fresh(), baseUrl), PROBE_MAX_TOKENS))
        return try {
            val reply = m.complete(PROBE_SYSTEM, listOf(Message(Role.User, listOf(Part.Text(PROBE_TEXT)), Author.Mika)), listOf(PROBE_TOOL))
            if (reply.parts.any { it is Part.ToolCall }) ProbeResult.ToolCalled else ProbeResult.NoToolCall
        } catch (e: ModelError) {
            ProbeResult.Failed(e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ProbeResult.Failed(ModelError.BadResponse(e.message.orEmpty(), e))
        }
    }

    private fun headers(sessionHeader: String?, session: ModelSession, baseUrl: String? = null) =
        ClientHeaders.of(userAgent, sessionHeader, session, baseUrl)

    /** 不属于任何对话的请求(如语音转写)给这家带的头:客户端标识,声明了会话头的用新的会话号。 */
    fun clientHeaders(p: Provider): Map<String, String> = headers(p.sessionHeader, ModelSession.fresh(), p.baseUrl)

    /** 服务商最近一次列出的这个模型(单独指定的接口、写明的思考方式等);每次建模型时现查,重新列过就用新的。 */
    private fun listedOf(cfg: ProviderConfig): ListedModel? =
        provider(cfg.providerId)?.models?.firstOrNull { it.id == cfg.model }

    /** 列出这个服务商的可用模型(见 [ModelCatalog]);不属于任何对话,声明了会话头的用新的会话号。 */
    suspend fun listModels(kind: ProviderConfig.Kind, baseUrl: String, apiKey: String?, sessionHeader: String? = null): ModelListResult =
        modelLister(kind, baseUrl, apiKey, headers(sessionHeader, ModelSession.fresh(), baseUrl))

    /** 重新列一个已连接服务商的模型:用存着的 Key;订阅登录用访问令牌(快过期先换新的)。 */
    suspend fun listModels(p: Provider): ModelListResult {
        if (p.kind != ProviderConfig.Kind.ChatGpt && p.kind != ProviderConfig.Kind.Xai) {
            return listModels(p.kind, p.baseUrl, providerKey(p.id), p.sessionHeader)
        }
        val token = try {
            if (p.kind == ProviderConfig.Kind.ChatGpt) tokensFor(p.id).get(fresh = false) else accountTokensFor(p.id).get(fresh = false)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: ModelError.SignInExpired) {
            return ModelListResult.Failed(ListFailure.Auth)
        } catch (e: ModelError) {
            return ModelListResult.Failed(if (e is ModelError.Network || e is ModelError.Proxy) ListFailure.of(e) else ListFailure.Server)
        }
        val base = provider(p.id)?.baseUrl ?: p.baseUrl
        return listModels(p.kind, base, token, p.sessionHeader)
    }

    // ---------- ChatGPT 登录 ----------

    /** ChatGPT 服务商的登录(和 API Key 存在同一处、同样加密);没有或解不开为 null。 */
    fun chatGptSession(providerId: String): ChatGptSession? = ChatGptSession.fromJson(providerKey(providerId))

    /** 已连接的 ChatGPT 服务商(只有一家)。 */
    fun chatGptProvider(): Provider? = _providers.value.firstOrNull { it.kind == ProviderConfig.Kind.ChatGpt }

    /** 登录成功:存下登录和列出的模型;已有 ChatGPT 服务商就更新那一家。 */
    @Synchronized
    fun connectChatGpt(session: ChatGptSession, models: List<ListedModel>): Provider =
        connect(CHATGPT_NAME, ProviderConfig.Kind.ChatGpt, ChatGptAuth.API_BASE, session.toJson(), models)

    /**
     * 退出登录:先在服务端注销刷新令牌(确认不了也照样清),再清掉本机的令牌;注册(client_id)和账号留着,再登录时沿用。
     * 返回服务端是否确认了注销。服务商和它的模型、用途都不动。
     */
    suspend fun signOutChatGpt(providerId: String): Boolean {
        val s = chatGptSession(providerId) ?: return true
        val revoked = s.refreshToken.isEmpty() || chatGptAuth.revoke(s.clientId, s.refreshToken)
        saveChatGptSession(providerId, s.signedOut())
        return revoked
    }

    /**
     * 这台设备在 ChatGPT 那边的本机标识和注册到的 client_id。标识第一次用时生成,之后一直不变;client_id 注册后记下,
     * 退出登录后留着(再登录沿用,不重复注册),删掉 ChatGPT 服务商时忘掉。两者都不是密钥,明文存。
     */
    @Synchronized
    fun chatGptRegistration(): Pair<String, String?> {
        val saved = runCatching { json.parseToJsonElement(chatGptHostFile.readText()).jsonObject }.getOrNull()
        val host = saved?.get("hostId")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        val client = saved?.get("clientId")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        if (host != null) return host to client
        val fresh = ChatGptAuth.newHostId()
        writeAtomically(chatGptHostFile, buildJsonObject { put("hostId", fresh) }.toString())
        return fresh to null
    }

    /** 记下注册到的 client_id(换令牌前就记,换失败了下次也不用重新注册)。 */
    @Synchronized
    fun rememberChatGptClient(clientId: String) {
        val host = chatGptRegistration().first
        writeAtomically(chatGptHostFile, buildJsonObject { put("hostId", host); put("clientId", clientId) }.toString())
    }

    @Synchronized
    private fun saveChatGptSession(providerId: String, session: ChatGptSession) {
        if (provider(providerId) != null) setKey(providerId, session.toJson())
    }

    private fun tokensFor(providerId: String): ChatGptTokens = synchronized(chatGptTokens) {
        chatGptTokens.getOrPut(providerId) {
            ChatGptTokens(chatGptAuth, { chatGptSession(providerId) }, { saveChatGptSession(providerId, it) })
        }
    }

    // ---------- xAI 账号登录 ----------

    /** 订阅账号的登录(和 API Key 存在同一处、同样加密);没有或解不开为 null。 */
    fun accountSession(providerId: String): AccountSession? = AccountSession.fromJson(providerKey(providerId))

    fun xaiProvider(): Provider? = _providers.value.firstOrNull { it.kind == ProviderConfig.Kind.Xai }

    /**
     * 登录成功:存下登录和列出的模型。同一家账号登录只有一个服务商,再登录就更新它。
     */
    @Synchronized
    fun connectAccount(session: AccountSession, models: List<ListedModel>): Provider {
        val (name, kind, base) = when (session.provider) {
            XaiAuth.PROVIDER -> Triple(XAI_NAME, ProviderConfig.Kind.Xai, XaiAuth.API_BASE)
            else -> throw IllegalArgumentException("unknown account provider")
        }
        val existing = _providers.value.firstOrNull { it.kind == kind }
        if (existing == null) return connect(name, kind, base, session.toJson(), models)
        val p = existing.copy(name = name, baseUrl = base, models = models)
        _providers.value = _providers.value.map { if (it.id == p.id) p else it }
        _configs.value = _configs.value.map { if (it.providerId == p.id) it.copy(baseUrl = base, name = name) else it }
        setKey(p.id, session.toJson())
        writeConfig()
        return p
    }

    /** 退出登录:只清这台手机上的令牌。xAI 账号里的授权要到 xAI 的设置里自己断开。 */
    @Synchronized
    fun signOutAccount(providerId: String) {
        val s = accountSession(providerId) ?: return
        saveAccount(providerId, s.signedOut())
    }

    @Synchronized
    private fun saveAccount(providerId: String, session: AccountSession) {
        if (provider(providerId) == null) return
        setKey(providerId, session.toJson())
        val base = session.apiBase
        if (base.isNotBlank() && provider(providerId)?.baseUrl != base) {
            _providers.value = _providers.value.map { if (it.id == providerId) it.copy(baseUrl = base) else it }
            _configs.value = _configs.value.map { if (it.providerId == providerId) it.copy(baseUrl = base) else it }
            writeConfig()
        }
    }

    // ---------- 用 OpenRouter 账号登录 ----------

    /** 用 OpenRouter 账号授权连上的那一家;没有为 null。 */
    fun openRouterAccount(): Provider? = _providers.value.firstOrNull { it.signIn == OPENROUTER_SIGN_IN }

    /**
     * 授权换到了 Key:按 OpenRouter 预设存成一家普通的 OpenAI 兼容服务商(Key 照常加密),标上是授权来的。
     * 已经有授权来的那一家就更新它;用户自己填 Key 的 OpenRouter 不动,两家并存。
     */
    @Synchronized
    fun connectOpenRouter(apiKey: String, models: List<ListedModel>): Provider =
        connect(OPENROUTER_NAME, ProviderConfig.Kind.OpenAiCompat, OpenRouterAuth.API_BASE, apiKey, models, signIn = OPENROUTER_SIGN_IN)

    /** 退出 OpenRouter 登录:删掉这台手机上的 Key;服务商、模型和用途留着。OpenRouter 那边的 Key 要用户到 Keys 页面删。 */
    @Synchronized
    fun signOutOpenRouter(providerId: String) {
        if (provider(providerId)?.signIn == OPENROUTER_SIGN_IN && providerId in keys) setKey(providerId, "")
    }

    /**
     * Trải một key OpenRouter ra các mục model «khôn» (Phòng AI v3.6): người dùng chỉ dán key MỘT lần,
     * app tự tạo các mục anh em — mỗi mục là một nhà cung cấp riêng mang CÙNG key đó, ghim đúng một
     * model trong bảng [OPENROUTER_FAN_OUT] (danh sách model đã nhớ của mục chỉ gồm model đó, nên
     * [poolConfigFor] luôn dựng đúng model đó cho mục). Nhờ vậy chuỗi chính tự có Nemotron → Gemma
     * để lùi xuống, người dùng không phải thêm tay từng mục model như trước nữa.
     * Model nào không có trong danh sách vừa liệt kê bằng chính key này thì bỏ qua; model đã có mục
     * mang đúng key này (mục anh em đúng tên, hoặc một cấu hình đã lưu của bất kỳ mục nào mang key)
     * thì không tạo trùng — dán lại cùng key là vô hại.
     * Thêm nữa: nhà gốc đang giữ vai CHÍNH bằng một model ngoài bảng khôn (model tí hon do app tự
     * chọn hồi trước) thì vai chính được trỏ lại sang model khôn đầu bảng nếu model đó có trong danh
     * sách — thứ tự phục vụ thành khôn-trước như người dùng chốt, kể cả với mục đã tạo từ trước.
     * Trả về số mục anh em đã tạo mới.
     */
    @Synchronized
    fun fanOutOpenRouter(apiKey: String, listed: List<ListedModel>): Int {
        val key = apiKey.trim()
        if (key.isEmpty()) return 0
        val base = ProviderConnection.normalizeUrl(OPENROUTER_BASE_URL)
        val holder = _providers.value.firstOrNull {
            it.signIn == null && ProviderConnection.normalizeUrl(it.baseUrl) == base && key in providerKeys(it.id)
        } ?: return 0
        val fanModels = OPENROUTER_FAN_OUT.map { it.first }
        val top = OPENROUTER_FAN_OUT.first().first
        val mainCfg = configFor(ModelRole.Main)?.takeIf { it.providerId == holder.id }
        if (mainCfg != null && mainCfg.model !in fanModels && listed.any { it.id == top }) {
            val caps = ModelOptions.ofProvider(holder, _configs.value).firstOrNull { it.id == top }?.capabilities
                ?: ModelOptions.baseOf(holder)
            use(ModelRole.Main, holder.id, top, caps)
        }
        var created = 0
        for ((model, siblingName) in OPENROUTER_FAN_OUT) {
            val lm = listed.firstOrNull { it.id == model } ?: continue
            if (fanOutCovered(key, base, model, siblingName)) continue
            connect(siblingName, ProviderConfig.Kind.OpenAiCompat, OPENROUTER_BASE_URL, key, listOf(lm))
            created++
        }
        return created
    }

    /** Model [model] của bảng trải OpenRouter đã có mục nào mang đúng [key] này chưa: mục anh em đúng tên [siblingName], hoặc một cấu hình đã lưu ứng với model đó của bất kỳ mục nào mang key. */
    private fun fanOutCovered(key: String, base: String, model: String, siblingName: String): Boolean =
        _providers.value.any { p ->
            p.signIn == null && ProviderConnection.normalizeUrl(p.baseUrl) == base && key in providerKeys(p.id) &&
                (p.name == siblingName || _configs.value.any { it.providerId == p.id && it.model == model })
        }

    /**
     * 刷新换到的令牌写回去,前提是这期间存着的登录没变:换令牌要等网络,用户可能已经退出或重新登录,
     * 那样旧的刷新结果不能盖掉(否则退出了又被悄悄登录回来,或新登录被旧令牌顶掉)。
     */
    @Synchronized
    private fun saveRefreshed(providerId: String, before: AccountSession, after: AccountSession) {
        val now = accountSession(providerId) ?: return
        if (now.refreshToken != before.refreshToken || now.accessToken != before.accessToken) return
        saveAccount(providerId, after)
    }

    private fun accountTokensFor(providerId: String): AccountTokens = synchronized(accountTokens) {
        accountTokens.getOrPut(providerId) {
            AccountTokens(
                account = XAI_ACCOUNT,
                refresh = { session ->
                    when (session.provider) {
                        XaiAuth.PROVIDER -> xaiAuth.refresh(session)
                        else -> OauthTokenResult.Rejected("unknown", terminal = true)
                    }
                },
                load = { accountSession(providerId) },
                save = { before, after -> saveRefreshed(providerId, before, after) },
            )
        }
    }

    /** 模型单独指定了接口的,按它的协议选适配器、用它的地址;否则按配置的接口类型和地址。Key 都用服务商的。 */
    /**
     * 请求头四种协议一样带。回复上限([ClientSetup.maxOutputTokens])只给 Messages(本来就必填)和 generateContent;
     * Chat Completions 不给(有的模型只认 `max_tokens`、有的只认 `max_completion_tokens`,给错了整个请求被拒,
     * 连接测试就会误报),Responses 也不给(ChatGPT 套餐那条路不收 `max_output_tokens`)。
     * 读超时([ClientSetup.readTimeoutSeconds])配置了的按它派生 client(共享连接池与代理),慢速本地推理可调大(#295);
     * 没配置用全局默认(120 秒)。派生只在建模型时发生一次,不影响别的模型。
     */
    private fun buildModel(cfg: ProviderConfig, apiKey: String?, endpoint: ModelEndpoint?, setup: ClientSetup): ChatModel {
        val (kind, adapterBase) = adapterFor(cfg, endpoint)
        // 订阅登录用服务商当前的地址(登录时可能换过),配置里存的是添加时的
        val baseUrl = if (cfg.kind == ProviderConfig.Kind.Xai) {
            provider(cfg.providerId)?.baseUrl?.takeIf { it.isNotBlank() } ?: adapterBase
        } else adapterBase
        val defaultHttp = http
        val http = setup.readTimeoutSeconds
            ?.takeIf { it in MODEL_READ_TIMEOUT_SECONDS }
            ?.let { seconds -> defaultHttp.newBuilder().readTimeout(seconds.toLong(), TimeUnit.SECONDS).build() }
            ?: defaultHttp
        return when (kind) {
            ProviderConfig.Kind.Local -> LocalLlamaModel(
                appContext ?: error("ProviderStore thiếu appContext: không xây được mô hình AI nội bộ"),
                cfg.model,
            )
            ProviderConfig.Kind.OpenAiCompat ->
                OpenAiCompatModel(baseUrl, apiKey, cfg.model, cfg.capabilities, http, endpoint?.reasoningField, setup.headers,
                    reasoningEffort = setup.reasoningEffort)
            ProviderConfig.Kind.Anthropic -> AnthropicModel(
                baseUrl, apiKey.orEmpty(), cfg.model, cfg.capabilities, http,
                maxTokens = setup.maxOutputTokens,
                headers = setup.headers, reasoningEffort = setup.reasoningEffort, thinkingTypes = setup.thinkingTypes,
            )
            ProviderConfig.Kind.Gemini ->
                GeminiModel(baseUrl, apiKey.orEmpty(), cfg.model, cfg.capabilities, http, setup.headers, setup.maxOutputTokens,
                    reasoningEffort = setup.reasoningEffort)
            ProviderConfig.Kind.OpenAiResponses ->
                ResponsesModel(baseUrl, BearerToken.fixed(apiKey), cfg.model, cfg.capabilities, http, headers = setup.headers,
                    reasoningEffort = setup.reasoningEffort)
            ProviderConfig.Kind.ChatGpt ->
                ResponsesModel(baseUrl, tokensFor(cfg.providerId), cfg.model, cfg.capabilities, http, chatGptPlan = true, headers = setup.headers,
                    reasoningEffort = setup.reasoningEffort)
            ProviderConfig.Kind.Xai ->
                ResponsesModel(baseUrl, accountTokensFor(cfg.providerId), cfg.model, cfg.capabilities, http, headers = setup.headers,
                    reasoningEffort = setup.reasoningEffort, accountLogin = XAI_ACCOUNT)
        }
    }

    private fun findOrAddProvider(name: String, kind: ProviderConfig.Kind, baseUrl: String, signIn: String? = null): Provider {
        val key = ProviderConnection.keyOf(kind, baseUrl, name)
        _providers.value.firstOrNull { it.key == key && it.signIn == signIn }?.let { return it }
        val p = Provider(newId(), name.trim(), kind, baseUrl.trim(), signIn = signIn)
        _providers.value = _providers.value + p
        return p
    }

    /** 换成一把 Key(替换整列);空串表示把这一家的 Key 全清掉。「再加一把」走 [appendProviderKey]。 */
    private fun setKey(providerId: String, apiKey: String) {
        // Thay toàn bộ key = các key cũ không còn nữa: trạng thái đã ghi của chúng cũng xoá,
        // kẻo chip «Hết lượt»/«Lỗi xác thực» của key cũ dính sang key mới. (Thêm key đi đường setKeys, không qua đây.)
        if (providerId in _keyStatuses.value) {
            _keyStatuses.value = _keyStatuses.value - providerId
            saveKeyStatuses()
        }
        setKeys(providerId, if (apiKey.isEmpty()) emptyList() else listOf(apiKey))
    }

    private fun setKeys(providerId: String, plainKeys: List<String>) {
        keys = if (plainKeys.isEmpty()) keys - providerId
            else keys + (providerId to plainKeys.map { encode(cipher.encrypt(it.toByteArray())) })
        writeAtomically(keyFile, keysJson())
        val revisions = _providerKeyRevisions.value
        _providerKeyRevisions.value = revisions + (providerId to ((revisions[providerId] ?: 0L) + 1))
    }

    /** 删掉没有用途在用的模型配置。Key 存在服务商上,不受影响。 */
    private fun prune() {
        val used = _roles.value.referenced
        _configs.value = _configs.value.filter { it.id in used }
    }

    /** Mô hình chính đang trỏ vào AI nội bộ nhưng file mô hình không còn trên máy
     * (ví dụ gỡ app cài lại làm mất dữ liệu): bỏ gán vai chính để lần gắn key nhà
     * cung cấp tiếp theo tự nhận làm mô hình chính, thay vì chết ngay ở câu đầu. */
    private fun repairPhantomLocalMain() {
        val ctx = appContext ?: return
        val mainId = _roles.value.main ?: return
        val cfg = _configs.value.firstOrNull { it.id == mainId } ?: return
        if (cfg.kind != ProviderConfig.Kind.Local) return
        if (java.io.File(LocalModelStore.modelsDir(ctx), cfg.model).isFile) return
        _roles.value = _roles.value.copy(main = null)
        prune()
    }

    /** Cài mới tinh (chưa có nhà cung cấp nào): chỉ tạo sẵn mục AI nội bộ để màn hình
     * tải mô hình offline dùng; KHÔNG gán sẵn mô hình chính vào file chưa tải — làm vậy
     * app chết ngay từ câu đầu và chặn luôn cơ chế tự nhận mô hình chính khi gắn key. */
    private fun seedLocalDefault() {
        findOrAddProvider(LOCAL_PROVIDER_NAME, ProviderConfig.Kind.Local, "")
        writeConfig()
    }

    private fun load() {
        if (configFile.isFile) runCatching {
            val root = json.parseToJsonElement(configFile.readText()).jsonObject
            _providers.value = root["services"]?.jsonArray?.mapNotNull { runCatching { providerOf(it.jsonObject) }.getOrNull() }.orEmpty()
            _configs.value = root["providers"]?.jsonArray?.mapNotNull { runCatching { configOf(it.jsonObject) }.getOrNull() }.orEmpty()
            val uses = root["uses"]?.jsonObject
            _roles.value = if (uses != null) choicesOf(uses) else migrateRoles(root["roles"]?.jsonObject)
        }
        if (keyFile.isFile) runCatching {
            // 兼容两种写法:旧版每家一把 Key 写成单个字符串;多 Key 写成数组(见 keysJson)
            keys = json.parseToJsonElement(keyFile.readText()).jsonObject.mapValues { (_, v) ->
                if (v is JsonArray) v.map { it.jsonPrimitive.content } else listOf(v.jsonPrimitive.content)
            }
        }
        migrate()
        repairStaleContextDefaults()
        // 指向不存在的配置的选择退回默认,没人用的配置删掉;和文件里的不一样(含刚迁移的用途)才写回
        _roles.value = _roles.value.keepOnly(_configs.value.map { it.id }.toSet())
        repairUnavailableReasoningEfforts()
        prune()
        repairPhantomLocalMain()
        if (_providers.value.isEmpty() && _configs.value.isEmpty()) seedLocalDefault()
        if (configFile.isFile) {
            val text = configJson()
            if (runCatching { configFile.readText() }.getOrNull() != text) writeAtomically(configFile, text)
        }
    }

    /**
     * 旧版本的 `roles` 只记显式指定的配置 id,没指定的按默认规则分配:主模型取第一个配置,看图在主模型能看图时由它兼任,
     * 轻量跟随主模型。这里把那时实际生效的分配写明成 [RoleChoices],之后不再有隐含的规则。
     */
    private fun migrateRoles(old: JsonObject?): RoleChoices {
        val ids = _configs.value.map { it.id }.toSet()
        fun explicit(role: ModelRole) = old?.get(role.name)?.jsonPrimitive?.content?.takeIf { it in ids }
        val main = explicit(ModelRole.Main) ?: _configs.value.firstOrNull()?.id
        val mainSees = _configs.value.firstOrNull { it.id == main }?.capabilities?.vision == true
        return RoleChoices(
            main = main,
            vision = explicit(ModelRole.Vision)?.let(RoleChoice::Model) ?: if (mainSees) RoleChoice.SameAsMain else RoleChoice.Off,
            light = explicit(ModelRole.Light)?.let(RoleChoice::Model) ?: RoleChoice.SameAsMain,
        )
    }

    /**
     * 把没有归属的模型配置(旧版本的文件)归到服务商下:按 [ProviderConnection.keyOf] 分组,每组一个服务商,
     * Key 取组里任一条按配置 id 存的(密文原样搬过去)。先写含新旧两份的 Key 文件,再写配置,最后清掉不属于任何服务商的 Key;
     * 中途断掉的话,下次读入时没归属的配置还在,会重做。都归好了就只清理残留的 Key。
     */
    private fun migrate() {
        val known = _providers.value.map { it.id }.toSet()
        val orphans = _configs.value.filter { it.providerId !in known }
        if (orphans.isNotEmpty()) {
            val attachedTo = mutableMapOf<String, Provider>()
            orphans.groupBy { ProviderConnection.keyOf(it.kind, it.baseUrl, ProviderConnection.displayName(it)) }.values.forEach { group ->
                val first = group.first()
                val p = findOrAddProvider(ProviderConnection.displayName(first), first.kind, first.baseUrl)
                group.forEach { attachedTo[it.id] = p }
                if (p.id !in keys) group.firstNotNullOfOrNull { keys[it.id] }?.let { keys = keys + (p.id to it) }
            }
            writeAtomically(keyFile, keysJson())
            _configs.value = _configs.value.map { c ->
                attachedTo[c.id]?.let { p -> c.copy(providerId = p.id, kind = p.kind, baseUrl = p.baseUrl, name = p.name) } ?: c
            }
            writeConfig()
        }
        val ids = _providers.value.map { it.id }.toSet()
        if (keys.keys.any { it !in ids }) {
            keys = keys.filterKeys { it in ids }
            writeAtomically(keyFile, keysJson())
        }
    }

    /**
     * 模型目录或客户端认识的档位变化后,旧选择不能继续原样发给服务端:能确定当前选项时,失效项退回默认;
     * 没有档位元数据、协议本就不提供这项设置的旧配置不动,避免把仍可由服务端处理的值误删。
     */
    private fun repairUnavailableReasoningEfforts() {
        val repaired = _roles.value.reasoningEfforts.mapNotNull { (role, effort) ->
            val cfg = configFor(role) ?: return@mapNotNull null
            val listed = provider(cfg.providerId)?.models?.firstOrNull { it.id == cfg.model }
            val options = ReasoningOptions.of(cfg, listed)
            if (options == null || effort in options.levels) role to effort else null
        }.toMap()
        _roles.value = _roles.value.copy(reasoningEfforts = repaired)
    }

    /**
     * 预设的默认上下文更新后,把当年按旧默认存下的配置跟上去:仅当存着的正是旧默认、这家预设现在的默认已经不同、
     * 用户没给这个模型单独写过窗口时才改;用户改过的任何值一律不动。只在 [load] 读入后跑一次,
     * 改动随读入后的统一写回落盘。窗口按旧值 64k 时,压缩会频繁改写请求前缀,服务商的前缀缓存整段失效(见 [ProviderPresets])。
     */
    private fun repairStaleContextDefaults() {
        val fixed = _configs.value.mapNotNull { c ->
            val now = ProviderPresets.forBaseUrl(c.baseUrl)?.capabilities?.contextTokens
                ?.takeIf { it != LEGACY_DEFAULT_CONTEXT_TOKENS }
            if (now != null && c.capabilities.contextTokens == LEGACY_DEFAULT_CONTEXT_TOKENS &&
                provider(c.providerId)?.contextSettings?.get(c.model)?.windowTokens == null
            ) c.id to now else null
        }.toMap()
        if (fixed.isEmpty()) return
        _configs.value = _configs.value.map { c ->
            fixed[c.id]?.let { window -> c.copy(capabilities = c.capabilities.copy(contextTokens = window)) } ?: c
        }
    }

    private fun providerOf(o: JsonObject) = Provider(
        id = o.str("id"),
        name = o.str("name"),
        kind = ProviderConfig.Kind.valueOf(o.str("kind")),
        baseUrl = o.str("baseUrl"),
        // 旧版本存下的没有这一项:按地址对得上的预设补上(读入后写回文件时记进去)
        sessionHeader = o["sessionHeader"]?.jsonPrimitive?.content ?: ProviderPresets.forBaseUrl(o.str("baseUrl"))?.sessionHeader,
        signIn = o["signIn"]?.jsonPrimitive?.content,
        dailyTokenBudget = o.positiveLong("dailyTokenBudget")?.takeIf(TokenBudgetLimits::valid),
        verifiedModels = o["verifiedModels"]?.jsonArray?.map { it.jsonPrimitive.content }?.toSet().orEmpty(),
        contextSettings = (o["contextSettings"] as? JsonObject).orEmpty().mapNotNull { (model, raw) ->
            val entry = raw as? JsonObject ?: return@mapNotNull null
            val settings = ModelContextSettings(entry.positiveInt("windowTokens"), entry.positiveInt("triggerTokens"),
                entry.positiveInt("readTimeoutSeconds")?.takeIf { it in MODEL_READ_TIMEOUT_SECONDS })
            if (settings == ModelContextSettings()) null else model to settings
        }.toMap(),
        visionOverrides = (o["visionOverrides"] as? JsonObject).orEmpty().mapNotNull { (model, raw) ->
            (raw as? JsonPrimitive)?.booleanOrNull?.let { model to it }
        }.toMap(),
        typedModels = o["typedModels"]?.jsonArray?.map { it.jsonPrimitive.content }?.toSet().orEmpty(),
        // 旧版本存下的没有这一项:那时每一家都走过「测试并保存」,按测过算
        savedUntested = o["untested"]?.jsonPrimitive?.booleanOrNull ?: false,
        models = o["models"]?.jsonArray?.map { e ->
            val m = e.jsonObject
            ListedModel(
                id = m.str("id"),
                displayName = m["displayName"]?.jsonPrimitive?.content.orEmpty(),
                toolCalls = m["toolCalls"]?.jsonPrimitive?.booleanOrNull,
                vision = m["vision"]?.jsonPrimitive?.booleanOrNull,
                contextTokens = m["contextTokens"]?.jsonPrimitive?.intOrNull,
                reasoning = m["reasoning"]?.jsonPrimitive?.booleanOrNull,
                reasoningEfforts = m["reasoningEfforts"]?.jsonArray?.map { it.jsonPrimitive.content },
                thinkingTypes = m["thinkingTypes"]?.jsonArray?.map { it.jsonPrimitive.content },
                chat = m["chat"]?.jsonPrimitive?.booleanOrNull,
                endpoint = (m["api"] as? JsonObject)?.let { a ->
                    ModelProtocol.of(a["protocol"]?.jsonPrimitive?.content)?.let { protocol ->
                        ModelEndpoint(protocol, a.str("baseUrl"), a["reasoningField"]?.jsonPrimitive?.content)
                    }
                },
                unsupportedApis = m["unsupportedApis"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty(),
                protocols = m["protocols"]?.jsonArray?.mapNotNull { ModelProtocol.of(it.jsonPrimitive.content) }?.takeIf { it.isNotEmpty() },
            )
        },
    )

    private fun configOf(o: JsonObject) = ProviderConfig(
        id = o.str("id"),
        kind = ProviderConfig.Kind.valueOf(o.str("kind")),
        baseUrl = o.str("baseUrl"),
        model = o.str("model"),
        capabilities = Capabilities(
            toolCalls = o["toolCalls"]!!.jsonPrimitive.boolean,
            vision = o["vision"]!!.jsonPrimitive.boolean,
            contextTokens = o["contextTokens"]!!.jsonPrimitive.int,
            reasoning = o["reasoning"]!!.jsonPrimitive.boolean,
            groundingVerified = o["groundingVerified"]?.jsonPrimitive?.boolean ?: false,
            promptCaching = PromptCaching.of(o["promptCaching"]?.jsonPrimitive?.content),
        ),
        name = o["name"]?.jsonPrimitive?.content.orEmpty(),
        providerId = o["providerId"]?.jsonPrimitive?.content.orEmpty(),
    )

    /** `uses` 里的一个用途:`{"use":"model","config":id}`、`{"use":"main"}` 或 `{"use":"none"}`;认不出的按默认。 */
    private fun choicesOf(o: JsonObject): RoleChoices {
        fun choice(role: ModelRole): RoleChoice? {
            val c = runCatching { o[role.name]?.jsonObject }.getOrNull() ?: return null
            return when (c["use"]?.jsonPrimitive?.content) {
                USE_MODEL -> c["config"]?.jsonPrimitive?.content?.let(RoleChoice::Model)
                USE_MAIN -> RoleChoice.SameAsMain
                USE_NONE -> RoleChoice.Off
                else -> null
            }
        }
        var r = RoleChoices()
        ModelRole.entries.forEach { role -> choice(role)?.let { c -> r.with(role, c)?.let { r = it } } }
        return r.copy(reasoningEfforts = ModelRole.entries.mapNotNull { role ->
            val effort = runCatching { o[role.name]?.jsonObject?.get("reasoningEffort")?.jsonPrimitive?.content }.getOrNull()
            if (r[role] is RoleChoice.Model && !effort.isNullOrBlank()) role to effort else null
        }.toMap())
    }

    private fun JsonObject.str(k: String) = this[k]!!.jsonPrimitive.content
    private fun JsonObject.positiveInt(k: String) = (this[k] as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 }
    private fun JsonObject.positiveLong(k: String) = (this[k] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 }

    private fun writeConfig() = writeAtomically(configFile, configJson())

    private fun configJson(providers: List<Provider> = _providers.value): String {
        val root = buildJsonObject {
            putJsonArray("services") {
                providers.forEach { p ->
                    addJsonObject {
                        put("id", p.id); put("name", p.name); put("kind", p.kind.name); put("baseUrl", p.baseUrl)
                        p.sessionHeader?.let { put("sessionHeader", it) }
                        p.signIn?.let { put("signIn", it) }
                        p.dailyTokenBudget?.let { put("dailyTokenBudget", it) }
                        if (p.savedUntested) put("untested", true)
                        if (p.verifiedModels.isNotEmpty()) putJsonArray("verifiedModels") { p.verifiedModels.forEach { add(it) } }
                        if (p.contextSettings.isNotEmpty()) putJsonObject("contextSettings") {
                            for ((model, settings) in p.contextSettings) putJsonObject(model) {
                                settings.windowTokens?.let { put("windowTokens", it) }
                                settings.triggerTokens?.let { put("triggerTokens", it) }
                                settings.readTimeoutSeconds?.let { put("readTimeoutSeconds", it) }
                            }
                        }
                        if (p.visionOverrides.isNotEmpty()) putJsonObject("visionOverrides") {
                            for ((model, sees) in p.visionOverrides) put(model, sees)
                        }
                        if (p.typedModels.isNotEmpty()) putJsonArray("typedModels") { p.typedModels.forEach { add(it) } }
                        p.models?.let { models ->
                            putJsonArray("models") {
                                models.forEach { m ->
                                    addJsonObject {
                                        put("id", m.id)
                                        if (m.displayName.isNotEmpty()) put("displayName", m.displayName)
                                        m.toolCalls?.let { put("toolCalls", it) }
                                        m.vision?.let { put("vision", it) }
                                        m.contextTokens?.let { put("contextTokens", it) }
                                        m.reasoning?.let { put("reasoning", it) }
                                        m.reasoningEfforts?.let { levels -> putJsonArray("reasoningEfforts") { levels.forEach { add(it) } } }
                                        m.thinkingTypes?.let { types -> putJsonArray("thinkingTypes") { types.forEach { add(it) } } }
                                        m.chat?.let { put("chat", it) }
                                        m.endpoint?.let { e ->
                                            putJsonObject("api") {
                                                put("protocol", e.protocol.wire); put("baseUrl", e.baseUrl)
                                                e.reasoningField?.let { put("reasoningField", it) }
                                            }
                                        }
                                        if (m.unsupportedApis.isNotEmpty()) putJsonArray("unsupportedApis") { m.unsupportedApis.forEach { add(it) } }
                                        m.protocols?.takeIf { it.isNotEmpty() }?.let { ps -> putJsonArray("protocols") { ps.forEach { add(it.wire) } } }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            putJsonArray("providers") {
                _configs.value.forEach { c ->
                    addJsonObject {
                        put("id", c.id); put("providerId", c.providerId); put("name", c.name); put("kind", c.kind.name)
                        put("baseUrl", c.baseUrl); put("model", c.model)
                        put("toolCalls", c.capabilities.toolCalls); put("vision", c.capabilities.vision)
                        put("contextTokens", c.capabilities.contextTokens); put("reasoning", c.capabilities.reasoning)
                        put("groundingVerified", c.capabilities.groundingVerified)
                        put("promptCaching", c.capabilities.promptCaching.wire)
                    }
                }
            }
            putJsonObject("uses") {
                ModelRole.entries.forEach { role ->
                    when (val c = _roles.value[role]) {
                        is RoleChoice.Model -> putJsonObject(role.name) {
                            put("use", USE_MODEL); put("config", c.configId)
                            _roles.value.reasoningEfforts[role]?.let { put("reasoningEffort", it) }
                        }
                        RoleChoice.SameAsMain -> putJsonObject(role.name) { put("use", USE_MAIN) }
                        RoleChoice.Off -> putJsonObject(role.name) { put("use", USE_NONE) }
                        null -> Unit
                    }
                }
            }
        }
        return root.toString()
    }

    /** 一把 Key 写成单个字符串(和旧版本完全一致);多把写成数组,读入时两种都认(见 [load])。 */
    private fun keysJson() = buildJsonObject {
        keys.forEach { (id, list) ->
            if (list.size == 1) put(id, list[0]) else putJsonArray(id) { list.forEach { add(it) } }
        }
    }.toString()

    private fun writeAtomically(f: File, text: String) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(f)) {
            f.delete()
            check(tmp.renameTo(f)) { "cannot write ${f.name}" }
        }
    }

    private fun encode(b: ByteArray) = Base64.getEncoder().encodeToString(b)
    private fun decode(s: String) = Base64.getDecoder().decode(s)

    /** 给出进程里那一份的 Application。 */
    interface Owner {
        val providers: ProviderStore
    }

    companion object {
        private const val CONFIG_FILE = "providers.json"
        private const val KEY_FILE = "provider-keys.json"
        private const val KEY_STATUS_FILE = "provider-key-status.json"
        private const val CHATGPT_HOST_FILE = "chatgpt-host.json"

        /** 各家预设沿用的旧上下文默认值;预设改了默认后,存着这个值的配置由 [repairStaleContextDefaults] 跟上去。 */
        private const val LEGACY_DEFAULT_CONTEXT_TOKENS = 64_000

        /** Kiểm tra key tự động khi mở app (v3.5): hai đợt tự kiểm tra cách nhau ít nhất chừng này. */
        private const val AUTO_CHECK_MIN_INTERVAL_MS = 2 * 60_000L
        private const val KEY_CHECK_TIMEOUT_MS = 12_000L

        /** `uses` 里每个用途的 `use`:具体模型(另记 `config`)、用主模型、不用。旧版本的文件里只有 `roles`。 */
        private const val USE_MODEL = "model"
        private const val USE_MAIN = "main"
        private const val USE_NONE = "none"

        // 连服务商的客户端都经 NetProxy 建:走设置 › 网络代理,本机、局域网地址(本地模型)直连
        private val http by lazy { NetProxy.shared.client(OkHttpClient.Builder().readTimeout(120, TimeUnit.SECONDS)) }

        /** 和对话模型共用的连接池;同一服务商的其他请求(如语音转写)也用它。 */
        val modelHttp: OkHttpClient get() = http

        /** 列模型、账号登录换令牌用的:读超时短一些,同样走网络代理。 */
        private val shortHttp by lazy { NetProxy.shared.client(OkHttpClient.Builder().readTimeout(30, TimeUnit.SECONDS)) }

        private val catalog by lazy { ModelCatalog(shortHttp) }

        private val defaultChatGptAuth by lazy { ChatGptAuth(shortHttp) }
        private val defaultOpenRouterAuth by lazy { OpenRouterAuth(shortHttp) }
        private val defaultXaiAuth by lazy { XaiAuth(shortHttp) }

        /** ChatGPT 服务商的名字(品牌名,不随界面语言变)。 */
        const val CHATGPT_NAME = "ChatGPT"
        /** 用 xAI 账号登录的服务商的名字(品牌名,不随界面语言变)。和填 Key 的「xAI」预设不是同一家。 */
        const val XAI_NAME = "xAI / Grok"
        /** 用 OpenRouter 账号授权的服务商:名字和预设一样,[Provider.signIn] 标成这个。 */
        const val OPENROUTER_NAME = "OpenRouter"
        const val OPENROUTER_SIGN_IN = "openrouter"

        /** Địa chỉ API của OpenRouter (khớp mẫu có sẵn cùng tên trong [ProviderPresets] và [OpenRouterAuth]). */
        internal const val OPENROUTER_BASE_URL = "https://openrouter.ai/api/v1"

        /**
         * Các model free «khôn» mà một key OpenRouter được tự trải ra khi dán key (Phòng AI v3.6, xem
         * [fanOutOpenRouter]): model → tên mục nhà cung cấp anh em. Thứ tự trong bảng LÀ thứ tự ưu tiên:
         * nó cũng là thứ tự các mục này đứng trong chuỗi dự phòng của mô hình chính (xem [failoverChain]).
         */
        /** Model đủ chuẩn chạy chuỗi chính: Astra 6.2 trở lên hoặc DeepSeek V4 (anh chốt 25/12/2026). */
        internal fun isEliteMainModel(model: String): Boolean {
            val m = model.lowercase()
            return "gpt-6.3-astra" in m || "gpt-6.2-astra" in m || "deepseek-v4" in m || "deepseek-flash" in m
        }

        /** Nha nhe nhanh da do that (Groq gpt-oss ~3 giay): chi dua viec don gian muc thap 3.61. */
        internal fun isFastLightModel(model: String): Boolean = "gpt-oss" in model.lowercase()

        internal val OPENROUTER_FAN_OUT: List<Pair<String, String>> = listOf(
            "nvidia/nemotron-3-ultra-550b-a55b:free" to "OpenRouter · Nemotron",
            "google/gemma-4-31b-it:free" to "OpenRouter · Gemma",
        )
        /** 出错说明里怎么称呼这家的登录。 */
        private const val XAI_ACCOUNT = "xAI"

        /**
         * 试调用:临时配置的 id、系统提示、那句话、试用的工具、回复上限。
         * 上限留得够一次工具调用,连同必须先想一想的模型的思考(Messages、generateContent 把思考也算在上限里)。
         */
        private const val PROBE_ID = "probe"
        private const val PROBE_SYSTEM = "This is a connection test. Call the get_time tool now. Do not answer with text."
        private const val PROBE_TEXT = "What time is it? Use the get_time tool."
        private val PROBE_TOOL = ToolSpec("get_time", "Returns the current time.", """{"type":"object","properties":{}}""")
        private const val PROBE_MAX_TOKENS = 1024

        /**
         * 列模型的接口:OpenAI 兼容、Responses、ChatGPT 和 xAI 都是 `GET {base}/models`(Bearer;订阅登录的 [apiKey] 是访问令牌)。
         * [headers] 每个请求都带(见 [ClientHeaders])。
         */
        suspend fun listAvailable(kind: ProviderConfig.Kind, baseUrl: String, apiKey: String?, headers: Map<String, String>): ModelListResult =
            when (kind) {
                ProviderConfig.Kind.OpenAiCompat, ProviderConfig.Kind.OpenAiResponses, ProviderConfig.Kind.ChatGpt, ProviderConfig.Kind.Xai ->
                    catalog.openAiCompat(baseUrl, apiKey, headers)
                ProviderConfig.Kind.Anthropic -> catalog.anthropic(baseUrl, apiKey.orEmpty(), headers)
                ProviderConfig.Kind.Gemini -> catalog.gemini(baseUrl, apiKey.orEmpty(), headers)
                // AI noi bo khong co danh sach qua mang: cac file GGUF do LocalModelScreen quan ly
                ProviderConfig.Kind.Local -> ModelListResult.Failed(ListFailure.NotSupported)
            }

        /**
         * 调用这个模型用哪种适配器、交给它什么 Base URL。建模型([buildModel])和给思考档位([ReasoningOptions])都按它。
         * 订阅登录(xAI)固定走这一家的接口,不跟模型列表里写的别的协议走,免得把订阅转去另一个接口。
         */
        /** Tên hiển thị của nhà cung cấp AI nội bộ (Kind.Local). */
        internal const val LOCAL_PROVIDER_NAME = "AI nội bộ (trên máy)"

        internal fun adapterFor(cfg: ProviderConfig, endpoint: ModelEndpoint?): Pair<ProviderConfig.Kind, String> =
            if (endpoint == null || cfg.kind == ProviderConfig.Kind.Xai) cfg.kind to cfg.baseUrl
            else ProviderConfig.Kind.of(endpoint.protocol) to endpoint.adapterBaseUrl

        /** 产品里的那份(App 建):配置在 files/settings 下,Key 用 Android 密钥库加密,用量记到 [usage]。 */
        fun create(context: Context, usage: UsageSink, userAgent: String, dailyUsage: (String) -> Long = { 0L }): ProviderStore =
            ProviderStore(File(context.applicationContext.filesDir, "settings"), KeystoreKeyCipher(), usage,
                dailyUsage = dailyUsage, userAgent = userAgent, appContext = context.applicationContext)

        /** App 内共用的那份(经 [Owner] 给出)。 */
        fun get(context: Context): ProviderStore = (context.applicationContext as? Owner)?.providers
            ?: error("the Application (${context.applicationContext.javaClass.name}) must implement ProviderStore.Owner to give the model settings")
    }
}
