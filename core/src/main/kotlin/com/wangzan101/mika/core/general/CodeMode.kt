package com.wangzan101.mika.core.general

import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.tool.AgentTool
import com.wangzan101.mika.core.tool.ArgError
import com.wangzan101.mika.core.tool.Args
import com.wangzan101.mika.core.tool.Risk
import com.wangzan101.mika.core.tool.ToolContext
import com.wangzan101.mika.core.tool.ToolDef
import com.wangzan101.mika.core.tool.ToolExecution
import com.wangzan101.mika.core.tool.Verb
import com.wangzan101.mika.core.tool.ok
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * Cloudflare Code Mode (search/execute) áp vào Phòng AI:
 * thay vì phát toàn bộ schema tool/API mỗi vòng, chỉ phát tool liên quan việc
 * + search_tools/execute_tool để tìm và gọi tool còn lại khi cần.
 * Đo được: chars schema trước/sau, ước token tiết kiệm (~4 chars/token).
 */
object CodeMode {
    const val SEARCH_TOOL = "search_tools"
    const val EXECUTE_TOOL = "execute_tool"
    val ALWAYS_SET = setOf(SEARCH_TOOL, EXECUTE_TOOL, "check_result", "do_steps", "wait",
        "end_not_done", "ask_user", "hand_to_user", "handle_obstacle", "request_confirmation")
    private val SYNONYMS = mapOf(
        "điện thoại" to listOf("phone", "app", "screen", "tap"), "màn hình" to listOf("screen", "elements"),
        "mở" to listOf("launch", "open"), "chạm" to listOf("tap"), "bấm" to listOf("tap", "click"),
        "web" to listOf("web", "browser", "page"), "trang" to listOf("web", "page"),
        "tệp" to listOf("file", "sandbox", "write", "read"), "file" to listOf("file", "sandbox"),
        "lịch" to listOf("schedule", "calendar"), "hẹn" to listOf("schedule", "alarm", "timer"),
        "nhớ" to listOf("memory"), "kỹ năng" to listOf("skill"), "skill" to listOf("skill"),
        "giờ" to listOf("clock", "time", "alarm"), "đồng hồ" to listOf("clock", "alarm"),
        "key" to listOf("settings", "provider", "model"), "api" to listOf("settings", "web", "sandbox"),
        "cài đặt" to listOf("settings"), "tìm" to listOf("search", "find"),
    )

    data class Filtered(val specs: List<ToolSpec>, val beforeChars: Int, val afterChars: Int) {
        val savedEstTokens: Int get() = ((beforeChars - afterChars).coerceAtLeast(0) + 3) / 4
    }

    private fun chars(specs: List<ToolSpec>) = specs.sumOf { it.name.length + it.description.length + it.parametersJsonSchema.length }

    val SIMPLE_ALWAYS = setOf(SEARCH_TOOL, EXECUTE_TOOL, "check_result")
    fun score(task: String, spec: ToolSpec, always: Set<String> = ALWAYS_SET): Int {
        val t = task.lowercase()
        val hay = (spec.name + " " + spec.description).lowercase()
        var s = if (spec.name in always) 1000 else 0
        for (tok in t.split(Regex("[^\\p{L}\\p{N}_]+")).filter { it.length >= 3 }.distinct())
            if (tok in hay) s += 10
        for ((vn, ens) in SYNONYMS) if (vn in t) for (en in ens) if (en in hay) s += 6
        if (spec.name.substringBefore('_') in t) s += 8
        return s
    }

    /** Giữ tối đa [maxTools] schema đầy đủ liên quan nhất; phần còn lại gọi qua search/execute. */
    fun filter(task: String, offer: List<ToolSpec>, maxTools: Int = 24, always: Set<String> = ALWAYS_SET): Filtered {
        val before = chars(offer)
        if (offer.size <= maxTools) return Filtered(offer, before, before)
        val ranked = offer.sortedByDescending { score(task, it, always) }
        // Trần là trần thật: ALWAYS đã điểm cao nên nằm trong top, không cộng vượt maxTools.
        val keep = ranked.take(maxTools).map { it.name }.toSet()
        val specs = offer.filter { it.name in keep }
        return Filtered(specs, before, chars(specs))
    }

    fun search(query: String, names: Collection<String>, limit: Int = 12): List<String> =
        names.map { it to score(query, ToolSpec(it, it.replace('_', ' '), "")) }
            .filter { it.second > 0 }.sortedByDescending { it.second }.take(limit).map { it.first }
}

internal object SearchTools : AgentTool {
    override val verb = Verb.SearchTools
    override val risk = Risk.Read
    override val offScreen = true
    override val def = ToolDef(CodeMode.SEARCH_TOOL,
        "Code Mode search: find relevant tools/APIs by intent without loading every tool schema. Returns ranked tool names; call one via execute_tool.",
        mapOf("query" to buildJsonObject { put("type", "string"); put("description", "What you need to do, e.g. 'open clock app' or 'write file'.") },
              "limit" to buildJsonObject { put("type", "number") }),
        listOf("query"))
    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution {
        val q = (a.o["query"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: throw ArgError("query", "must be non-empty")
        val limit = a.number("limit")?.toInt()?.coerceIn(1, 30) ?: 12
        val hits = CodeMode.search(q, ctx.tools.names, limit)
        return ok {
            put("query", q)
            put("tools", buildJsonArray { hits.forEach { add(JsonPrimitive(it)) } })
            put("hint", "Call the chosen tool via execute_tool {tool, arguments}. Guards/confirmations still apply.")
        }
    }
}

internal object ExecuteTool : AgentTool {
    override val verb = Verb.ExecuteTool
    override val risk = Risk.Read
    override val offScreen = true
    override val def = ToolDef(CodeMode.EXECUTE_TOOL,
        "Code Mode execute: run one tool found via search_tools. Arguments is that tool's JSON object. The inner tool runs through the same guards, gates and confirmations as a direct call.",
        mapOf("tool" to buildJsonObject { put("type", "string") },
              "arguments" to buildJsonObject { put("type", "object") }),
        listOf("tool"))
    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution =
        throw ArgError("tool", "execute_tool is unwrapped by the agent loop; call it as a top-level tool call")
}
