package com.wangzan101.mika.core.general

import com.wangzan101.mika.core.prompt.Prompts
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

/** Một điều kiện xong việc kèm bằng chứng đo/đọc được. */
data class ResultCriterion(val name: String, val evidence: String, val met: Boolean)

data class ResultCheckOutcome(
    val passed: Boolean,
    val metCount: Int,
    val totalCount: Int,
    val unmet: List<String>,
    val checkpoint: String,
    val nextStep: String,
    val tokenPercent: Int?,
)

/**
 * Bộ kiểm kết quả dùng chung cho skill đóng gói (Làm tới xong / Tiết kiệm token):
 * không tin lời tự khai — điều kiện nào thiếu bằng chứng cụ thể đều tính chưa đạt,
 * kết quả ra số đo được (đạt mấy/tổng mấy, phần trăm ngân sách token) + mốc checkpoint.
 */
object ResultCheck {
    fun evaluate(criteria: List<ResultCriterion>, tokensUsed: Long? = null, tokenBudget: Long? = null): ResultCheckOutcome {
        require(criteria.isNotEmpty()) { "cần ít nhất một điều kiện" }
        val judged = criteria.map { c ->
            val hasEvidence = c.evidence.trim().length >= 3
            c.copy(met = c.met && hasEvidence)
        }
        val unmet = judged.filter { !it.met }.map {
            if (it.evidence.trim().length < 3) "${it.name} (thiếu bằng chứng)" else it.name
        }
        val met = judged.count { it.met }
        val passed = unmet.isEmpty()
        val tokenPercent = if (tokensUsed != null && tokenBudget != null && tokenBudget > 0)
            ((tokensUsed * 100) / tokenBudget).toInt().coerceIn(0, 999) else null
        return ResultCheckOutcome(
            passed = passed,
            metCount = met,
            totalCount = judged.size,
            unmet = unmet,
            checkpoint = "Đạt $met/${judged.size} điều kiện" +
                (tokenPercent?.let { " · token $it% ngân sách" } ?: ""),
            nextStep = when {
                passed -> "Đạt hết: báo kết quả kèm bằng chứng, dừng việc"
                tokenPercent != null && tokenPercent >= 80 ->
                    "Chưa đạt mà token đã $tokenPercent%: đổi cách ngắn hơn, chỉ làm phần chưa đạt: " + unmet.joinToString("; ")
                else -> "Làm tiếp phần chưa đạt: " + unmet.joinToString("; ")
            },
            tokenPercent = tokenPercent,
        )
    }
}

/** Công cụ thật để model tự kiểm trước khi báo xong; kết quả ghi vào diễn biến như mọi công cụ. */
internal object CheckResult : AgentTool {
    override val verb = Verb.CheckResult
    override val label = "核查结果"
    override val risk = Risk.Read
    override val logged = true
    override val offScreen = true
    override val batchable = true
    override val def = ToolDef(
        "check_result", Prompts.tool("check_result"),
        mapOf(
            "criteria" to buildJsonObject {
                put("type", "array")
                put("description", "Acceptance criteria, each {name, evidence, met}. Evidence must be a concrete observed value/line, not a claim.")
                put("items", buildJsonObject {
                    put("type", "object")
                    put("properties", buildJsonObject {
                        put("name", buildJsonObject { put("type", "string") })
                        put("evidence", buildJsonObject { put("type", "string") })
                        put("met", buildJsonObject { put("type", "boolean") })
                    })
                    put("required", buildJsonArray { add(JsonPrimitive("name")); add(JsonPrimitive("evidence")); add(JsonPrimitive("met")) })
                })
            },
            "tokensUsed" to buildJsonObject { put("type", "number"); put("description", "Tokens used so far, if known.") },
            "tokenBudget" to buildJsonObject { put("type", "number"); put("description", "Token budget for this task, if any.") },
        ),
        listOf("criteria"),
    )

    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution {
        val arr = a.o["criteria"] as? JsonArray ?: throw ArgError("criteria", "must be an array")
        val criteria = arr.map { el ->
            val o = el as? JsonObject ?: throw ArgError("criteria", "each item must be an object")
            ResultCriterion(
                name = (o["name"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: throw ArgError("criteria", "each item needs a name"),
                evidence = (o["evidence"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                met = (o["met"] as? JsonPrimitive)?.contentOrNull == "true",
            )
        }
        if (criteria.isEmpty()) throw ArgError("criteria", "at least one criterion")
        val out = ResultCheck.evaluate(
            criteria,
            a.number("tokensUsed")?.toLong(),
            a.number("tokenBudget")?.toLong(),
        )
        return ok {
            put("passed", out.passed)
            put("metCount", out.metCount)
            put("totalCount", out.totalCount)
            put("unmet", buildJsonArray { out.unmet.forEach { add(JsonPrimitive(it)) } })
            put("checkpoint", out.checkpoint)
            put("nextStep", out.nextStep)
            out.tokenPercent?.let { put("tokenPercent", it) }
        }
    }
}
