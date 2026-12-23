package vn.motcham.dieukhien.bgdisplay

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * Cổng Trợ năng theo displayId — coordinator nối ControlAccessibilityService
 * vào đây, module này KHÔNG sửa service.
 *
 * Coordinator tích hợp đúng một dòng:
 *   BgAccessibilityAdapter { ControlAccessibilityService.instance }
 * Service hiện tại đã có flagRetrieveInteractiveWindows +
 * canRetrieveWindowContent + canPerformGestures trong
 * accessibility_service_config.xml nên không cần đổi config.
 * getWindowsOnAllDisplays và GestureDescription.Builder.setDisplayId
 * đều từ API 30 — bằng minSdk của app, không cần guard thêm.
 */
interface BgAccessibilityPort {
    fun isAvailable(): Boolean

    /** Package đang ở cửa sổ active của màn hình chính (display 0), null nếu không đọc được. */
    fun mainDisplayPackage(): String?

    /** Có cửa sổ ứng dụng nào của [pkg] trên [displayId] không (null pkg = bất kỳ). */
    fun hasWindowOnDisplay(displayId: Int, pkg: String?): Boolean

    /** Đọc cây giao diện trên display nền, cùng dạng JSON với read_screen hiện tại. */
    fun readScreen(displayId: Int, maxNodes: Int): JSONObject

    /** Chạm tọa độ trên display nền. Tọa độ ngoài display bị từ chối trước khi gửi cử chỉ. */
    fun tap(displayId: Int, x: Int, y: Int, durationMs: Long, displayWidth: Int, displayHeight: Int): JSONObject

    /** Chạm theo chữ nhìn thấy trên display nền. */
    fun tapText(displayId: Int, text: String, exact: Boolean, durationMs: Long): JSONObject

    /** Chạm theo số i của lần readScreen gần nhất trên cùng display. */
    fun tapIndex(displayId: Int, index: Int, durationMs: Long): JSONObject

    /** Vuốt trên display nền (dành cho coordinator mở rộng bg_swipe sau này). */
    fun swipe(displayId: Int, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): JSONObject

    /** 6.16 probe chuoi tai cho: co chu tren display nen khong. */
    fun hasText(displayId: Int, text: String, exact: Boolean): Boolean

    /** Package cua so ung dung tren display nen, null neu chua co. */
    fun packageOnDisplay(displayId: Int): String?

    /** Hash cay rut gon (chu + bounds) de cho man hinh yen. */
    fun treeHash(displayId: Int): String?

    /** Go chu vao o dang focus tren display nen; o mat khau tu choi. */
    fun inputText(displayId: Int, text: String, clear: Boolean): Boolean
}

class BgAccessibilityAdapter(
    private val serviceProvider: () -> AccessibilityService?
) : BgAccessibilityPort {

    private data class SnapshotEntry(
        val index: Int, val bounds: Rect, val text: String,
        val desc: String, val clickable: Boolean
    )

    @Volatile private var snapshotDisplayId: Int = -1
    @Volatile private var snapshot: List<SnapshotEntry> = emptyList()
    @Volatile private var snapshotAtMs: Long = 0L

    override fun isAvailable(): Boolean = serviceProvider() != null

    private fun service(): AccessibilityService = serviceProvider()
        ?: throw BgException(
            "ACCESSIBILITY_OFF",
            "Trợ năng Một Chạm đang tắt, chưa đọc/chạm được màn hình nền",
            "Bật Trợ năng trong app Một Chạm rồi thử lại; display nền vẫn giữ nguyên"
        )

    override fun mainDisplayPackage(): String? =
        serviceProvider()?.rootInActiveWindow?.packageName?.toString()

    /** Cửa sổ ứng dụng trên một display, cửa sổ active/focus trước. */
    private fun windowsOn(displayId: Int): List<AccessibilityWindowInfo> {
        val svc = service()
        val all = svc.windowsOnAllDisplays
        val list = all?.get(displayId)?.toList().orEmpty()
        return list
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .sortedWith(compareByDescending<AccessibilityWindowInfo> { it.isActive }
                .thenByDescending { it.isFocused })
    }

    override fun hasWindowOnDisplay(displayId: Int, pkg: String?): Boolean {
        if (serviceProvider() == null) return false
        return try {
            windowsOn(displayId).any { window ->
                val rootPkg = window.root?.packageName?.toString()
                rootPkg != null && (pkg == null || rootPkg == pkg)
            }
        } catch (e: Exception) {
            false
        }
    }

    override fun readScreen(displayId: Int, maxNodes: Int): JSONObject {
        requireBgDisplay(displayId)
        val windows = windowsOn(displayId)
        val roots = windows.mapNotNull { it.root }
        if (roots.isEmpty()) {
            throw BgException(
                "BG_NO_WINDOW",
                "Chưa có cửa sổ ứng dụng nào trên display nền $displayId",
                "bg_open_app trước, hoặc chờ app vẽ xong rồi bg_read_screen lại; " +
                    "bg_screenshot để nhìn khung hình thô"
            )
        }
        val cap = maxNodes.coerceIn(10, 1000)
        val nodesJson = JSONArray()
        val entries = ArrayList<SnapshotEntry>()
        var truncated = false
        var visited = 0

        outer@ for (root in roots) {
            for (node in collectNodes(root)) {
                if (++visited > MAX_VISITED) { truncated = true; break@outer }
                if (nodesJson.length() >= cap) { truncated = true; break@outer }
                if (!node.isVisibleToUser) continue
                // Che ô mật khẩu giống read_screen màn chính: không lộ nội dung/dài thật.
                val rawText = node.text?.toString()?.trim().orEmpty()
                val text = if (node.isPassword && rawText.isNotEmpty()) PASSWORD_MASK else rawText
                val rawDesc = node.contentDescription?.toString()?.trim().orEmpty()
                val desc = if (node.isPassword && rawDesc == rawText && rawDesc.isNotEmpty()) {
                    PASSWORD_MASK
                } else rawDesc
                val id = node.viewIdResourceName?.substringAfterLast('/') ?: ""
                if (text.isEmpty() && desc.isEmpty() && !node.isClickable) continue
                val bounds = Rect().also { node.getBoundsInScreen(it) }
                if (bounds.isEmpty) continue
                val index = entries.size
                entries.add(SnapshotEntry(index, Rect(bounds), text, desc, node.isClickable))
                nodesJson.put(JSONObject().apply {
                    put("i", index)
                    if (text.isNotEmpty()) put("t", text.take(200))
                    if (desc.isNotEmpty()) put("d", desc.take(200))
                    if (id.isNotEmpty()) put("id", id)
                    put("b", boundsJson(bounds))
                    put("c", node.isClickable)
                    put("cls", node.className?.toString()?.substringAfterLast('.') ?: "")
                })
            }
        }
        snapshotDisplayId = displayId
        snapshot = entries
        snapshotAtMs = System.currentTimeMillis()

        return JSONObject().apply {
            put("display_id", displayId)
            put("package", roots.first().packageName?.toString() ?: JSONObject.NULL)
            put("windows", windows.size)
            put("nodes", nodesJson)
            put("truncated", truncated)
        }
    }

    override fun tap(
        displayId: Int, x: Int, y: Int, durationMs: Long,
        displayWidth: Int, displayHeight: Int
    ): JSONObject {
        requireBgDisplay(displayId)
        if (displayWidth > 0 && (x < 0 || x >= displayWidth || y < 0 || y >= displayHeight)) {
            throw BgException(
                "BG_TAP_OUT_OF_BOUNDS",
                "Tọa độ ($x,$y) ngoài display nền ${displayWidth}x$displayHeight",
                "bg_read_screen lấy bounds thật rồi chạm tâm phần tử"
            )
        }
        if (!dispatchTap(displayId, x, y, durationMs.coerceIn(20, 1_000))) {
            throw BgException(
                "BG_TAP_FAILED",
                "Cử chỉ chạm trên display $displayId bị hệ thống hủy/từ chối",
                "Display có thể ở mức giảm cấp không tin cậy (xem bg_status.trust_level) " +
                    "hoặc app chưa vẽ xong; chờ rồi bg_read_screen + chạm lại"
            )
        }
        return JSONObject().apply {
            put("display_id", displayId); put("x", x); put("y", y)
        }
    }

    override fun tapText(displayId: Int, text: String, exact: Boolean, durationMs: Long): JSONObject {
        requireBgDisplay(displayId)
        val (node, bounds) = findNode(displayId, text, exact)
            ?: throw BgException(
                "BG_TEXT_NOT_FOUND",
                "Không thấy phần tử chứa chữ \"$text\" trên display nền",
                "bg_read_screen để xem chữ thật trên display nền"
            )
        val x = bounds.centerX() + Random.nextInt(-3, 4)
        val y = bounds.centerY() + Random.nextInt(-3, 4)
        if (!clickNodeOrAncestor(node) && !dispatchTap(displayId, x, y, durationMs.coerceIn(20, 1_000))) {
            throw BgException(
                "BG_TAP_FAILED",
                "Thấy \"$text\" nhưng chạm không được trên display nền",
                "Thử bg_tap tọa độ tâm bounds ${boundsJson(bounds)}"
            )
        }
        return JSONObject().apply {
            put("display_id", displayId)
            put("matched", if (node.isPassword) PASSWORD_MASK
                else node.text?.toString() ?: node.contentDescription?.toString() ?: text)
            put("b", boundsJson(bounds)); put("x", x); put("y", y)
        }
    }

    override fun tapIndex(displayId: Int, index: Int, durationMs: Long): JSONObject {
        requireBgDisplay(displayId)
        if (snapshotDisplayId != displayId || snapshot.isEmpty()) {
            throw BgException(
                "BG_NO_SNAPSHOT",
                "Chưa có snapshot của display $displayId để chạm theo số",
                "bg_read_screen trước, rồi bg_tap {index} theo số i"
            )
        }
        val entry = snapshot.getOrNull(index) ?: throw BgException(
            "BG_INDEX_OUT_OF_RANGE",
            "Số $index ngoài phạm vi (snapshot có ${snapshot.size} phần tử)",
            "bg_read_screen lại để lấy số mới"
        )
        val x = entry.bounds.centerX() + Random.nextInt(-3, 4)
        val y = entry.bounds.centerY() + Random.nextInt(-3, 4)
        if (!dispatchTap(displayId, x, y, durationMs.coerceIn(20, 1_000))) {
            throw BgException(
                "BG_TAP_FAILED",
                "Chạm phần tử số $index trên display nền không được",
                "Màn hình nền có thể đã đổi — bg_read_screen lại rồi chạm số mới"
            )
        }
        return JSONObject().apply {
            put("display_id", displayId); put("i", index)
            put("matched", entry.text.ifEmpty { entry.desc })
            put("b", boundsJson(entry.bounds)); put("x", x); put("y", y)
            put("snapshot_age_ms", System.currentTimeMillis() - snapshotAtMs)
        }
    }

    override fun swipe(
        displayId: Int, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long
    ): JSONObject {
        requireBgDisplay(displayId)
        val path = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat())
            lineTo(x2.toFloat(), y2.toFloat())
        }
        if (!dispatch(displayId, path, durationMs.coerceIn(50, 3_000))) {
            throw BgException("BG_SWIPE_FAILED", "Vuốt trên display nền không được",
                "bg_read_screen kiểm tra trạng thái rồi thử lại")
        }
        return JSONObject().apply {
            put("display_id", displayId)
            put("x1", x1); put("y1", y1); put("x2", x2); put("y2", y2)
        }
    }

    override fun hasText(displayId: Int, text: String, exact: Boolean): Boolean =
        runCatching { findNode(displayId, text, exact) != null }.getOrDefault(false)

    override fun packageOnDisplay(displayId: Int): String? =
        runCatching {
            windowsOn(displayId).firstNotNullOfOrNull {
                it.root?.packageName?.toString()
            }
        }.getOrNull()

    override fun treeHash(displayId: Int): String? = runCatching {
        val windows = windowsOn(displayId)
        if (windows.isEmpty()) return null
        var h = 1125899906842597L
        val bounds = Rect()
        for (window in windows) {
            val root = window.root ?: continue
            for (node in collectNodes(root)) {
                if (!node.isVisibleToUser) continue
                node.getBoundsInScreen(bounds)
                val key = (if (node.isPassword) "" else node.text?.toString().orEmpty()) +
                    "|" + node.contentDescription?.toString().orEmpty() +
                    "|" + bounds.left + "," + bounds.top + "," +
                    bounds.right + "," + bounds.bottom +
                    "|" + node.isClickable
                h = h * 31 + key.hashCode()
            }
        }
        java.lang.Long.toHexString(h)
    }.getOrNull()

    override fun inputText(displayId: Int, text: String, clear: Boolean): Boolean {
        requireBgDisplay(displayId)
        var focused: AccessibilityNodeInfo? = null
        var firstEditable: AccessibilityNodeInfo? = null
        for (window in windowsOn(displayId)) {
            val root = window.root ?: continue
            for (node in collectNodes(root)) {
                if (!node.isEditable || node.isPassword) continue
                if (firstEditable == null) firstEditable = node
                if (node.isFocused) { focused = node; break }
            }
            if (focused != null) break
        }
        val target = focused ?: firstEditable ?: return false
        if (clear) {
            val clearArgs = android.os.Bundle().apply {
                putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
            }
            target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, clearArgs)
        }
        val args = android.os.Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    // ---------- Nội bộ ----------

    private fun requireBgDisplay(displayId: Int) {
        // Chốt an toàn cứng: adapter này không bao giờ chạm/đọc display 0.
        // Việc màn chính đi đường CommandExecutor cũ, không qua đây.
        if (displayId <= 0) {
            throw BgException(
                "BG_DISPLAY_ID_INVALID",
                "display_id=$displayId không phải display nền",
                "bg_open_app để tạo display nền trước; màn hình chính dùng lệnh thường"
            )
        }
    }

    private fun dispatchTap(displayId: Int, x: Int, y: Int, durationMs: Long): Boolean {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        return dispatch(displayId, path, durationMs)
    }

    private fun dispatch(displayId: Int, path: Path, durationMs: Long): Boolean {
        val gesture = GestureDescription.Builder()
            .setDisplayId(displayId)
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        val latch = CountDownLatch(1)
        var completed = false
        val accepted = service().dispatchGesture(
            gesture,
            object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) {
                    completed = true; latch.countDown()
                }
                override fun onCancelled(g: GestureDescription?) {
                    completed = false; latch.countDown()
                }
            },
            Handler(Looper.getMainLooper())
        )
        if (!accepted) return false
        latch.await(durationMs + 2_000, TimeUnit.MILLISECONDS)
        return completed
    }

    private fun findNode(displayId: Int, query: String, exact: Boolean): Pair<AccessibilityNodeInfo, Rect>? {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return null
        var best: AccessibilityNodeInfo? = null
        var bestBounds: Rect? = null
        var bestScore = Double.NEGATIVE_INFINITY
        for (window in windowsOn(displayId)) {
            val root = window.root ?: continue
            for (node in collectNodes(root)) {
                if (!node.isVisibleToUser) continue
                val bounds = Rect().also { node.getBoundsInScreen(it) }
                if (bounds.isEmpty) continue
                val fields = listOf(
                    (if (node.isPassword) "" else node.text?.toString()?.trim().orEmpty()) to 100.0,
                    (node.contentDescription?.toString()?.trim().orEmpty()) to 95.0,
                    (node.viewIdResourceName?.substringAfterLast('/') ?: "") to 90.0
                )
                var score = Double.NEGATIVE_INFINITY
                for ((value, weight) in fields) {
                    if (value.isEmpty()) continue
                    val v = value.lowercase()
                    val s = when {
                        v == q -> weight
                        exact -> Double.NEGATIVE_INFINITY
                        v.startsWith(q) -> weight - 30
                        v.contains(q) -> weight - 50
                        else -> Double.NEGATIVE_INFINITY
                    }
                    if (s > score) score = s
                }
                if (score == Double.NEGATIVE_INFINITY) continue
                if (node.isClickable) score += 20
                else if (hasClickableAncestor(node)) score += 10
                score -= (bounds.width().toLong() * bounds.height() / 2_000_000.0).coerceAtMost(15.0)
                if (score > bestScore) {
                    bestScore = score; best = node; bestBounds = bounds
                }
            }
        }
        val node = best ?: return null
        return node to (bestBounds ?: Rect())
    }

    private fun clickNodeOrAncestor(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 6) {
            if (current.isClickable &&
                current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            ) return true
            current = current.parent
            depth++
        }
        return false
    }

    private fun hasClickableAncestor(node: AccessibilityNodeInfo): Boolean {
        var current = node.parent
        var depth = 0
        while (current != null && depth < 4) {
            if (current.isClickable) return true
            current = current.parent
            depth++
        }
        return false
    }

    private fun collectNodes(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val result = ArrayList<AccessibilityNodeInfo>()
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.addLast(root)
        while (stack.isNotEmpty() && result.size < MAX_VISITED) {
            val node = stack.removeLast()
            result.add(node)
            for (i in node.childCount - 1 downTo 0) {
                node.getChild(i)?.let { stack.addLast(it) }
            }
        }
        return result
    }

    private fun boundsJson(b: Rect): JSONArray =
        JSONArray().put(b.left).put(b.top).put(b.right).put(b.bottom)

    private companion object {
        const val MAX_VISITED = 4000
        const val PASSWORD_MASK = "••••••"
    }
}
