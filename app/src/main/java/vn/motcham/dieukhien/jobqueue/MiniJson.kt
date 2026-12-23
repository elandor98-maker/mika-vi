package vn.motcham.dieukhien.jobqueue

/**
 * JSON tối thiểu thuần JVM: parse + ghi cho kiểu Map/List/String/Long/Double/
 * Boolean/null. Không org.json (không có trên JVM test), không thư viện ngoài.
 * Chỉ đủ cho schema jobqueue tự ghi tự đọc; parse lỗi -> ném IllegalArgument.
 */
internal object MiniJson {

    fun write(v: Any?): String {
        val sb = StringBuilder()
        writeInto(sb, v)
        return sb.toString()
    }

    private fun writeInto(sb: StringBuilder, v: Any?) {
        when (v) {
            null -> sb.append("null")
            is String -> esc(sb, v)
            is Boolean -> sb.append(v)
            is Int, is Long -> sb.append(v)
            is Double -> {
                require(v.isFinite()) { "số không hữu hạn" }
                if (v == v.toLong().toDouble()) sb.append(v.toLong()) else sb.append(v)
            }
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, value) in v) {
                    if (!first) sb.append(',')
                    first = false
                    esc(sb, k.toString()); sb.append(':'); writeInto(sb, value)
                }
                sb.append('}')
            }
            is List<*> -> {
                sb.append('[')
                v.forEachIndexed { i, e -> if (i > 0) sb.append(','); writeInto(sb, e) }
                sb.append(']')
            }
            else -> esc(sb, v.toString())
        }
    }

    private fun esc(sb: StringBuilder, s: String) {
        sb.append('"')
        for (c in s) when (c) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            else -> if (c.code < 0x20) sb.append("\\u").append(c.code.toString(16).padStart(4, '0'))
            else sb.append(c)
        }
        sb.append('"')
    }

    fun parse(text: String): Any? {
        val p = Parser(text)
        p.ws()
        val v = p.value()
        p.ws()
        require(p.atEnd()) { "thừa ký tự sau JSON tại ${p.pos}" }
        return v
    }

    @Suppress("UNCHECKED_CAST")
    fun parseObject(text: String): Map<String, Any?> =
        parse(text) as? Map<String, Any?> ?: throw IllegalArgumentException("không phải JSON object")

    private class Parser(private val s: String) {
        var pos = 0
        fun atEnd() = pos >= s.length
        fun ws() { while (pos < s.length && s[pos] in " \t\r\n") pos++ }
        private fun err(m: String): Nothing = throw IllegalArgumentException("$m tại $pos")

        fun value(): Any? {
            if (pos >= s.length) err("hết dữ liệu")
            return when (s[pos]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> str()
                't' -> lit("true", true)
                'f' -> lit("false", false)
                'n' -> lit("null", null)
                else -> num()
            }
        }

        private fun lit(word: String, v: Any?): Any? {
            if (!s.startsWith(word, pos)) err("literal sai")
            pos += word.length
            return v
        }

        private fun obj(): Map<String, Any?> {
            pos++ // {
            val out = LinkedHashMap<String, Any?>()
            ws()
            if (pos < s.length && s[pos] == '}') { pos++; return out }
            while (true) {
                ws()
                if (pos >= s.length || s[pos] != '"') err("thiếu khóa")
                val k = str()
                ws()
                if (pos >= s.length || s[pos] != ':') err("thiếu ':'")
                pos++; ws()
                out[k] = value()
                ws()
                if (pos >= s.length) err("thiếu '}'")
                when (s[pos]) {
                    ',' -> pos++
                    '}' -> { pos++; return out }
                    else -> err("thiếu ',' hoặc '}'")
                }
            }
        }

        private fun arr(): List<Any?> {
            pos++ // [
            val out = mutableListOf<Any?>()
            ws()
            if (pos < s.length && s[pos] == ']') { pos++; return out }
            while (true) {
                ws()
                out.add(value())
                ws()
                if (pos >= s.length) err("thiếu ']'")
                when (s[pos]) {
                    ',' -> pos++
                    ']' -> { pos++; return out }
                    else -> err("thiếu ',' hoặc ']'")
                }
            }
        }

        private fun str(): String {
            pos++ // "
            val sb = StringBuilder()
            while (true) {
                if (pos >= s.length) err("chuỗi chưa đóng")
                val c = s[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= s.length) err("escape dở")
                        when (val e = s[pos++]) {
                            '"' -> sb.append('"'); '\\' -> sb.append('\\'); '/' -> sb.append('/')
                            'n' -> sb.append('\n'); 'r' -> sb.append('\r'); 't' -> sb.append('\t')
                            'b' -> sb.append('\b'); 'f' -> sb.append('\u000C')
                            'u' -> {
                                if (pos + 4 > s.length) err("\\u thiếu")
                                sb.append(s.substring(pos, pos + 4).toInt(16).toChar()); pos += 4
                            }
                            else -> err("escape lạ \\$e")
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }

        private fun num(): Any {
            val start = pos
            if (pos < s.length && s[pos] == '-') pos++
            while (pos < s.length && s[pos].isDigit()) pos++
            var isDouble = false
            if (pos < s.length && s[pos] == '.') {
                isDouble = true; pos++
                while (pos < s.length && s[pos].isDigit()) pos++
            }
            if (pos < s.length && (s[pos] == 'e' || s[pos] == 'E')) {
                isDouble = true; pos++
                if (pos < s.length && (s[pos] == '+' || s[pos] == '-')) pos++
                while (pos < s.length && s[pos].isDigit()) pos++
            }
            if (pos == start) err("giá trị lạ")
            val t = s.substring(start, pos)
            return if (isDouble) t.toDouble() else (t.toLongOrNull() ?: t.toDouble())
        }
    }
}

// ---- tiện ích đọc map an toàn kiểu ----
internal fun Map<String, Any?>.str(k: String): String? = this[k] as? String
internal fun Map<String, Any?>.long(k: String): Long? = (this[k] as? Number)?.toLong()
internal fun Map<String, Any?>.int(k: String): Int? = (this[k] as? Number)?.toInt()
internal fun Map<String, Any?>.bool(k: String): Boolean? = this[k] as? Boolean
