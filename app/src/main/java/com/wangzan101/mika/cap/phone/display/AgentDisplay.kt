package com.wangzan101.mika.cap.phone.display

import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.wangzan101.mika.shell.IMikaShell
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream

/**
 * Agent 专用的虚拟屏。画面输出到本进程的 ImageReader,截图不依赖无障碍截图接口。
 * 帧处理限速到 ≤10 帧/秒:来帧时若离上次处理不足 100ms 就延后到期再取最新一帧,
 * 期间旧帧由 acquireLatestImage 丢弃。
 */
class AgentDisplay(
    private val shell: IMikaShell,
    private val bufferWidth: Int,
    private val bufferHeight: Int,
    dpi: Int,
    private val displayManager: DisplayManager,
) {
    private val thread = HandlerThread("agent-display").apply { start() }
    private val handler = Handler(thread.looper)
    private val reader = ImageReader.newInstance(bufferWidth, bufferHeight, PixelFormat.RGBA_8888, 2)

    val displayId: Int

    // ImageReader 始终是建屏时的物理尺寸;应用的逻辑坐标随虚拟屏旋转,与主屏的方向无关。
    private val geometry get() = DisplayFrameGeometry(bufferWidth, bufferHeight,
        displayManager.getDisplay(displayId)?.rotation ?: Surface.ROTATION_0)
    val width: Int get() = geometry.width
    val height: Int get() = geometry.height

    private val _frames = MutableStateFlow<Bitmap?>(null)
    /** 实时画面:限速 ≤10 帧/秒,缩到短边 ≤360。 */
    val frames: StateFlow<Bitmap?> = _frames.asStateFlow()

    private val frameLock = Any()
    private var fullFrame: Bitmap? = null // 带行填充的整帧,宽 = rowStride / pixelStride
    private var hasFrame = false
    private var frameGeometry = DisplayFrameGeometry(bufferWidth, bufferHeight, Surface.ROTATION_0)
    private var lastProcessedAt = 0L
    private var pending = false
    /** 虚拟屏生产者的单调时钟纳秒时间戳，与整帧和缩略帧一起在 frameLock 下发布。 */
    private var frameTimestampNanos = 0L
    @Volatile private var released = false

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    private val process = Runnable {
        pending = false
        lastProcessedAt = SystemClock.uptimeMillis()
        processLatest()
    }

    init {
        val id = try {
            shell.createDisplay(reader.surface, bufferWidth, bufferHeight, dpi)
        } catch (t: Throwable) {
            closeLocal()
            throw t
        }
        if (id < 0) {
            closeLocal()
            throw IllegalStateException("createDisplay failed")
        }
        displayId = id
        reader.setOnImageAvailableListener({ schedule() }, handler)
        // 建屏期间可能已经有帧排进来;先有正确的屏号,再处理这些帧。
        handler.post { schedule() }
    }

    private fun schedule() {
        if (pending || released) return
        pending = true
        val wait = lastProcessedAt + FRAME_INTERVAL_MS - SystemClock.uptimeMillis()
        if (wait > 0) handler.postDelayed(process, wait) else handler.post(process)
    }

    private fun processLatest() {
        if (released) return
        val image = try {
            reader.acquireLatestImage()
        } catch (t: Throwable) {
            // 没拿到新帧时沿用现有null/新鲜度保护;留下取帧失败证据,不把旧帧当新帧。
            Log.w(TAG, "acquireLatestImage failed: ${t.javaClass.simpleName}", t)
            null
        } ?: return
        try {
            val plane = image.planes[0]
            val strideWidth = plane.rowStride / plane.pixelStride
            val capturedGeometry = geometry
            synchronized(frameLock) {
                var bmp = fullFrame
                if (bmp == null || bmp.width != strideWidth) {
                    bmp?.recycle()
                    bmp = Bitmap.createBitmap(strideWidth, bufferHeight, Bitmap.Config.ARGB_8888)
                    fullFrame = bmp
                }
                bmp!!.copyPixelsFromBuffer(plane.buffer.rewind())
                hasFrame = true
                // 限速或线程调度会延后消费，不能把复制位图的时刻记成帧时刻。
                frameTimestampNanos = image.timestamp
                frameGeometry = capturedGeometry
                _frames.value = uprightDisplayFrame(bmp, capturedGeometry, capturedGeometry.previewWidth(PREVIEW_SHORT_SIDE), paint)
            }
        } finally {
            image.close()
        }
    }

    /** 最新一帧的整幅 PNG;还没收到画面时返回 null。 */
    fun latestFramePng(): ByteArray? {
        val crop = latestFrameBitmap() ?: return null
        return try {
            ByteArrayOutputStream().also { crop.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        } finally {
            crop.recycle()
        }
    }

    /**
     * Ảnh buộc phải nhìn gửi model (quy trình Astra 23/12): crop vùng cần (tọa độ
     * khung đã dựng thẳng, kẹp trong khung; vùng rỗng/không giao khung trả null),
     * thu cạnh dài tối đa [maxLongSide], nén JPEG [quality]. Tránh mã hoá PNG full
     * rồi phía model lại giải mã thu nhỏ. Caller cần chính xác từng pixel (OCR,
     * hash so khung, test) vẫn dùng [latestFramePng]/[latestFrameBitmap].
     * Log PhongAI-Latency: byte khung thô (rộng×cao×4) trước → byte JPEG sau.
     */
    fun latestFrameModelJpeg(
        crop: Rect? = null,
        maxLongSide: Int = MODEL_MAX_LONG_SIDE,
        quality: Int = MODEL_JPEG_QUALITY,
    ): ByteArray? {
        val frame = latestFrameBitmap() ?: return null
        val started = SystemClock.uptimeMillis()
        var cropped: Bitmap? = null
        var scaled: Bitmap? = null
        try {
            val region = if (crop == null) Rect(0, 0, frame.width, frame.height) else Rect(crop).apply {
                if (!intersect(0, 0, frame.width, frame.height) || isEmpty) return null
            }
            val croppedBmp = if (region.width() == frame.width && region.height() == frame.height) frame
                else Bitmap.createBitmap(frame, region.left, region.top, region.width(), region.height())
            cropped = croppedBmp
            val longSide = maxOf(croppedBmp.width, croppedBmp.height)
            val scaledBmp = if (longSide <= maxLongSide) croppedBmp else {
                val f = maxLongSide.toFloat() / longSide
                Bitmap.createScaledBitmap(
                    croppedBmp,
                    (croppedBmp.width * f).toInt().coerceAtLeast(1),
                    (croppedBmp.height * f).toInt().coerceAtLeast(1),
                    true,
                )
            }
            scaled = scaledBmp
            val jpeg = ByteArrayOutputStream().also {
                scaledBmp.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(1, 100), it)
            }.toByteArray()
            Log.i(
                LATENCY_TAG,
                "model-jpeg rawBytes=${frame.width.toLong() * frame.height * 4} jpegBytes=${jpeg.size} " +
                    "crop=${region.width()}x${region.height()} out=${scaledBmp.width}x${scaledBmp.height} " +
                    "q=$quality ${SystemClock.uptimeMillis() - started}ms",
            )
            return jpeg
        } finally {
            if (scaled != null && scaled !== cropped) scaled.recycle()
            if (cropped != null && cropped !== frame) cropped.recycle()
            frame.recycle()
        }
    }

    /** 最新已发布帧的单调时钟纳秒时间戳。 */
    fun lastFrameAt(): Long? = synchronized(frameLock) {
        frameTimestampNanos.takeIf { !released && it > 0 }
    }

    /** OCR 使用原始尺寸的画面副本，避免 PNG 编码和解码；调用方负责 recycle。 */
    fun latestFrameBitmap(): Bitmap? = synchronized(frameLock) {
        val bmp = fullFrame
        if (!hasFrame || bmp == null) null else uprightDisplayFrame(bmp, frameGeometry, paint = paint)
    }

    fun release() {
        if (released) return
        released = true
        runCatching { shell.releaseDisplay(displayId) }
        closeLocal()
        _frames.value = null
    }

    private fun closeLocal() {
        released = true
        handler.removeCallbacksAndMessages(null)
        // 在帧线程上收尾,避免与正在处理的帧并发
        handler.post {
            reader.close()
            synchronized(frameLock) {
                fullFrame?.recycle()
                fullFrame = null
                hasFrame = false
            }
        }
        thread.quitSafely()
    }

    private companion object {
        const val TAG = "AgentDisplay"
        const val LATENCY_TAG = "PhongAI-Latency"
        const val MODEL_MAX_LONG_SIDE = 960
        const val MODEL_JPEG_QUALITY = 70
        const val PREVIEW_SHORT_SIDE = 360
        const val FRAME_INTERVAL_MS = 100L
    }
}
