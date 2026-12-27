package com.wangzan101.mika.core.memory

/** Ngăn ngữ cảnh Phòng AI (anh chốt 27/12/2026): lõi chung luôn nạp,
 * mục lục ngắn + chỉ một ngăn chính đúng việc, còn lại truy xuất just-in-time
 * bằng memory/skill search khi cần. Không nạp mọi dự án cùng lúc. */
object ContextCompartments {
    enum class Compartment(val label: String, val cues: List<String>) {
        Phone("điện thoại", listOf("đồng hồ","máy tính","điện thoại","mở app","trợ năng","một chạm","nhân bản","cài đặt","màn hình")),
        Chess("cờ", listOf("cờ","cotuong","chesszing","ziga","haga","ván")),
        TikTok("TikTok", listOf("tiktok","điểm p","beta","video","clip")),
        FacebookMoney("Facebook-tiền", listOf("facebook","page","ctv","khách","iphone","bán","poster")),
        Web("web hoàn tiền", listOf("hoàn tiền","shopee","web","hoa hồng","đơn")),
        General("chung", emptyList()),
    }
    fun classify(task: String): Compartment {
        val t = task.lowercase()
        return Compartment.entries.firstOrNull { c -> c.cues.any { it in t } } ?: Compartment.General
    }
    fun index(task: String): String {
        val c = classify(task)
        return "Ngăn ngữ cảnh: lõi chung (anh, luật làm việc, an toàn) luôn áp. " +
            "Mục lục ngăn: điện thoại | cờ | TikTok | Facebook-tiền | web hoàn tiền. " +
            "Việc này thuộc ngăn ${c.label}; chỉ nạp ngăn này, ngăn khác chỉ truy xuất just-in-time " +
            "bằng tìm bộ nhớ/kỹ năng khi thật cần. Log dài lọc tóm tắt ~200 token; công cụ qua search/execute."
    }
    /** Lọc ký ức: lõi ghim luôn giữ; còn lại chỉ mục thuộc ngăn việc hoặc không thuộc ngăn nào khác. */
    fun filter(items: List<MemoryItem>, task: String): List<MemoryItem> {
        val mine = classify(task)
        return items.filter { item ->
            if (item.pinned) return@filter true
            val hay = (item.content + " " + item.keywords.joinToString(" ")).lowercase()
            val owners = Compartment.entries.filter { c -> c != Compartment.General && c.cues.any { it in hay } }
            owners.isEmpty() || mine in owners
        }
    }
}
