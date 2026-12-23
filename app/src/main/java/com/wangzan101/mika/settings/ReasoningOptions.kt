package com.wangzan101.mika.settings

import com.wangzan101.mika.core.model.ListedModel

/**
 * 思考档位。服务商列表写明档位的模型,四种协议(Chat Completions、Messages、generateContent、Responses)都照它给
 * (Anthropic 列表逐项写明每个模型支持的档位和思考方式,见 ModelCatalog);
 * 没写明时:Responses 一族给通用手动档位,OpenAI 兼容协议按预设里官方文档写明的档位给(见 [ProviderPreset.reasoningLevels])
 * ——两者都带提示,实际支持情况以服务端为准;其余协议不猜:各模型认的档位和写法不一样,猜错了每次请求都被拒。
 */
data class ReasoningOptions(val levels: List<String>, val fromProvider: Boolean) {
    /** Mức cao nhất trong [levels] theo thứ tự sâu dần; mức lạ xếp trên cả max (nhà khai thêm thì đó là trần của họ). */
    val maxLevel: String? get() = levels.maxByOrNull { LEVEL_RANK[it.lowercase()] ?: (LEVEL_RANK.size + levels.indexOf(it)) }

    companion object {
        private val LEVEL_RANK = listOf("none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra")
            .withIndex().associate { (i, v) -> v to i }

        /**
         * Suy luận LUÔN max, không hạ (anh chốt 23/12/2026): mức thật gửi đi là mức cao nhất model
         * này nhận được, bất kể mức đã lưu/chọn trước đó. Chỉ ép khi biết chắc danh sách mức
         * ([of] khác null — nhà khai, preset khai, hoặc họ Responses có thang chuẩn): Anthropic/
         * Gemini chưa khai mức thì giữ mức đã lưu, vì đoán "max" gửi bừa bị 400 chết cả chuỗi key.
         * Model khai không suy luận (levels rỗng) thì không gửi mức nào.
         */
        fun forcedMax(config: ProviderConfig, listed: ListedModel?, stored: String?): String? {
            val options = of(config, listed) ?: return stored
            // Xingchi (xingchiapi.com): trần thật trạm chịu là "high" — kiểm chứng 23/12/2026:
            // "xhigh" bị HTTP 400 upstream_error, "max" rớt kết nối, "high" chạy thật (relay Codex).
            // Ép "max" theo thang chuẩn làm mọi lượt gọi rớt upstream, app chờ lượt mãi dù key sống.
            // "Luôn Tối đa" với Xingchi = high, không hạ xuống dưới mức trạm chịu được.
            if (config.baseUrl.contains("xingchiapi.com")) {
                val capped = options.levels.filter { (LEVEL_RANK[it.lowercase()] ?: Int.MAX_VALUE) <= LEVEL_RANK.getValue("high") }
                if (capped.isNotEmpty()) return ReasoningOptions(capped, options.fromProvider).maxLevel
                return "high"
            }
            return options.maxLevel
        }

        // 列表没说明档位时供手动选择,不声称每个模型都支持;界面会说明,默认始终不指定。
        private val manualLevels = listOf("none", "minimal", "low", "medium", "high", "xhigh", "max")

        fun of(config: ProviderConfig, listed: ListedModel?): ReasoningOptions? {
            listed?.reasoningEfforts?.let { declared ->
                // 套餐接口的模型目录曾把服务端不接受的 ultra 列为可选。目录也是外部输入:
                // 这一条接入只展示请求层真正认识的档位,不能让坏元数据把每次调用都变成 HTTP 400。
                val levels = if (config.kind == ProviderConfig.Kind.ChatGpt) declared.filter(manualLevels::contains) else declared
                return ReasoningOptions(levels, fromProvider = true)
            }
            // 仍返回空选项,使已保存的旧档位能在界面恢复默认。
            if (listed?.reasoning == false) return ReasoningOptions(emptyList(), fromProvider = true)
            return when (ProviderStore.adapterFor(config, listed?.endpoint).first) {
                ProviderConfig.Kind.OpenAiResponses, ProviderConfig.Kind.ChatGpt, ProviderConfig.Kind.Xai ->
                    ReasoningOptions(manualLevels, fromProvider = false)
                // 预设里这家官方文档写明了几档就给几档;自定义地址对不上预设,照旧不猜
                ProviderConfig.Kind.OpenAiCompat ->
                    ProviderPresets.forBaseUrl(config.baseUrl)?.reasoningLevels
                        ?.takeIf { it.isNotEmpty() }?.let { ReasoningOptions(it, fromProvider = false) }
                ProviderConfig.Kind.Anthropic, ProviderConfig.Kind.Gemini, ProviderConfig.Kind.Local -> null
            }
        }
    }
}
