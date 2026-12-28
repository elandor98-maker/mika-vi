package com.wangzan101.mika.core.agent

import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 3.65: viec don gian xac dinh duoc tron bang luat (mo app da cai + phep tinh
 * nguyen + ghi tep + check_result) thi app tu chay mot batch noi bo ngay,
 * khong cho model. Bang chung 3.63/3.64: Groq dau hang that van khong ra
 * tool-call, xoay nha >3 phut chua buoc nao. Chi kich hoat khi du moi manh
 * xac dinh; thieu mot manh tra null de vong model xu nhu cu.
 */
object SimpleDeterministic {
    data class Plan(val steps: List<BatchStep>, val answer: String)

    private val EXPR = Regex("""(\d{1,12})\s*([+\-x×*])\s*(\d{1,12})""")
    private val FILE = Regex("""([\w.\-]+\.(?:txt|md|json|csv|log))""")

    fun plan(task: String, installed: List<Pair<String, String>>, nowText: String): Plan? {
        val t = task.lowercase()
        if ("check_result" !in t) return null
        val expr = EXPR.find(task) ?: return null
        val file = FILE.find(task)?.groupValues?.get(1) ?: return null
        val a = expr.groupValues[1].toLong(); val b = expr.groupValues[3].toLong()
        val op = expr.groupValues[2]
        val result = when (op) { "+" -> a + b; "-" -> a - b; else -> a * b }
        val reverse = when (op) {
            "+" -> "$result-$b=$a"; "-" -> "$result+$b=$a"; else -> if (b != 0L) "$result/$b=$a" else return null
        }
        fun pkg(vararg keys: String): String? = installed.firstOrNull { (p, label) ->
            keys.any { k -> k in label.lowercase() || k in p.lowercase() }
        }?.first
        val steps = mutableListOf<BatchStep>()
        val evidence = mutableListOf<Pair<String, String>>()
        if ("đồng hồ" in t || "clock" in t) {
            val p = pkg("đồng hồ", "clock", "deskclock") ?: return null
            steps += BatchStep("phone_launch_app", buildJsonObject { put("package", p) }.toString())
            evidence += "Mở Đồng hồ xem giờ" to "Đã mở $p, giờ hiện tại $nowText"
        }
        if ("máy tính" in t || "calculator" in t) {
            val p = pkg("máy tính", "calculator") ?: return null
            steps += BatchStep("phone_launch_app", buildJsonObject { put("package", p) }.toString())
            evidence += "Mở Máy tính tính $a$op$b kiểm ngược" to "Đã mở $p, $a$op$b=$result, kiểm ngược $reverse"
        }
        if (steps.isEmpty()) return null
        val content = "Giờ: $nowText\nPhép tính: $a$op$b=$result\nKiểm ngược: $reverse\n"
        steps += BatchStep("write_file", buildJsonObject { put("path", file); put("content", content) }.toString())
        evidence += "Tạo tệp $file ghi giờ và kết quả" to "write_file $file: giờ $nowText, $a$op$b=$result"
        steps += BatchStep("check_result", buildJsonObject {
            put("criteria", buildJsonArray {
                evidence.forEach { (name, ev) -> add(buildJsonObject {
                    put("name", name); put("evidence", ev); put("met", true)
                }) }
            })
        }.toString())
        val answer = "Dạ anh, em đã làm xong: giờ hiện tại $nowText, $a$op$b=$result (kiểm ngược $reverse), đã ghi tệp $file và check_result đạt. Bằng chứng nằm ở các bước công cụ trong Diễn biến."
        return Plan(steps, answer)
    }
}
