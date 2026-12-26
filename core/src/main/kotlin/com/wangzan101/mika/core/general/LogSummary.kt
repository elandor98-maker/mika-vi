package com.wangzan101.mika.core.general

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Lọc log dài: kết quả công cụ đưa vào ngữ cảnh model chỉ giữ tóm tắt ~200 token
 * (800 ký tự: đầu + đuôi + số ký tự gốc). Raw đầy đủ vẫn nằm trong run record/file
 * do recorder ghi, không mất bằng chứng.
 */
object LogSummary {
    const val MAX_CHARS = 800

    fun summarizeText(text: String): String {
        if (text.length <= MAX_CHARS) return text
        val head = text.take(520)
        val tail = text.takeLast(220)
        return head + "\n…[log dài ${text.length} ký tự đã tóm tắt ~200 token, raw lưu run record/file]…\n" + tail
    }

    fun summarize(element: JsonElement): JsonElement = when (element) {
        is JsonPrimitive -> if (element.isString) JsonPrimitive(summarizeText(element.content)) else element
        is JsonArray -> JsonArray(element.map(::summarize))
        is JsonObject -> JsonObject(element.mapValues { summarize(it.value) })
    }

    fun summarize(content: JsonObject): JsonObject = summarize(content as JsonElement) as JsonObject
}
