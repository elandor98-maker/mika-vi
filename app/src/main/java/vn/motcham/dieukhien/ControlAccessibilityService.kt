package vn.motcham.dieukhien

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONArray
import org.json.JSONObject
import vn.motcham.dieukhien.fastlane.AccessibilityEventSource
import vn.motcham.dieukhien.fastlane.AndroidTreeAdapter
import vn.motcham.dieukhien.fastlane.TreeDiffer
import vn.motcham.dieukhien.fastlane.TreeSnapshot
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.random.Random

/**
 * Mắt và tay trên máy: đọc cây giao diện (chữ/nút/vị trí) thay chụp màn hình,
 * bấm/gõ tại chỗ theo lệnh gọn từ Muse. Học DroidRun Portal: phần tử đánh số,
 * phone_state, tap theo số của lần đọc gần nhất.
 */
class ControlAccessibilityService : AccessibilityService() {

    private val shotExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "mot-cham-shot").apply { isDaemon = true }
    }

    data class SnapshotEntry(
        val index: Int,
        val bounds: Rect,
        val text: String,
        val desc: String,
        val clickable: Boolean
    )

    @Volatile private var lastSnapshot: List<SnapshotEntry> = emptyList()
    @Volatile private var lastSnapshotAtMs: Long = 0L

    // wait_text chờ sự kiện Trợ năng thay vì poll mù (học adb-claw).
    private val changeWaiters = CopyOnWriteArrayList<CountDownLatch>()

    // Fastlane (B): nguồn sự kiện dùng chung cho wait_for/sequence_fast —
    // bổ sung cạnh changeWaiters, không thay hành vi cũ.
    val eventSource = AccessibilityEventSource()

    // Snapshot cây rút gọn màn CHÍNH cho read_screen_diff/treeHash.
    // Tách hẳn lastSnapshot (tap_index) và snapshot display nền của
    // BgAccessibilityAdapter: đọc nền/diff không làm tap_index bấm sai.
    @Volatile private var lastTreeSnapshot: TreeSnapshot? = null
    @Volatile private var treeHashDirty = true

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    @Volatile private var lastInstallAutoTapMs = 0L

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        maybeAutoConfirmInstall(event)
        // Fastlane: đánh thức WaitEngine + đánh dấu hash cây cần chụp lại.
        treeHashDirty = true
        eventSource.onEvent()
        // Màn hình có thay đổi: đánh thức mọi wait_text đang chờ kiểm tra lại.
        if (changeWaiters.isNotEmpty()) {
            val waiters = changeWaiters.toList()
            changeWaiters.removeAll(waiters)
            waiters.forEach { it.countDown() }
        }
    }

    /**
     * Tu cap nhat anh khong thao tac (anh chot 11:58 18/12): he thong
     * doi xac nhan cai ban moi cua chinh Mot Cham thi Tro nang tu bam
     * nut Cap nhat/Cai dat. Chi khi SelfUpdate vua ghi pending_user_action
     * trong 3 phut va cua so la trinh cai dat he thong; khong bam app khac.
     */
    private fun maybeAutoConfirmInstall(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString() ?: return
        if (!pkg.contains("packageinstaller")) return
        val now = System.currentTimeMillis()
        if (now - lastInstallAutoTapMs < 800) return
        val prefs = getSharedPreferences("self_update", MODE_PRIVATE)
        if (prefs.getString("status", null) != "pending_user_action") return
        if (now - prefs.getLong("time_ms", 0L) > 180_000L) return
        val labels = setOf("Cập nhật", "Cài đặt", "Install", "Update",
            "Tiếp tục", "OK", "Đồng ý")
        for (root in searchRoots()) {
            val byId = runCatching {
                root.findAccessibilityNodeInfosByViewId(
                    "com.google.android.packageinstaller:id/button1") +
                root.findAccessibilityNodeInfosByViewId("android:id/button1")
            }.getOrDefault(emptyList())
            val candidates = byId + collectNodes(root, 400).filter {
                it.text?.toString()?.trim() in labels && it.isVisibleToUser
            }
            for (node in candidates) {
                if (clickNodeOrAncestor(node)) {
                    lastInstallAutoTapMs = now
                    SelfUpdate.recordResult(this, "auto_confirmed",
                        "Tro nang tu bam xac nhan cap nhat")
                    return
                }
            }
        }
    }

    override fun onInterrupt() { /* không làm gì */ }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        // Tắt Trợ năng (disableSelf/gạt tay): xóa instance ngay, không chờ
        // onDestroy — tránh isRunning() báo sai đúng lúc anh mở ngân hàng.
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    // ---------- Trạng thái máy ----------

    fun phoneState(): JSONObject {
        val root = rootInActiveWindow
        val keyboardVisible = windows?.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } == true
        val focused = findFocusedInput()
        val state = JSONObject()
        state.put("package", root?.packageName?.toString() ?: JSONObject.NULL)
        state.put("keyboard_visible", keyboardVisible)
        if (focused != null) {
            val b = Rect().also { focused.getBoundsInScreen(it) }
            state.put("focused", JSONObject().apply {
                // Ô mật khẩu: che text, không gửi nội dung thật về VM.
                put("t", displayText(focused))
                focused.contentDescription?.toString()?.takeIf { it.isNotEmpty() }
                    ?.let { put("d", if (focused.isPassword && it == focused.text?.toString()) PASSWORD_MASK else it) }
                put("cls", shortClass(focused))
                put("b", boundsJson(b))
                put("editable", focused.isEditable)
                put("password", focused.isPassword)
            })
        } else {
            state.put("focused", JSONObject.NULL)
        }
        val metrics = resources.displayMetrics
        state.put("screen", JSONArray().put(metrics.widthPixels).put(metrics.heightPixels))
        return state
    }

    // ---------- Đọc màn hình ----------

    fun readScreen(maxNodes: Int): JSONObject {
        val root = rootInActiveWindow
            ?: throw CommandException(
                "Không đọc được cửa sổ hiện tại",
                "Mở một app trước bằng open_app, hoặc chờ 1 giây rồi read_screen lại"
            )
        val cap = maxNodes.coerceIn(10, 1000)
        val nodesJson = JSONArray()
        val snapshot = ArrayList<SnapshotEntry>()
        var truncated = false
        val pairingDialog = isPairingDialogVisible()

        for (node in collectNodes(root, MAX_VISITED)) {
            if (nodesJson.length() >= cap) { truncated = true; break }
            if (!node.isVisibleToUser) continue
            // Ô mật khẩu + mã ghép Wi-Fi: che ngay từ snapshot để
            // read_screen/tap_index không bao giờ đưa mã ra relay.
            val rawText = node.text?.toString()?.trim().orEmpty()
            val text = if ((node.isPassword ||
                    (pairingDialog && pairingCodeCandidate(rawText) != null)) &&
                rawText.isNotEmpty()
            ) PASSWORD_MASK else rawText
            val rawDesc = node.contentDescription?.toString()?.trim().orEmpty()
            val desc = if (((node.isPassword && rawDesc == rawText) ||
                    (pairingDialog && pairingCodeCandidate(rawDesc) != null)) &&
                rawDesc.isNotEmpty()
            ) {
                PASSWORD_MASK
            } else rawDesc
            val id = shortId(node)
            // Cắt node rỗng: không chữ, không mô tả, không bấm được thì bỏ.
            if (text.isEmpty() && desc.isEmpty() && !node.isClickable) continue
            val bounds = Rect().also { node.getBoundsInScreen(it) }
            if (bounds.isEmpty) continue

            val index = snapshot.size
            snapshot.add(SnapshotEntry(index, Rect(bounds), text, desc, node.isClickable))
            nodesJson.put(JSONObject().apply {
                put("i", index)
                if (text.isNotEmpty()) put("t", text.take(200))
                if (desc.isNotEmpty()) put("d", desc.take(200))
                if (id.isNotEmpty()) put("id", id)
                put("b", boundsJson(bounds))
                put("c", node.isClickable)
                put("cls", shortClass(node))
            })
        }
        lastSnapshot = snapshot
        lastSnapshotAtMs = System.currentTimeMillis()

        return JSONObject().apply {
            put("package", root.packageName?.toString() ?: JSONObject.NULL)
            put("phone_state", phoneState())
            put("nodes", nodesJson)
            put("truncated", truncated)
        }
    }

    /**
     * Fastlane read_screen_diff: chụp cây rút gọn màn chính, so với
     * snapshot lần trước. since_hash khớp hash hiện tại -> chỉ trả
     * changed=false; khớp snapshot đã lưu -> trả diff gọn; còn lại trả
     * snapshot đầy đủ (dạng fastlane, password đã che trong compactor).
     * Không đụng lastSnapshot của tap_index.
     */
    fun readScreenDiff(sinceHash: String?, maxNodes: Int): JSONObject {
        if (isPairingDialogVisible()) {
            throw CommandException(
                "Hộp ghép Wi-Fi đang mở nên không đọc cây màn hình ra ngoài",
                "Chờ tự ghép xong rồi đọc lại; mã ghép chỉ ở trong máy"
            )
        }
        val root = rootInActiveWindow
            ?: throw CommandException(
                "Không đọc được cửa sổ hiện tại",
                "Mở một app trước bằng open_app, hoặc chờ 1 giây rồi read_screen_diff lại"
            )
        val snap = AndroidTreeAdapter.snapshot(root, maxNodes.coerceIn(10, 1000))
        val prev = lastTreeSnapshot
        lastTreeSnapshot = snap
        treeHashDirty = false
        val out = JSONObject().apply {
            put("hash", snap.hash)
            put("package", snap.pkg ?: JSONObject.NULL)
            put("nodes_count", snap.nodes.size)
            put("truncated", snap.truncated)
        }
        when {
            sinceHash != null && sinceHash == snap.hash ->
                out.put("changed", false)
            sinceHash != null && prev != null && prev.hash == sinceHash -> {
                val diff = TreeDiffer.diff(prev, snap)
                out.put("changed", !diff.isEmpty)
                out.put("diff", JSONObject(diff.toJson()))
            }
            else -> {
                out.put("changed", true)
                out.put("snapshot", JSONObject(snap.toJson()))
            }
        }
        return out
    }

    /** Hash cây màn chính cho ScreenProbe (wait stable); đệm tới sự kiện kế. */
    fun treeHash(): String? {
        val cached = lastTreeSnapshot
        if (!treeHashDirty && cached != null) return cached.hash
        val root = rootInActiveWindow ?: return null
        val snap = AndroidTreeAdapter.snapshot(root)
        lastTreeSnapshot = snap
        treeHashDirty = false
        return snap.hash
    }

    // ---------- Tìm và bấm theo phần tử ----------

    /** Tìm node khớp chữ/mô tả/resource-id. Ưu tiên khớp đúng, rồi clickable. */
    fun findNode(query: String, exact: Boolean): Pair<AccessibilityNodeInfo, Rect>? {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return null
        var best: AccessibilityNodeInfo? = null
        var bestBounds: Rect? = null
        var bestScore = Double.NEGATIVE_INFINITY

        for (root in searchRoots()) {
            for (node in collectNodes(root, MAX_VISITED)) {
                if (!node.isVisibleToUser) continue
                val bounds = Rect().also { node.getBoundsInScreen(it) }
                if (bounds.isEmpty) continue
                val fields = listOf(
                    // Không khớp theo text ô mật khẩu: tránh dùng tap_text
                    // làm máy đoán mật khẩu. Vẫn khớp desc/resource-id.
                    (if (node.isPassword) "" else node.text?.toString()?.trim().orEmpty()) to 100.0,
                    (node.contentDescription?.toString()?.trim().orEmpty()) to 95.0,
                    shortId(node) to 90.0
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
                // Phần tử nhỏ, cụ thể thường đúng hơn khung chứa lớn.
                score -= (bounds.width().toLong() * bounds.height() / 2_000_000.0).coerceAtMost(15.0)
                if (score > bestScore) {
                    bestScore = score
                    best = node
                    bestBounds = bounds
                }
            }
        }
        val node = best ?: return null
        return node to (bestBounds ?: Rect())
    }

    fun tapText(text: String, exact: Boolean): JSONObject {
        val (node, bounds) = findNode(text, exact) ?: throw CommandException(
            "Không thấy phần tử chứa chữ \"$text\" trên màn hình",
            "Gọi read_screen để xem chữ thật trên màn hình, hoặc scroll_until để cuộn tìm"
        )
        val x = bounds.centerX() + Random.nextInt(-3, 4)
        val y = bounds.centerY() + Random.nextInt(-3, 4)
        if (!clickNodeOrAncestor(node) && !gestureTap(x, y, humanTapDurationMs())) {
            run {
                throw CommandException(
                    "Thấy \"$text\" nhưng bấm không được",
                    "Thử tap_xy vào tâm bounds ${boundsJson(bounds)} hoặc read_screen lại"
                )
            }
        }
        return JSONObject().apply {
            put(
                "matched",
                if (node.isPassword ||
                    (isPairingDialogVisible() &&
                        pairingCodeCandidate(
                            node.text?.toString()
                                ?: node.contentDescription?.toString()
                        ) != null)
                ) PASSWORD_MASK
                else node.text?.toString() ?: node.contentDescription?.toString() ?: text
            )
            put("b", boundsJson(bounds))
            put("x", x); put("y", y)
        }
    }

    fun tapIndex(index: Int): JSONObject {
        val snapshot = lastSnapshot
        if (snapshot.isEmpty()) {
            throw CommandException(
                "Chưa có snapshot để bấm theo số",
                "Gọi read_screen trước, rồi tap_index theo số i trong kết quả"
            )
        }
        val entry = snapshot.getOrNull(index) ?: throw CommandException(
            "Số $index ngoài phạm vi (màn hình có ${snapshot.size} phần tử, 0..${snapshot.size - 1})",
            "Gọi read_screen lại để lấy số mới"
        )
        val x = entry.bounds.centerX() + Random.nextInt(-3, 4)
        val y = entry.bounds.centerY() + Random.nextInt(-3, 4)
        if (!gestureTap(x, y, humanTapDurationMs())) {
            throw CommandException(
                "Bấm phần tử số $index không được",
                "Màn hình có thể đã đổi — read_screen lại rồi bấm số mới"
            )
        }
        return JSONObject().apply {
            put("i", index)
            put("matched", entry.text.ifEmpty { entry.desc })
            put("b", boundsJson(entry.bounds))
            put("x", x); put("y", y)
            put("snapshot_age_ms", System.currentTimeMillis() - lastSnapshotAtMs)
        }
    }

    fun scrollUntil(text: String, direction: String, maxScrolls: Int): JSONObject {
        val cap = maxScrolls.coerceIn(1, 20)
        var scrolls = 0
        while (true) {
            findNode(text, exact = false)?.let { (_, bounds) ->
                return JSONObject().apply {
                    put("found", true)
                    put("scrolls", scrolls)
                    put("b", boundsJson(bounds))
                }
            }
            if (scrolls >= cap) {
                throw CommandException(
                    "Cuộn $cap lần vẫn không thấy \"$text\"",
                    "Kiểm tra lại chữ cần tìm bằng read_screen, hoặc đổi direction (down/up/left/right)"
                )
            }
            val metrics = resources.displayMetrics
            val w = metrics.widthPixels
            val h = metrics.heightPixels
            val ok = when (direction.lowercase()) {
                // down = xem nội dung phía dưới = vuốt lên, như ngón tay người thật.
                "down" -> gestureSwipe(w / 2, (h * 0.75).toInt(), w / 2, (h * 0.30).toInt(), 240)
                "up" -> gestureSwipe(w / 2, (h * 0.30).toInt(), w / 2, (h * 0.75).toInt(), 240)
                "left" -> gestureSwipe((w * 0.80).toInt(), h / 2, (w * 0.20).toInt(), h / 2, 240)
                "right" -> gestureSwipe((w * 0.20).toInt(), h / 2, (w * 0.80).toInt(), h / 2, 240)
                else -> throw CommandException(
                    "direction \"$direction\" không hợp lệ",
                    "Dùng một trong: down, up, left, right"
                )
            }
            if (!ok) throw CommandException("Vuốt cuộn không được", "Thử swipe thủ công rồi read_screen")
            scrolls++
            Thread.sleep(180) // chờ nội dung mới vẽ (đã giảm chờ cố định)
        }
    }

    /** Vuốt cuộn một lần (down = xem nội dung phía dưới, up = về đầu). */
    fun scrollOnce(direction: String): Boolean {
        val metrics = resources.displayMetrics
        val w = metrics.widthPixels
        val h = metrics.heightPixels
        val ok = when (direction.lowercase()) {
            "down" -> gestureSwipe(w / 2, (h * 0.75).toInt(), w / 2, (h * 0.30).toInt(), 240)
            "up" -> gestureSwipe(w / 2, (h * 0.30).toInt(), w / 2, (h * 0.75).toInt(), 240)
            else -> false
        }
        if (ok) Thread.sleep(260) // chờ nội dung mới vẽ xong
        return ok
    }

    /**
     * Vân tay chữ đang hiện trên màn hình: không đổi sau một lần cuộn
     * nghĩa là đã tới đầu/cuối trang. Chỉ trả số băm, không lộ nội
     * dung; ứng viên mã 6 số bị che trước khi băm.
     */
    fun screenFingerprint(): Int {
        var hash = 17
        for (root in searchRoots()) {
            for (node in collectNodes(root, MAX_VISITED)) {
                if (!node.isVisibleToUser) continue
                val raw = node.text?.toString()
                    ?: node.contentDescription?.toString() ?: continue
                val safe = if (pairingCodeCandidate(raw) != null) {
                    PASSWORD_MASK
                } else {
                    raw
                }
                hash = hash * 31 + safe.hashCode()
            }
        }
        return hash
    }

    fun waitText(text: String, timeoutMs: Long, exact: Boolean): JSONObject {
        val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(100, 60_000)
        while (true) {
            findNode(text, exact)?.let { (_, bounds) ->
                return JSONObject().apply {
                    put("found", true)
                    put("b", boundsJson(bounds))
                }
            }
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) {
                throw CommandException(
                    "Chờ ${timeoutMs}ms vẫn không thấy \"$text\"",
                    "read_screen để xem màn hình đang ở đâu; có thể cần bấm/cuộn trước"
                )
            }
            // Ngủ tới khi có sự kiện Trợ năng (màn hình đổi) hoặc tối đa 300ms.
            val latch = CountDownLatch(1)
            changeWaiters.add(latch)
            try {
                latch.await(minOf(remaining, 120L), TimeUnit.MILLISECONDS)
            } finally {
                changeWaiters.remove(latch)
            }
        }
    }

    /** Có chữ trên màn hình ngay lúc này không (if_text kiểm tra tức thì). */
    fun hasText(text: String, exact: Boolean): Boolean = findNode(text, exact) != null

    /** Bấm phần tử đầu tiên khớp một trong các nhãn (VN/EN), đúng trước chứa sau. */
    fun tapTextAny(candidates: List<String>): Boolean {
        for (candidate in candidates) {
            runCatching { tapText(candidate, exact = true) }.getOrNull()
                ?.let { return true }
        }
        for (candidate in candidates) {
            runCatching { tapText(candidate, exact = false) }.getOrNull()
                ?.let { return true }
        }
        return false
    }

    fun screenContainsAny(candidates: List<String>): Boolean =
        candidates.any { hasText(it, exact = false) }

    /**
     * Bấm công tắc chưa bật nằm cùng hàng/gần nhãn nhất (bật Gỡ lỗi
     * Wi-Fi). Không bấm công tắc đầu tiên một cách mù quáng: màn hình
     * Cài đặt có thể có nhiều công tắc khác. Chỉ fallback khi toàn màn
     * hình có đúng một công tắc chưa bật.
     */
    fun tapUncheckedSwitchNearText(candidates: List<String>): Boolean =
        tapSwitchNearText(candidates, checked = false)

    fun tapCheckedSwitchNearText(candidates: List<String>): Boolean =
        tapSwitchNearText(candidates, checked = true)

    private fun tapSwitchNearText(
        candidates: List<String>,
        checked: Boolean
    ): Boolean {
        val labelBounds = candidates.firstNotNullOfOrNull { candidate ->
            findNode(candidate, exact = true)?.second
                ?: findNode(candidate, exact = false)?.second
        }
        val switches = ArrayList<Pair<AccessibilityNodeInfo, Rect>>()
        for (root in searchRoots()) {
            for (node in collectNodes(root, MAX_VISITED)) {
                if (!node.isVisibleToUser || !node.isCheckable ||
                    node.isChecked != checked
                ) {
                    continue
                }
                val bounds = Rect().also { node.getBoundsInScreen(it) }
                if (!bounds.isEmpty) switches.add(node to bounds)
            }
        }
        if (switches.isEmpty()) return false
        val chosen = if (labelBounds != null) {
            val nearest = switches.minByOrNull { (_, bounds) ->
                kotlin.math.abs(bounds.centerY() - labelBounds.centerY())
            } ?: return false
            val maxDistance = (resources.displayMetrics.density * 140).toInt()
            if (kotlin.math.abs(
                    nearest.second.centerY() - labelBounds.centerY()
                ) > maxDistance
            ) {
                return false
            }
            nearest
        } else {
            switches.singleOrNull() ?: return false
        }
        return clickNodeOrAncestor(chosen.first) ||
            gestureTap(
                chosen.second.centerX(), chosen.second.centerY(),
                humanTapDurationMs()
            )
    }

    /**
     * Đọc mã ghép 6 số NGAY TRÊN MÁY từ hộp ghép của hệ thống.
     * Chỉ dùng nội bộ cho luồng tự ghép một nút: mã không log, không
     * qua relay/chat, không nằm trong bất kỳ JSON lệnh nào. Chỉ trả mã
     * khi màn hình đúng ngữ cảnh hộp ghép và có đúng một ứng viên
     * 6 số duy nhất — mơ hồ thì trả null, không đoán.
     */
    fun pairingCodeOnScreen(): String? {
        if (!isPairingDialogVisible()) return null
        val candidates = LinkedHashSet<String>()
        for (root in searchRoots()) {
            for (node in collectNodes(root, MAX_VISITED)) {
                if (!node.isVisibleToUser || node.isPassword) continue
                pairingCodeCandidate(node.text?.toString())?.let(candidates::add)
                pairingCodeCandidate(node.contentDescription?.toString())
                    ?.let(candidates::add)
            }
        }
        return candidates.singleOrNull()
    }

    /** Hộp ghép mã Wi-Fi đang hiện — mọi đường đọc/chụp ra ngoài phải che/chặn. */
    fun isPairingDialogVisible(): Boolean =
        screenContainsAny(PAIRING_DIALOG_MARKERS)

    private fun pairingCodeCandidate(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        val match = PAIRING_CODE_REGEX.matchEntire(value) ?: return null
        return match.groupValues[1] + match.groupValues[2]
    }

    /**
     * Bounds lưới hình khóa của hệ thống (lockPatternView) trên màn hình
     * khóa, để wake_unlock_full vẽ hình đã học đúng tâm 9 ô. Chỉ trả
     * vị trí lưới, không đọc/ghi hình anh vẽ tay trên lưới thật.
     */
    fun findLockPatternBounds(): Rect? {
        for (root in searchRoots()) {
            for (node in collectNodes(root, MAX_VISITED)) {
                if (!node.isVisibleToUser) continue
                val id = node.viewIdResourceName?.lowercase().orEmpty()
                val cls = node.className?.toString()?.lowercase().orEmpty()
                if ("lockpatternview" in id || "lockpatternview" in cls) {
                    val bounds = Rect().also { node.getBoundsInScreen(it) }
                    if (!bounds.isEmpty && bounds.width() > 100 && bounds.height() > 100) {
                        return bounds
                    }
                }
            }
        }
        return null
    }

    /**
     * Chờ một package khớp điều kiện lên foreground theo sự kiện Trợ năng
     * (vd trang Cài đặt: com.android.settings hoặc com.miui.*).
     * Trả package thật đã lên, hết giờ trả null (không ném lỗi).
     */
    fun waitForegroundPackage(timeoutMs: Long, matches: (String) -> Boolean): String? {
        val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(100, 30_000)
        while (true) {
            val current = rootInActiveWindow?.packageName?.toString()
            if (current != null && matches(current)) return current
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) return null
            waitForChange(minOf(remaining, 250L))
        }
    }

    /** Chờ màn hình đổi (sự kiện Trợ năng) tối đa timeoutMs — thay chờ cố định. */
    fun waitForChange(timeoutMs: Long): Boolean {
        if (timeoutMs <= 0) return false
        val latch = CountDownLatch(1)
        changeWaiters.add(latch)
        return try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } finally {
            changeWaiters.remove(latch)
        }
    }

    /** Chờ app đích lên foreground theo sự kiện, không poll chụp màn hình. */
    fun waitPackage(pkg: String, timeoutMs: Long): JSONObject {
        val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(100, 30_000)
        while (true) {
            val current = rootInActiveWindow?.packageName?.toString()
            if (current == pkg) {
                return JSONObject().apply {
                    put("package", pkg)
                    put("foreground", true)
                }
            }
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) {
                throw CommandException(
                    "Chờ ${timeoutMs}ms app $pkg chưa lên màn hình (đang ở ${current ?: "?"})",
                    "read_screen để xem đang kẹt ở đâu"
                )
            }
            waitForChange(minOf(remaining, 250L))
        }
    }

    /** Bấm theo phần tử, chờ phần tử xuất hiện theo sự kiện (một lần gửi,
     *  không fail rồi gửi lại qua relay). waitMs=0 là bấm ngay như cũ. */
    fun tapTextWait(text: String, exact: Boolean, waitMs: Long): JSONObject {
        if (waitMs > 0 && findNode(text, exact) == null) {
            waitText(text, waitMs, exact)
        }
        return tapText(text, exact)
    }

    // ---------- Gõ chữ ----------

    fun inputText(text: String, clear: Boolean): JSONObject {
        val node = findFocusedInput() ?: throw CommandException(
            "Chưa có ô nhập nào đang focus",
            "tap_text/tap_xy vào ô nhập trước, chờ bàn phím hiện, rồi input_text"
        )
        val existing = node.text?.toString().orEmpty()
        val hint = node.hintText?.toString().orEmpty()
        // Ô mật khẩu: chữ đọc được chỉ là dấu chấm che, nối thêm sẽ sai —
        // luôn đặt đúng chuỗi được gửi.
        val current = if (existing == hint || node.isPassword) "" else existing
        val newValue = if (clear) text else current + text

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, newValue)
        }
        if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            return JSONObject().apply {
                put("method", "set_text")
                put("length", newValue.length)
            }
        }
        // Dự phòng: dán từ clipboard (một số ô web không nhận SET_TEXT).
        if (clear) {
            val clearArgs = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
            }
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, clearArgs)
        }
        val clipboard = getSystemService(ClipboardManager::class.java)
        clipboard?.setPrimaryClip(ClipData.newPlainText("motcham", text))
        val pasted = node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        // Xóa clipboard sau đường dán (dù dán được hay không): chữ vừa gõ
        // — có thể là mật khẩu/mã — không được nằm lại cho app khác đọc.
        // Hoãn 1 giây cho ô đích kịp đọc clipboard (webview dán bất đồng bộ);
        // đọc lại để đối chiếu bị Android chặn khi app không focus nên xóa
        // thẳng — cửa sổ 1 giây này anh tự sao chép gì khác sẽ bị xóa theo,
        // đổi lại không rò chữ vừa dán.
        if (clipboard != null) {
            Handler(Looper.getMainLooper()).postDelayed({
                runCatching { clipboard.clearPrimaryClip() }
            }, 1_000)
        }
        if (pasted) {
            return JSONObject().apply {
                put("method", "paste")
                put("length", text.length)
            }
        }
        throw CommandException(
            "Gõ chữ vào ô đang focus không được",
            "Ô này có thể là webview/canvas — thử tap vào ô rồi input_text lại, hoặc screenshot để nhìn"
        )
    }

    // ---------- Cử chỉ và phím hệ thống ----------

    fun tapXY(x: Int, y: Int, durationMs: Long = 0): JSONObject {
        val d = if (durationMs > 0) durationMs.coerceIn(20, 1_000) else humanTapDurationMs()
        if (!gestureTap(x, y, d)) {
            throw CommandException("Bấm tại ($x,$y) không được", "Kiểm tra tọa độ trong màn hình rồi thử lại")
        }
        return JSONObject().put("x", x).put("y", y)
    }

    fun longPress(x: Int, y: Int, durationMs: Long): JSONObject {
        if (!gestureTap(x, y, durationMs.coerceIn(200, 5_000))) {
            throw CommandException("Nhấn giữ tại ($x,$y) không được", "Kiểm tra tọa độ rồi thử lại")
        }
        return JSONObject().put("x", x).put("y", y)
    }

    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): JSONObject {
        if (!gestureSwipe(x1, y1, x2, y2, durationMs.coerceIn(50, 3_000))) {
            throw CommandException("Vuốt không được", "Kiểm tra tọa độ rồi thử lại")
        }
        return JSONObject().put("x1", x1).put("y1", y1).put("x2", x2).put("y2", y2)
    }

    /**
     * Vuốt theo hướng + khoảng cách như AppAgent Swipe(direction, distance):
     * direction là hướng ngón tay vuốt (up = vuốt lên, nội dung trôi xuống),
     * distance là phần màn hình (0.1–0.9, mặc định 0.45), vuốt từ giữa màn.
     * Dạng tọa độ x1..y2 cũ vẫn giữ nguyên.
     */
    fun swipeDirection(direction: String, distance: Double, durationMs: Long): JSONObject {
        val metrics = resources.displayMetrics
        val w = metrics.widthPixels
        val h = metrics.heightPixels
        val d = distance.coerceIn(0.1, 0.9)
        val points = when (direction.lowercase()) {
            "up" -> intArrayOf(w / 2, (h * (0.5 + d / 2)).toInt(), w / 2, (h * (0.5 - d / 2)).toInt())
            "down" -> intArrayOf(w / 2, (h * (0.5 - d / 2)).toInt(), w / 2, (h * (0.5 + d / 2)).toInt())
            "left" -> intArrayOf((w * (0.5 + d / 2)).toInt(), h / 2, (w * (0.5 - d / 2)).toInt(), h / 2)
            "right" -> intArrayOf((w * (0.5 - d / 2)).toInt(), h / 2, (w * (0.5 + d / 2)).toInt(), h / 2)
            else -> throw CommandException(
                "direction \"$direction\" không hợp lệ",
                "Dùng một trong: up, down, left, right"
            )
        }
        return swipe(points[0], points[1], points[2], points[3], durationMs)
            .put("direction", direction.lowercase())
    }

    fun globalKey(name: String): JSONObject {
        val action = when (name.lowercase()) {
            "home" -> GLOBAL_ACTION_HOME
            "back" -> GLOBAL_ACTION_BACK
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "lock" -> GLOBAL_ACTION_LOCK_SCREEN
            else -> throw CommandException(
                "Phím \"$name\" không hỗ trợ",
                "Dùng một trong: home, back, recents, notifications, lock"
            )
        }
        if (!performGlobalAction(action)) {
            throw CommandException("Bấm phím $name không được", "Thử lại sau 1 giây")
        }
        return JSONObject().put("key", name.lowercase())
    }

    // ---------- Chụp màn hình (dự phòng, khi cây giao diện không đủ) ----------

    fun screenshot(quality: Int, scale: Double): JSONObject {
        if (isPairingDialogVisible()) {
            throw CommandException(
                "Hộp ghép Wi-Fi đang mở nên không chụp màn hình ra ngoài",
                "Chờ tự ghép xong rồi chụp lại; mã ghép chỉ ở trong máy"
            )
        }
        val latch = CountDownLatch(1)
        var resultJson: JSONObject? = null
        var error: String? = null
        // 4.2 (anh bat 20:20): copy+scale+nen JPEG+Base64 anh toan
        // man hinh tren LUONG CHINH lam ban phim/bang do moi lan chup
        // (phu chup lien tuc danh co). Xu ly anh o luong nen rieng.
        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            shotExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    try {
                        val hardware = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                        val bitmap = hardware?.copy(Bitmap.Config.ARGB_8888, false)
                        result.hardwareBuffer.close()
                        if (bitmap == null) {
                            error = "Không chuyển được ảnh chụp"
                        } else {
                            val s = scale.coerceIn(0.1, 1.0)
                            val scaled = if (abs(s - 1.0) < 0.01) bitmap else Bitmap.createScaledBitmap(
                                bitmap,
                                (bitmap.width * s).toInt().coerceAtLeast(1),
                                (bitmap.height * s).toInt().coerceAtLeast(1),
                                true
                            )
                            val out = ByteArrayOutputStream()
                            scaled.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(10, 95), out)
                            val bytes = out.toByteArray()
                            resultJson = JSONObject().apply {
                                put("jpeg_base64", Base64.encodeToString(bytes, Base64.NO_WRAP))
                                put("width", scaled.width)
                                put("height", scaled.height)
                                put("bytes", bytes.size)
                            }
                            if (scaled !== bitmap) scaled.recycle()
                            bitmap.recycle()
                        }
                    } catch (e: Exception) {
                        error = e.message ?: "Lỗi chụp màn hình"
                    } finally {
                        latch.countDown()
                    }
                }

                override fun onFailure(errorCode: Int) {
                    error = "Chụp màn hình lỗi mã $errorCode"
                    latch.countDown()
                }
            }
        )
        if (!latch.await(10, TimeUnit.SECONDS)) {
            throw CommandException("Chụp màn hình quá lâu", "Thử lại, hoặc dùng read_screen")
        }
        error?.let {
            throw CommandException(it, "Màn hình có thể đang chặn chụp (app ngân hàng/DRM) — dùng read_screen")
        }
        return resultJson ?: throw CommandException("Chụp màn hình không có kết quả", "Thử lại")
    }

    // ---------- Màn hình nhạy cảm (sequence phải dừng, không bấm bừa) ----------

    /**
     * Trả lý do nếu màn hình hiện tại là đăng nhập/xác minh/CAPTCHA rõ ràng.
     * Chỉ bắt dấu hiệu mạnh để không chặn nhầm nút "Đăng nhập" thường.
     */
    @Volatile private var sensitiveCacheAtMs = 0L
    @Volatile private var sensitiveCachePkg: String? = null
    @Volatile private var sensitiveCacheReason: String? = null

    fun sensitiveScreenReason(): String? {
        // Quét toàn cây trước MỌI lệnh ghi là khâu chậm nhất (đo thật
        // 13/12: gõ 43 phím sequence mất 15s vì quét lại mỗi bước).
        // Đệm 4 giây theo package foreground, kiểm đệm TRƯỚC khi duyệt
        // cây tìm ô focus; đổi package là quét lại ngay.
        val pkg = rootInActiveWindow?.packageName?.toString()
        val now = System.currentTimeMillis()
        if (pkg != null && pkg == sensitiveCachePkg && now - sensitiveCacheAtMs < 4_000) {
            return sensitiveCacheReason
        }
        findFocusedInput()?.let { if (it.isPassword) return "Ô mật khẩu đang focus" }
        val reason = scanSensitiveMarkers()
        sensitiveCachePkg = pkg
        sensitiveCacheAtMs = now
        sensitiveCacheReason = reason
        return reason
    }

    /**
     * Cổng nhạy cảm xét đúng display đích (mốc ẩn): bg_tap phải kiểm cây
     * trên display nền, không lấy màn chính làm chuẩn (chặn oan/lách cổng).
     * displayId<=0 = màn chính, dùng đường cũ có đệm.
     */
    fun sensitiveReasonForDisplay(displayId: Int): String? {
        if (displayId <= 0) return sensitiveScreenReason()
        val windows = windowsOnAllDisplays?.get(displayId)?.toList().orEmpty()
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        for (window in windows) {
            val root = window.root ?: continue
            for (node in collectNodes(root, 400)) {
                if (node.isPassword && node.isFocused) {
                    return "Ô mật khẩu đang focus trên màn hình nền"
                }
                val value = (node.text?.toString() ?: "") + " " +
                    (node.contentDescription?.toString() ?: "")
                val lower = value.lowercase()
                SENSITIVE_MARKERS.firstOrNull { lower.contains(it) }?.let {
                    return "Màn hình nền có dấu hiệu xác minh: \"$it\""
                }
            }
        }
        return null
    }

    /** Package cửa sổ app đang active trên một display (null nếu không thấy). */
    fun packageOnDisplay(displayId: Int): String? {
        if (displayId <= 0) return rootInActiveWindow?.packageName?.toString()
        val windows = windowsOnAllDisplays?.get(displayId)?.toList().orEmpty()
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .sortedWith(compareByDescending<AccessibilityWindowInfo> { it.isActive }
                .thenByDescending { it.isFocused })
        return windows.firstNotNullOfOrNull { it.root?.packageName?.toString() }
    }

    private fun scanSensitiveMarkers(): String? {
        for (root in searchRoots()) {
            for (node in collectNodes(root, 400)) {
                val value = (node.text?.toString() ?: "") + " " + (node.contentDescription?.toString() ?: "")
                val lower = value.lowercase()
                SENSITIVE_MARKERS.firstOrNull { lower.contains(it) }?.let {
                    return "Màn hình có dấu hiệu xác minh: \"$it\""
                }
            }
        }
        return null
    }

    /** Text hiển thị an toàn: ô mật khẩu luôn che, không lộ nội dung/dài thật. */
    private fun displayText(node: AccessibilityNodeInfo): String {
        val raw = node.text?.toString().orEmpty()
        return if ((node.isPassword ||
                (isPairingDialogVisible() && pairingCodeCandidate(raw) != null)) &&
            raw.isNotEmpty()
        ) PASSWORD_MASK else raw
    }

    // ---------- Nội bộ ----------

    private fun humanTapDurationMs(): Long = Random.nextLong(40, 66)

    private fun gestureTap(x: Int, y: Int, durationMs: Long): Boolean {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        return dispatch(path, durationMs)
    }

    /** Vẽ một nét qua nhiều điểm (hình mở khóa, kéo đường gấp khúc). */
    fun gesturePath(points: List<Pair<Int, Int>>, durationMs: Long): JSONObject {
        if (points.size < 2) throw CommandException(
            "gesture_path cần ít nhất 2 điểm", "Gửi points [[x,y],[x,y],...]")
        val path = Path().apply {
            moveTo(points[0].first.toFloat(), points[0].second.toFloat())
            for (pt in points.drop(1)) lineTo(pt.first.toFloat(), pt.second.toFloat())
        }
        if (!dispatch(path, durationMs.coerceIn(100, 5_000))) {
            throw CommandException("Vẽ nét không được", "Kiểm tra tọa độ rồi thử lại")
        }
        return JSONObject().put("points", points.size)
    }

    /**
     * Chạm đa điểm thật: nhiều StrokeDescription chạy cùng một
     * GestureDescription (2-10 ngón, chụm/mở, giữ nhiều điểm).
     * Mỗi nét: points [[x,y],...], start_ms, ms.
     */
    fun gestureMulti(strokes: List<Triple<List<Pair<Int, Int>>, Long, Long>>): JSONObject {
        if (strokes.isEmpty() || strokes.size > 10) throw CommandException(
            "gesture_multi cần 1-10 nét chạm", "Gửi strokes [{points:[[x,y]],start_ms:0,ms:500}]")
        val builder = GestureDescription.Builder()
        var totalMs = 0L
        for ((points, startMs, durationMs) in strokes) {
            if (points.isEmpty()) throw CommandException(
                "Mỗi nét gesture_multi cần ít nhất 1 điểm", "Bổ sung points cho nét trống")
            val path = Path().apply {
                moveTo(points[0].first.toFloat(), points[0].second.toFloat())
                for (pt in points.drop(1)) lineTo(pt.first.toFloat(), pt.second.toFloat())
            }
            val start = startMs.coerceIn(0, 5_000)
            val duration = durationMs.coerceIn(20, 5_000)
            builder.addStroke(GestureDescription.StrokeDescription(path, start, duration))
            totalMs = maxOf(totalMs, start + duration)
        }
        if (!dispatchGesture(builder.build(), totalMs)) {
            throw CommandException("Chạm đa điểm không được", "Kiểm tra tọa độ các ngón rồi thử lại")
        }
        return JSONObject().put("strokes", strokes.size).put("duration_ms", totalMs)
    }

    private fun gestureSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean {
        val path = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat())
            lineTo(x2.toFloat(), y2.toFloat())
        }
        return dispatch(path, durationMs)
    }

    private fun dispatch(path: Path, durationMs: Long): Boolean {
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        return dispatchGesture(gesture, durationMs)
    }

    private fun dispatchGesture(gesture: GestureDescription, durationMs: Long): Boolean {
        val latch = CountDownLatch(1)
        var completed = false
        val accepted = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    completed = true
                    latch.countDown()
                }
                override fun onCancelled(gestureDescription: GestureDescription?) {
                    completed = false
                    latch.countDown()
                }
            },
            Handler(Looper.getMainLooper())
        )
        if (!accepted) return false
        latch.await(durationMs + 2_000, TimeUnit.MILLISECONDS)
        return completed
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

    private fun findFocusedInput(): AccessibilityNodeInfo? {
        for (root in searchRoots()) {
            root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let { return it }
        }
        return null
    }

    /** Cửa sổ đang hoạt động trước, rồi các cửa sổ app khác (hộp thoại…). Bỏ bàn phím. */
    private fun searchRoots(): List<AccessibilityNodeInfo> {
        val roots = ArrayList<AccessibilityNodeInfo>()
        rootInActiveWindow?.let { roots.add(it) }
        windows?.forEach { window ->
            if (window.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                window.root?.let { root ->
                    if (roots.none { it === root }) roots.add(root)
                }
            }
        }
        return roots
    }

    /** Duyệt cây theo thứ tự đọc, có trần số node để không treo máy. */
    private fun collectNodes(root: AccessibilityNodeInfo, maxVisited: Int): List<AccessibilityNodeInfo> {
        val result = ArrayList<AccessibilityNodeInfo>()
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.addLast(root)
        while (stack.isNotEmpty() && result.size < maxVisited) {
            val node = stack.removeLast()
            result.add(node)
            // Đẩy con ngược thứ tự để lấy ra đúng thứ tự trái→phải, trên→dưới.
            for (i in node.childCount - 1 downTo 0) {
                node.getChild(i)?.let { stack.addLast(it) }
            }
        }
        return result
    }

    private fun shortClass(node: AccessibilityNodeInfo): String =
        node.className?.toString()?.substringAfterLast('.') ?: ""

    private fun shortId(node: AccessibilityNodeInfo): String =
        node.viewIdResourceName?.substringAfterLast('/') ?: ""

    private fun boundsJson(b: Rect): JSONArray =
        JSONArray().put(b.left).put(b.top).put(b.right).put(b.bottom)

    companion object {
        private const val MAX_VISITED = 4000

        /** Dấu hiệu mạnh đăng nhập/xác minh/CAPTCHA, dùng chung mọi display. */
        private val SENSITIVE_MARKERS = listOf(
            "captcha", "xác minh bạn là người", "verify you are human",
            "i'm not a robot", "tôi không phải robot", "nhập mã xác thực",
            "mã xác thực đã được gửi", "enter the verification code",
            "verification code", "xác minh danh tính", "kiểm tra bảo mật",
            "security check", "gửi mã qua sms", "nhập mã otp", "enter otp",
            "mã ghép nối wi-fi", "mã ghép nối", "mã kết nối wi-fi",
            "wi-fi pairing code", "pairing code"
        )

        private val PAIRING_DIALOG_MARKERS = listOf(
            "Mã ghép nối Wi-Fi", "Mã ghép nối", "Ghép nối với thiết bị",
            "Mã kết nối Wi-Fi", "Mã kết nối",
            "Wi-Fi pairing code", "Pairing code", "Pair with device"
        )

        private val PAIRING_CODE_REGEX = Regex("""(\d{3})[\s-]?(\d{3})""")

        /** Chuỗi che cố định cho ô mật khẩu (không lộ độ dài thật). */
        private const val PASSWORD_MASK = "••••••"

        @Volatile var instance: ControlAccessibilityService? = null
            private set

        fun isRunning(): Boolean = instance != null
    }
}
