package vn.motcham.dieukhien.fastlane

/**
 * Cây Trợ năng rút gọn + hash + diff: lượt đọc sau chỉ gửi phần thay đổi
 * thay vì cả cây 300 node. Node id ổn định trong lượt: suy từ đường cấu
 * trúc (path) + class + resource-id, KHÔNG từ text/bounds — chữ đổi thì
 * node là "changed", không biến thành removed+added.
 *
 * Password luôn che bằng chuỗi cố định (không lộ nội dung/độ dài).
 * Giới hạn node + ký tự text + số mục diff để trần token đoán được.
 */

/** Node thô từ adapter Android (hoặc test). path vd "0/2/1" theo cây gốc. */
data class RawNode(
    val path: String,
    val text: String = "",
    val desc: String = "",
    val resourceId: String = "",
    val className: String = "",
    val bounds: IntArray = intArrayOf(0, 0, 0, 0), // l,t,r,b
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val enabled: Boolean = true,
    val focused: Boolean = false,
    val password: Boolean = false,
    val visible: Boolean = true,
) {
    // IntArray trong data class: equals/hashCode mặc định theo tham chiếu.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RawNode) return false
        return path == other.path && text == other.text && desc == other.desc &&
            resourceId == other.resourceId && className == other.className &&
            bounds.contentEquals(other.bounds) && clickable == other.clickable &&
            editable == other.editable && enabled == other.enabled &&
            focused == other.focused && password == other.password &&
            visible == other.visible
    }

    override fun hashCode(): Int {
        var r = path.hashCode()
        r = 31 * r + text.hashCode()
        r = 31 * r + bounds.contentHashCode()
        return r
    }
}

data class CompactNode(
    val id: String,
    val text: String,
    val desc: String,
    val resourceId: String,
    val className: String,
    val bounds: List<Int>,
    val clickable: Boolean,
    val editable: Boolean,
    val enabled: Boolean,
    val focused: Boolean,
    val password: Boolean,
) {
    /** Chuỗi chuẩn để hash/so sánh: mọi trường hiển thị được. */
    fun canonical(): String =
        "$id|$text|$desc|$resourceId|$className|${bounds.joinToString(",")}|" +
            "${if (clickable) 1 else 0}${if (editable) 1 else 0}" +
            "${if (enabled) 1 else 0}${if (focused) 1 else 0}${if (password) 1 else 0}"

    fun toJson(): String {
        val sb = StringBuilder("{\"id\":").append(JsonMini.esc(id))
        if (text.isNotEmpty()) sb.append(",\"t\":").append(JsonMini.esc(text))
        if (desc.isNotEmpty()) sb.append(",\"d\":").append(JsonMini.esc(desc))
        if (resourceId.isNotEmpty()) sb.append(",\"rid\":").append(JsonMini.esc(resourceId))
        if (className.isNotEmpty()) sb.append(",\"cls\":").append(JsonMini.esc(className))
        sb.append(",\"b\":[").append(bounds.joinToString(",")).append(']')
        if (clickable) sb.append(",\"c\":1")
        if (editable) sb.append(",\"e\":1")
        if (!enabled) sb.append(",\"off\":1")
        if (focused) sb.append(",\"f\":1")
        if (password) sb.append(",\"pw\":1")
        return sb.append('}').toString()
    }
}

data class TreeSnapshot(
    val pkg: String?,
    val capturedAtMs: Long,
    val nodes: List<CompactNode>,
    val hash: String,
    val truncated: Boolean,
    val visited: Int,
) {
    fun toJson(): String {
        val sb = StringBuilder("{\"pkg\":")
        sb.append(pkg?.let { JsonMini.esc(it) } ?: "null")
        sb.append(",\"hash\":").append(JsonMini.esc(hash))
        sb.append(",\"n\":").append(nodes.size)
        if (truncated) sb.append(",\"trunc\":1")
        sb.append(",\"nodes\":[")
        nodes.joinTo(sb, ",") { it.toJson() }
        return sb.append("]}").toString()
    }
}

object TreeCompactor {
    const val PASSWORD_MASK = "••••••"
    const val DEFAULT_MAX_NODES = 300
    const val DEFAULT_MAX_TEXT = 120

    /**
     * Rút gọn: bỏ node không nhìn thấy, bounds rỗng, và node rỗng không
     * bấm/sửa được (giữ node clickable/editable dù không chữ). Text cắt
     * [maxText] ký tự. Vượt [maxNodes] thì truncated=true, giữ node đầu
     * theo thứ tự đọc (adapter duyệt DFS trái->phải, trên->dưới).
     */
    fun compact(
        raw: List<RawNode>,
        pkg: String?,
        capturedAtMs: Long,
        maxNodes: Int = DEFAULT_MAX_NODES,
        maxText: Int = DEFAULT_MAX_TEXT,
    ): TreeSnapshot {
        val cap = maxNodes.coerceIn(1, 1_000)
        val textCap = maxText.coerceIn(8, 500)
        val out = ArrayList<CompactNode>(minOf(cap, raw.size))
        val idSeen = HashMap<String, Int>()
        var truncated = false
        for (n in raw) {
            if (!n.visible) continue
            val b = n.bounds
            if (b.size < 4 || b[2] <= b[0] || b[3] <= b[1]) continue
            val rawText = n.text.trim()
            val text = when {
                n.password && rawText.isNotEmpty() -> PASSWORD_MASK
                else -> rawText.take(textCap)
            }
            val rawDesc = n.desc.trim()
            val desc = when {
                n.password && rawDesc.isNotEmpty() && rawDesc == rawText -> PASSWORD_MASK
                else -> rawDesc.take(textCap)
            }
            if (text.isEmpty() && desc.isEmpty() && !n.clickable && !n.editable) continue
            if (out.size >= cap) { truncated = true; break }
            // Id ổn định: cấu trúc + class + rid. Trùng (cùng path do cây
            // ảo hoá) thì thêm hậu tố thứ tự xuất hiện trong lượt này.
            var id = Fnv.hex("${n.path}|${n.className}|${n.resourceId}").take(10)
            val seen = idSeen[id] ?: 0
            idSeen[id] = seen + 1
            if (seen > 0) id = "$id-$seen"
            out.add(
                CompactNode(
                    id = id,
                    text = text,
                    desc = desc,
                    resourceId = n.resourceId.substringAfterLast('/').take(64),
                    className = n.className.substringAfterLast('.').take(40),
                    bounds = listOf(b[0], b[1], b[2], b[3]),
                    clickable = n.clickable,
                    editable = n.editable,
                    enabled = n.enabled,
                    focused = n.focused,
                    password = n.password,
                )
            )
        }
        val hash = Fnv.hex(
            (pkg ?: "") + "#" + out.joinToString(";") { it.canonical() }
        )
        return TreeSnapshot(pkg, capturedAtMs, out, hash, truncated, raw.size)
    }
}

data class ChangedNode(
    val id: String,
    val fields: List<String>,
    val node: CompactNode,
)

data class TreeDiff(
    val fromHash: String,
    val toHash: String,
    val pkgChanged: Boolean,
    val added: List<CompactNode>,
    val removedIds: List<String>,
    val changed: List<ChangedNode>,
    val unchanged: Int,
    val truncated: Boolean,
) {
    val isEmpty: Boolean
        get() = !pkgChanged && added.isEmpty() && removedIds.isEmpty() && changed.isEmpty()

    fun toJson(): String {
        val sb = StringBuilder("{\"from\":").append(JsonMini.esc(fromHash))
        sb.append(",\"to\":").append(JsonMini.esc(toHash))
        if (pkgChanged) sb.append(",\"pkg_changed\":1")
        sb.append(",\"unchanged\":").append(unchanged)
        if (truncated) sb.append(",\"trunc\":1")
        sb.append(",\"added\":[")
        added.joinTo(sb, ",") { it.toJson() }
        sb.append("],\"removed\":[")
        removedIds.joinTo(sb, ",") { JsonMini.esc(it) }
        sb.append("],\"changed\":[")
        changed.joinTo(sb, ",") { c ->
            "{\"fields\":[${c.fields.joinToString(",") { JsonMini.esc(it) }}]," +
                "\"node\":${c.node.toJson()}}"
        }
        return sb.append("]}").toString()
    }
}

object TreeDiffer {
    const val DEFAULT_MAX_DIFF_ENTRIES = 120

    /**
     * Diff theo id. Mỗi loại (added/removed/changed) kẹp [maxEntries] mục
     * đầu; vượt thì truncated=true (phía nhận nên read_screen đầy đủ lại).
     * Đổi package vẫn diff bình thường nhưng pkgChanged=true để phía nhận
     * biết ngữ cảnh đã sang app khác.
     */
    fun diff(
        old: TreeSnapshot,
        new: TreeSnapshot,
        maxEntries: Int = DEFAULT_MAX_DIFF_ENTRIES,
    ): TreeDiff {
        val cap = maxEntries.coerceIn(1, 500)
        if (old.hash == new.hash && old.pkg == new.pkg) {
            return TreeDiff(old.hash, new.hash, false, emptyList(), emptyList(),
                emptyList(), new.nodes.size, false)
        }
        val oldById = old.nodes.associateBy { it.id }
        val newById = new.nodes.associateBy { it.id }
        val added = ArrayList<CompactNode>()
        val changed = ArrayList<ChangedNode>()
        var unchanged = 0
        for (n in new.nodes) {
            val o = oldById[n.id]
            when {
                o == null -> added.add(n)
                o.canonical() == n.canonical() -> unchanged++
                else -> changed.add(ChangedNode(n.id, changedFields(o, n), n))
            }
        }
        val removed = old.nodes.filter { it.id !in newById }.map { it.id }
        val truncated = added.size > cap || removed.size > cap || changed.size > cap
        return TreeDiff(
            fromHash = old.hash,
            toHash = new.hash,
            pkgChanged = old.pkg != new.pkg,
            added = added.take(cap),
            removedIds = removed.take(cap),
            changed = changed.take(cap),
            unchanged = unchanged,
            truncated = truncated,
        )
    }

    private fun changedFields(o: CompactNode, n: CompactNode): List<String> {
        val f = ArrayList<String>()
        if (o.text != n.text) f.add("t")
        if (o.desc != n.desc) f.add("d")
        if (o.bounds != n.bounds) f.add("b")
        if (o.clickable != n.clickable) f.add("c")
        if (o.editable != n.editable) f.add("e")
        if (o.enabled != n.enabled) f.add("off")
        if (o.focused != n.focused) f.add("f")
        if (o.password != n.password) f.add("pw")
        return f
    }
}
