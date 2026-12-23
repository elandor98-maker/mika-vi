package vn.motcham.dieukhien.fastlane

/**
 * JSON tối thiểu, thuần JVM (không org.json) để fastlane test được ngoài máy
 * và xuất JSON gọn một dòng. Chỉ ghi, không parse.
 */
internal object JsonMini {
    fun esc(s: String): String {
        val sb = StringBuilder(s.length + 2)
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c.code < 0x20) {
                    sb.append("\\u").append(c.code.toString(16).padStart(4, '0'))
                } else sb.append(c)
            }
        }
        return sb.append('"').toString()
    }

    /** Ước lượng token thô cho ngân sách ngữ cảnh: ~4 ký tự/token. */
    fun approxTokens(json: String): Int = (json.length + 3) / 4
}

/** FNV-1a 64-bit: hash ổn định giữa các lượt chạy, không phụ thuộc seed JVM. */
internal object Fnv {
    fun hash(s: String): Long {
        var h = -3750763034362895579L // 0xcbf29ce484222325
        for (c in s) {
            h = h xor c.code.toLong()
            h *= 1099511628211L // 0x100000001b3
        }
        return h
    }

    fun hex(s: String): String =
        java.lang.Long.toUnsignedString(hash(s), 16).padStart(16, '0')
}
