package vn.motcham.dieukhien.fastlane

import android.graphics.Bitmap
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Adapter Android cho fastlane. Coordinator nối tại đúng 4 điểm:
 * 1) ControlAccessibilityService.onAccessibilityEvent -> eventSource.onEvent()
 *    (thay/bổ sung changeWaiters hiện có, giữ nguyên hành vi cũ).
 * 2) ScreenProbe: hasText=service.hasText, foregroundPackage=
 *    rootInActiveWindow?.packageName, treeHash=snapshot(root).hash
 *    (đệm snapshot theo sự kiện nếu muốn rẻ hơn).
 * 3) StepRunner: bọc các hàm service hiện có (tapTextWait/tapXY/swipe/
 *    swipeDirection/inputText/scrollOnce tự chế từ swipeDirection) —
 *    cổng màn nhạy cảm + pause vẫn do CommandExecutor giữ ở tầng lệnh;
 *    sequence fastlane phải kiểm cổng đó trước mỗi bước ghi khi nối.
 * 4) FrameStore: screenshot callback hiện có -> BitmapFrameEncoder.encode
 *    -> store.publish; lệnh đọc khung -> store.acquireLatest(sinceSeq).
 * File này là file DUY NHẤT trong fastlane chạm Android API (minSdk 30:
 * mọi API dùng ở đây đều có từ API <= 26, không cần guard phiên bản).
 */

/** Nguồn sự kiện Trợ năng dùng chung cho mọi WaitEngine/sequence. */
class AccessibilityEventSource : EventSource {
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    /** Gọi từ onAccessibilityEvent. Listener chỉ countDown latch, phải rẻ. */
    fun onEvent() {
        for (l in listeners) runCatching { l() }
    }

    override fun subscribe(listener: () -> Unit): AutoCloseable {
        listeners.add(listener)
        return AutoCloseable { listeners.remove(listener) }
    }

    fun listenerCount(): Int = listeners.size
}

/** Probe dựng từ lambda để coordinator nối service mà không vòng phụ thuộc. */
class LambdaProbe(
    private val hasTextFn: (String, Boolean) -> Boolean,
    private val foregroundFn: () -> String?,
    private val treeHashFn: () -> String?,
) : ScreenProbe {
    override fun hasText(text: String, exact: Boolean): Boolean =
        runCatching { hasTextFn(text, exact) }.getOrDefault(false)

    override fun foregroundPackage(): String? = runCatching { foregroundFn() }.getOrNull()
    override fun treeHash(): String? = runCatching { treeHashFn() }.getOrNull()
}

/** StepRunner dựng từ lambda bọc service/CommandExecutor hiện có. */
class LambdaStepRunner(
    override val probe: ScreenProbe,
    override val events: EventSource?,
    private val tapTextFn: (String, Boolean) -> Unit,
    private val tapXYFn: (Int, Int, Long) -> Unit,
    private val swipeCoordsFn: (Int, Int, Int, Int, Long) -> Unit,
    private val swipeDirectionFn: (String, Long) -> Unit,
    private val inputFn: (String, Boolean) -> Unit,
    private val scrollOnceFn: (String) -> Unit,
) : StepRunner {
    override fun tapText(text: String, exact: Boolean) = tapTextFn(text, exact)
    override fun tapXY(x: Int, y: Int, durationMs: Long) = tapXYFn(x, y, durationMs)
    override fun swipeCoords(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) =
        swipeCoordsFn(x1, y1, x2, y2, durationMs)

    override fun swipeDirection(direction: String, durationMs: Long) =
        swipeDirectionFn(direction, durationMs)

    override fun input(text: String, clear: Boolean) = inputFn(text, clear)
    override fun scrollOnce(direction: String) = scrollOnceFn(direction)
}

object AndroidTreeAdapter {
    /**
     * Duyệt cây DFS có trần node thăm, path ổn định theo vị trí con
     * ("0/2/1"), rồi rút gọn bằng TreeCompactor (che password tại đó).
     * Không recycle node (recycle đã deprecated từ API 30, GC lo).
     */
    fun snapshot(
        root: AccessibilityNodeInfo?,
        maxNodes: Int = TreeCompactor.DEFAULT_MAX_NODES,
        maxVisited: Int = 4_000,
        capturedAtMs: Long = System.currentTimeMillis(),
    ): TreeSnapshot {
        if (root == null) {
            return TreeCompactor.compact(emptyList(), null, capturedAtMs, maxNodes)
        }
        val raw = ArrayList<RawNode>()
        val stack = ArrayDeque<Pair<AccessibilityNodeInfo, String>>()
        stack.addLast(root to "0")
        val bounds = Rect()
        while (stack.isNotEmpty() && raw.size < maxVisited) {
            val (node, path) = stack.removeLast()
            node.getBoundsInScreen(bounds)
            raw.add(
                RawNode(
                    path = path,
                    text = node.text?.toString().orEmpty(),
                    desc = node.contentDescription?.toString().orEmpty(),
                    resourceId = node.viewIdResourceName.orEmpty(),
                    className = node.className?.toString().orEmpty(),
                    bounds = intArrayOf(bounds.left, bounds.top, bounds.right, bounds.bottom),
                    clickable = node.isClickable,
                    editable = node.isEditable,
                    enabled = node.isEnabled,
                    focused = node.isFocused,
                    password = node.isPassword,
                    visible = node.isVisibleToUser,
                )
            )
            for (i in node.childCount - 1 downTo 0) {
                node.getChild(i)?.let { stack.addLast(it to "$path/$i") }
            }
        }
        return TreeCompactor.compact(
            raw, root.packageName?.toString(), capturedAtMs, maxNodes,
        )
    }
}

object BitmapFrameEncoder {
    /**
     * Crop (nếu có) -> scale theo policy -> JPEG, đo encodeMs thật vào meta.
     * Không recycle [src] (quyền của caller/screenshot callback); bitmap
     * trung gian tự tạo thì recycle. Chạy trên luồng nền của caller.
     */
    fun encode(
        src: Bitmap,
        seq: Long,
        capturedAtMs: Long = System.currentTimeMillis(),
        crop: RectI? = null,
        targetPixels: Long = EncodePolicies.DEFAULT_TARGET_PIXELS,
        quality: Int = EncodePolicies.DEFAULT_QUALITY,
    ): StoredFrame {
        val startNs = System.nanoTime()
        var work = src
        var owned: Bitmap? = null
        if (crop != null && (crop.left > 0 || crop.top > 0 ||
                crop.width < src.width || crop.height < src.height)
        ) {
            val l = crop.left.coerceIn(0, src.width - 1)
            val t = crop.top.coerceIn(0, src.height - 1)
            val w = crop.width.coerceIn(1, src.width - l)
            val h = crop.height.coerceIn(1, src.height - t)
            owned = Bitmap.createBitmap(src, l, t, w, h)
            work = owned
        }
        val policy = EncodePolicies.choose(work.width, work.height, targetPixels, quality)
        if (policy.scale < 0.99) {
            val scaled = Bitmap.createScaledBitmap(
                work,
                (work.width * policy.scale).toInt().coerceAtLeast(1),
                (work.height * policy.scale).toInt().coerceAtLeast(1),
                true,
            )
            if (owned != null && owned !== scaled) owned.recycle()
            owned = scaled
            work = scaled
        }
        val out = ByteArrayOutputStream()
        work.compress(Bitmap.CompressFormat.JPEG, policy.quality, out)
        val bytes = out.toByteArray()
        val encodeMs = (System.nanoTime() - startNs) / 1_000_000
        val meta = FrameMeta(
            seq = seq,
            capturedAtMs = capturedAtMs,
            width = work.width,
            height = work.height,
            quality = policy.quality,
            scale = policy.scale,
            crop = crop?.toList(),
            encodeMs = encodeMs,
        )
        if (owned != null && owned !== src) owned.recycle()
        return StoredFrame(meta, bytes)
    }
}

/** JSONObject -> Map thuần cho SequenceParser (một lần ở cửa lệnh). */
object JsonBridge {
    fun toMap(obj: JSONObject): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            out[k] = toAny(obj.opt(k))
        }
        return out
    }

    private fun toAny(v: Any?): Any? = when (v) {
        null, JSONObject.NULL -> null
        is JSONObject -> toMap(v)
        is JSONArray -> (0 until v.length()).map { toAny(v.opt(it)) }
        else -> v // String/Number/Boolean giữ nguyên
    }
}
