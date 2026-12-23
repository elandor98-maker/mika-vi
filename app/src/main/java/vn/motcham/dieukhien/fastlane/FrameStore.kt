package vn.motcham.dieukhien.fastlane

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Khung thường trực: chỉ giữ khung MỚI NHẤT (acquireLatest semantics như
 * ImageReader.acquireLatestImage) — khung cũ bị thay thế ngay, không hàng
 * đợi, người đọc chậm không bao giờ nhận khung ôi. Mục tiêu lấy khung
 * <60ms trên máy là NGÂN SÁCH THIẾT KẾ, chưa chứng minh trên thiết bị.
 *
 * Quyền sở hữu bytes: publish chuyển quyền, bên gọi không sửa mảng sau đó;
 * store không copy (copy JPEG toàn màn hình là khâu encode đội thêm).
 */

data class FrameMeta(
    val seq: Long,
    val capturedAtMs: Long,
    val width: Int,
    val height: Int,
    val quality: Int,
    val scale: Double,
    /** Vùng crop so với khung gốc [l,t,r,b]; null = toàn khung. */
    val crop: List<Int>? = null,
    val encodeMs: Long = 0,
)

class StoredFrame(val meta: FrameMeta, val jpeg: ByteArray) {
    fun ageMs(nowMs: Long): Long = (nowMs - meta.capturedAtMs).coerceAtLeast(0)
    fun toJson(nowMs: Long): String {
        val sb = StringBuilder("{\"seq\":${meta.seq},\"age_ms\":${ageMs(nowMs)}")
        sb.append(",\"w\":${meta.width},\"h\":${meta.height}")
        sb.append(",\"bytes\":${jpeg.size},\"q\":${meta.quality}")
        sb.append(",\"encode_ms\":${meta.encodeMs}")
        meta.crop?.let { sb.append(",\"crop\":[").append(it.joinToString(",")).append(']') }
        return sb.append('}').toString()
    }
}

class FrameStore {
    private val latest = AtomicReference<StoredFrame?>(null)
    private val seqGen = AtomicLong(0)
    @Volatile private var published = 0L
    @Volatile private var droppedUnread = 0L

    fun nextSeq(): Long = seqGen.incrementAndGet()

    /**
     * Đẩy khung mới, thay khung cũ. Trả số khung bị thay mà chưa ai đọc
     * (0/1) để đo độ rớt khi producer nhanh hơn consumer.
     */
    fun publish(frame: StoredFrame): Int {
        val old = latest.getAndSet(frame)
        published++
        val dropped = if (old != null && old.meta.seq > lastReadSeq) 1 else 0
        if (dropped == 1) droppedUnread++
        return dropped
    }

    @Volatile private var lastReadSeq: Long = 0L

    /** Khung mới nhất, hoặc null nếu chưa có khung nào. */
    fun acquireLatest(): StoredFrame? {
        val f = latest.get()
        if (f != null) lastReadSeq = max(lastReadSeq, f.meta.seq)
        return f
    }

    /**
     * Chỉ trả khung khi mới hơn [sinceSeq] (consumer giữ seq lần đọc trước);
     * không có khung mới -> null ngay, không chờ, không trả khung cũ.
     */
    fun acquireLatest(sinceSeq: Long): StoredFrame? {
        val f = latest.get() ?: return null
        if (f.meta.seq <= sinceSeq) return null
        lastReadSeq = max(lastReadSeq, f.meta.seq)
        return f
    }

    fun latestSeq(): Long = latest.get()?.meta?.seq ?: 0L
    fun publishedCount(): Long = published
    fun droppedUnreadCount(): Long = droppedUnread

    /** Khung còn tươi trong [maxAgeMs] không (vd 200ms cho live view). */
    fun isFresh(nowMs: Long, maxAgeMs: Long): Boolean {
        val f = latest.get() ?: return false
        return f.ageMs(nowMs) <= maxAgeMs
    }

    fun clear() {
        latest.set(null)
    }
}

/** Hình chữ nhật nguyên [l,t,r,b) cho vùng thay đổi/crop. */
data class RectI(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val area: Long get() = width.toLong() * height.toLong()
    fun toList(): List<Int> = listOf(left, top, right, bottom)

    /** Nới ra [pad] px, kẹp trong khung, căn lưới [align] (JPEG MCU 16). */
    fun padded(pad: Int, frameW: Int, frameH: Int, align: Int = 16): RectI {
        var l = (left - pad).coerceIn(0, frameW)
        var t = (top - pad).coerceIn(0, frameH)
        var r = (right + pad).coerceIn(0, frameW)
        var b = (bottom + pad).coerceIn(0, frameH)
        if (align > 1) {
            l = (l / align) * align
            t = (t / align) * align
            r = min(frameW, ((r + align - 1) / align) * align)
            b = min(frameH, ((b + align - 1) / align) * align)
        }
        return RectI(l, t, max(r, l), max(b, t))
    }
}

data class FrameDiffResult(
    /** null = không đổi (dưới ngưỡng). */
    val bounds: RectI?,
    val changedRatio: Double,
    val sampledPixels: Int,
)

object FrameDiff {
    /**
     * So hai mảng pixel ARGB cùng kích thước, lấy mẫu bước [stride] để rẻ
     * (stride 4 = 1/16 pixel). Pixel "đổi" khi kênh màu lệch > [threshold].
     * Trả bounding box vùng đổi + tỉ lệ đổi trên mẫu.
     */
    fun diff(
        prev: IntArray, cur: IntArray, width: Int, height: Int,
        stride: Int = 4, threshold: Int = 24,
    ): FrameDiffResult {
        require(width > 0 && height > 0) { "kích thước khung không hợp lệ" }
        require(prev.size >= width * height && cur.size >= width * height) {
            "mảng pixel nhỏ hơn width*height"
        }
        val step = stride.coerceIn(1, 16)
        var minX = width; var minY = height; var maxX = -1; var maxY = -1
        var changed = 0; var sampled = 0
        var y = 0
        while (y < height) {
            val row = y * width
            var x = 0
            while (x < width) {
                sampled++
                if (pixelChanged(prev[row + x], cur[row + x], threshold)) {
                    changed++
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
                x += step
            }
            y += step
        }
        if (changed == 0) return FrameDiffResult(null, 0.0, sampled)
        // Nới box tới hết ô mẫu cuối để không cắt mất phần đổi giữa hai mẫu.
        val bounds = RectI(
            minX, minY,
            min(width, maxX + step), min(height, maxY + step),
        )
        return FrameDiffResult(bounds, changed.toDouble() / sampled, sampled)
    }

    private fun pixelChanged(a: Int, b: Int, threshold: Int): Boolean {
        if (a == b) return false
        val dr = abs(((a shr 16) and 0xFF) - ((b shr 16) and 0xFF))
        if (dr > threshold) return true
        val dg = abs(((a shr 8) and 0xFF) - ((b shr 8) and 0xFF))
        if (dg > threshold) return true
        val db = abs((a and 0xFF) - (b and 0xFF))
        return db > threshold
    }

    /**
     * Quyết định crop: vùng đổi nhỏ -> chỉ encode vùng đó (pad+align);
     * đổi gần hết màn hình -> toàn khung (crop không còn lợi, thêm phức tạp
     * phía nhận). Không đổi -> null (khỏi gửi khung).
     */
    fun cropFor(
        diff: FrameDiffResult, frameW: Int, frameH: Int,
        fullFrameRatio: Double = 0.6, pad: Int = 16,
    ): RectI? {
        val b = diff.bounds ?: return null
        if (diff.changedRatio >= fullFrameRatio) return RectI(0, 0, frameW, frameH)
        val crop = b.padded(pad, frameW, frameH)
        // Crop còn >=90% diện tích thì gửi toàn khung cho đơn giản.
        return if (crop.area >= frameW.toLong() * frameH * 9 / 10) {
            RectI(0, 0, frameW, frameH)
        } else crop
    }
}

data class EncodePolicy(val scale: Double, val quality: Int, val estPixels: Long)

/**
 * Chính sách scale/quality theo ngân sách pixel: encode JPEG chi phí tỉ lệ
 * số pixel, nên kẹp pixel đích thay vì kẹp scale mù theo máy. Mặc định
 * đích ~0.35MP (vd 1080x2400 -> scale ~0.37, ~400x888) quality 55: đủ đọc
 * chữ lớn/nút bấm, nhẹ cho mạng + encode. Cần chữ nhỏ thì caller nâng
 * [targetPixels] có chủ đích. Số ms thật phải đo trên máy (StepTimer ENCODE).
 */
object EncodePolicies {
    const val DEFAULT_TARGET_PIXELS = 350_000L
    const val DEFAULT_QUALITY = 55

    fun choose(
        width: Int, height: Int,
        targetPixels: Long = DEFAULT_TARGET_PIXELS,
        quality: Int = DEFAULT_QUALITY,
        maxScale: Double = 1.0,
    ): EncodePolicy {
        require(width > 0 && height > 0) { "kích thước khung không hợp lệ" }
        val pixels = width.toLong() * height.toLong()
        val target = targetPixels.coerceIn(10_000, 4_000_000)
        val scale = if (pixels <= target) {
            maxScale.coerceIn(0.1, 1.0)
        } else {
            sqrt(target.toDouble() / pixels.toDouble()).coerceIn(0.1, maxScale.coerceIn(0.1, 1.0))
        }
        val est = (width * scale).toLong() * (height * scale).toLong()
        return EncodePolicy(scale, quality.coerceIn(10, 95), est)
    }

    /** Vùng crop thì tính pixel trên vùng crop, không phải toàn khung. */
    fun chooseForCrop(
        crop: RectI, targetPixels: Long = DEFAULT_TARGET_PIXELS,
        quality: Int = DEFAULT_QUALITY,
    ): EncodePolicy = choose(crop.width.coerceAtLeast(1), crop.height.coerceAtLeast(1),
        targetPixels, quality)
}
