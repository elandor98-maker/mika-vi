package vn.motcham.dieukhien.fastlane

/**
 * Đo từng khâu của một thao tác để biết 5 giây ngân sách cháy ở đâu.
 *
 * Ngân sách mặc định cho thao tác đơn giản (nghĩ + chạm < 5s phía Muse;
 * phần trên máy phải nhỏ hơn nhiều để chừa mạng + suy luận):
 * queue 200ms, read/tree 300ms, gesture 800ms, wait 2000ms,
 * frame 60ms, encode 80ms, network 1000ms, total 5000ms.
 * Đây là NGƯỠNG CẢNH BÁO, chưa phải số đo máy thật.
 *
 * Dùng: val t = StepTimer(); t.stage(Stage.TREE) { ... }; t.toJson()
 * Clock tiêm được để unit test thuần JVM.
 */
enum class Stage(val key: String, val budgetMs: Long) {
    QUEUE("queue", 200),
    READ("read", 300),
    TREE("tree", 300),
    GESTURE("gesture", 800),
    WAIT("wait", 2_000),
    FRAME("frame", 60),
    ENCODE("encode", 80),
    NETWORK("network", 1_000),
}

class StepTimer(
    private val nanoClock: () -> Long = System::nanoTime,
    private val budgets: Map<Stage, Long> = Stage.entries.associateWith { it.budgetMs },
    val totalBudgetMs: Long = 5_000,
) {
    private val startNs = nanoClock()
    private val stageMs = LinkedHashMap<Stage, Long>()
    private var openStage: Stage? = null
    private var openStartNs: Long = 0L

    /** Bắt đầu khâu (đóng khâu đang mở nếu có). */
    fun begin(stage: Stage) {
        end()
        openStage = stage
        openStartNs = nanoClock()
    }

    /** Đóng khâu đang mở, cộng dồn nếu khâu lặp lại (vd nhiều gesture). */
    fun end() {
        val s = openStage ?: return
        val ms = (nanoClock() - openStartNs) / 1_000_000
        stageMs[s] = (stageMs[s] ?: 0L) + ms
        openStage = null
    }

    /** Ghi thẳng một khoảng đã đo ở nơi khác (vd network phía relay). */
    fun record(stage: Stage, ms: Long) {
        stageMs[stage] = (stageMs[stage] ?: 0L) + ms.coerceAtLeast(0)
    }

    inline fun <T> stage(stage: Stage, block: () -> T): T {
        begin(stage)
        try {
            return block()
        } finally {
            end()
        }
    }

    fun msOf(stage: Stage): Long = stageMs[stage] ?: 0L

    fun totalMs(): Long {
        val open = openStage?.let { (nanoClock() - openStartNs) / 1_000_000 } ?: 0L
        // total = thời gian tường từ lúc tạo, không phải tổng các khâu
        // (khâu có thể chồng/khuyết). open chỉ để không báo total < khâu mở.
        val wall = (nanoClock() - startNs) / 1_000_000
        // record() ghi khâu đo ở nơi khác (network) không chạy clock này,
        // nên total lấy max(tường, tổng khâu) để không báo total < tổng khâu.
        return maxOf(wall, stageMs.values.sum() + open)
    }

    /** Khâu vượt ngưỡng: "tree:412>300". Rỗng = trong ngân sách. */
    fun warnings(): List<String> {
        end()
        val out = ArrayList<String>()
        for ((stage, ms) in stageMs) {
            val budget = budgets[stage] ?: stage.budgetMs
            if (ms > budget) out.add("${stage.key}:$ms>$budget")
        }
        val total = totalMs()
        if (total > totalBudgetMs) out.add("total:$total>$totalBudgetMs")
        return out
    }

    fun overBudget(): Boolean = warnings().isNotEmpty()

    /** JSON gọn một dòng: {"queue":3,"tree":41,...,"total":812,"warn":[...]} */
    fun toJson(): String {
        val warn = warnings() // cũng đóng khâu đang mở
        val sb = StringBuilder("{")
        var first = true
        for (stage in Stage.entries) {
            val ms = stageMs[stage] ?: continue
            if (!first) sb.append(',')
            first = false
            sb.append(JsonMini.esc(stage.key)).append(':').append(ms)
        }
        if (!first) sb.append(',')
        sb.append("\"total\":").append(totalMs())
        if (warn.isNotEmpty()) {
            sb.append(",\"warn\":[")
            warn.joinTo(sb, ",") { JsonMini.esc(it) }
            sb.append(']')
        }
        return sb.append('}').toString()
    }
}
