package vn.motcham.dieukhien.livestream

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.view.Surface
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min

/**
 * Bộ mã hóa H.264 phần cứng, đầu vào là Surface (zero-copy):
 * VirtualDisplay vẽ thẳng vào surface của MediaCodec, không qua
 * Bitmap/ByteBuffer trung gian. Đầu ra Annex-B để trình duyệt
 * WebCodecs giải mã trực tiếp không cần đóng gói MP4.
 *
 * Cấu hình trễ thấp: KEY_LATENCY=1 (API 31+), priority realtime,
 * cấm B-frame (không sắp xếp lại khung), keyframe theo yêu cầu khi
 * client mới vào, màn hình tĩnh thì VirtualDisplay không vẽ lại nên
 * encoder tự giảm nhịp (chỉ lặp khung cũ sau 1 giây để giữ nhịp).
 */
class ScreenEncoder(
    private val stats: LiveStats,
    private val listener: Listener,
) {
    interface Listener {
        /** SPS+PPS Annex-B mới (đầu phiên hoặc sau khi đổi kích thước/xoay màn hình). */
        fun onCodecConfig(configAnnexB: ByteArray, width: Int, height: Int)
        fun onFrame(annexB: ByteArray, isKeyFrame: Boolean, ptsUs: Long)
        fun onEncoderError(message: String)
        /** Encoder đã tạo surface mới sau reconfigure; service gắn lại vào VirtualDisplay. */
        fun onSurfaceReplaced(newSurface: Surface)
    }

    @Volatile private var codec: MediaCodec? = null
    @Volatile private var inputSurface: Surface? = null
    @Volatile private var running = false
    private var outputThread: Thread? = null

    @Volatile var width: Int = 0
        private set
    @Volatile var height: Int = 0
        private set
    @Volatile private var fps: Int = 30
    @Volatile private var bitrateBps: Int = 4_000_000

    @Volatile private var codecConfig: ByteArray? = null
    @Volatile private var lastKeyRequestMs: Long = 0L
    @Volatile private var pendingResize: Pair<Int, Int>? = null

    /** Tạo encoder + surface đầu vào. Ném Exception nếu máy không mã hóa được. */
    fun start(displayWidth: Int, displayHeight: Int, config: LiveConfig): Surface {
        val (w, h) = fitSize(displayWidth, displayHeight, config.maxDimension)
        fps = config.fps
        bitrateBps = config.bitrateBps
        val surface = createCodec(w, h)
        running = true
        outputThread = Thread({ outputLoop() }, "motcham-live-encoder").apply {
            isDaemon = true
            start()
        }
        stats.log("encoder started ${w}x$h fps=$fps bitrate=${bitrateBps / 1000}kbps name=${stats.encoderName}")
        return surface
    }

    fun currentSurface(): Surface? = inputSurface

    /** SPS/PPS hiện tại để phát lại khi server bind xong sau encoder. */
    fun codecConfigSnapshot(): ByteArray? = codecConfig

    fun requestKeyFrame(reason: String) {
        val now = System.currentTimeMillis()
        if (now - lastKeyRequestMs < 400L) return
        lastKeyRequestMs = now
        try {
            codec?.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            })
            stats.log("keyframe requested ($reason)")
        } catch (e: Exception) {
            stats.log("keyframe request failed: ${e.message}")
        }
    }

    fun setBitrate(bps: Int) {
        val clamped = bps.coerceIn(300_000, 12_000_000)
        if (clamped == bitrateBps) return
        bitrateBps = clamped
        stats.currentBitrateBps = clamped
        try {
            codec?.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, clamped)
            })
            stats.log("bitrate -> ${clamped / 1000}kbps")
        } catch (e: Exception) {
            stats.log("setBitrate failed: ${e.message}")
        }
    }

    fun currentBitrateBps(): Int = bitrateBps

    /** Xoay màn hình / đổi kích thước: luồng đầu ra tự thay encoder + surface. */
    fun requestResize(displayWidth: Int, displayHeight: Int, maxDimension: Int) {
        val (w, h) = fitSize(displayWidth, displayHeight, maxDimension)
        if (w == width && h == height) return
        pendingResize = w to h
    }

    fun stop() {
        running = false
        val thread = outputThread
        outputThread = null
        // Đánh thức dequeue bằng cách dừng codec; mọi lỗi ở đây đều nuốt
        // vì phiên đang tắt, quan trọng là không rò surface/codec.
        try { codec?.stop() } catch (e: Exception) { /* đã dừng */ }
        try { thread?.join(1_000L) } catch (e: Exception) { /* bỏ qua */ }
        try { codec?.release() } catch (e: Exception) { /* bỏ qua */ }
        codec = null
        try { inputSurface?.release() } catch (e: Exception) { /* bỏ qua */ }
        inputSurface = null
        stats.log("encoder stopped")
    }

    private fun createCodec(w: Int, h: Int): Surface {
        width = w
        height = h
        stats.encodeWidth = w
        stats.encodeHeight = h
        stats.currentBitrateBps = bitrateBps
        codecConfig = null

        // Thử cấu hình tốt nhất trước, máy nào không nhận thì lùi dần:
        // High+CBR -> High mặc định -> Baseline (không B-frame bẩm sinh).
        val attempts = listOf(
            Attempt(MediaCodecInfo.CodecProfileLevel.AVCProfileHigh, cbr = true),
            Attempt(MediaCodecInfo.CodecProfileLevel.AVCProfileHigh, cbr = false),
            Attempt(MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline, cbr = false),
        )
        var lastError: Exception? = null
        for (attempt in attempts) {
            var candidate: MediaCodec? = null
            try {
                candidate = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                candidate.configure(buildFormat(w, h, attempt), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val surface = candidate.createInputSurface()
                candidate.start()
                codec = candidate
                inputSurface = surface
                stats.encoderName = candidate.name
                return surface
            } catch (e: Exception) {
                lastError = e
                stats.log("encoder attempt profile=${attempt.profile} cbr=${attempt.cbr} failed: ${e.message}")
                try { candidate?.release() } catch (ignored: Exception) { /* bỏ qua */ }
            }
        }
        throw IllegalStateException("Không tạo được bộ mã hóa H.264: ${lastError?.message}", lastError)
    }

    private class Attempt(val profile: Int, val cbr: Boolean)

    private fun buildFormat(w: Int, h: Int, attempt: Attempt): MediaFormat {
        return MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            // Keyframe định kỳ thưa; client mới vào sẽ xin keyframe ngay,
            // không phải chờ chu kỳ này.
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 5)
            setInteger(MediaFormat.KEY_PROFILE, attempt.profile)
            setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel41)
            if (attempt.cbr) {
                setInteger(
                    MediaFormat.KEY_BITRATE_MODE,
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR,
                )
            }
            // Cấm B-frame: khung ra đúng thứ tự vào, không chờ sắp xếp lại.
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            // Ưu tiên thời gian thực (0 = realtime).
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_OPERATING_RATE, fps)
            if (Build.VERSION.SDK_INT >= 31) {
                // KEY_LATENCY=1: encoder giữ tối thiểu khung trong ống.
                setInteger(MediaFormat.KEY_LATENCY, 1)
            }
            // Màn hình tĩnh: chỉ lặp lại khung cũ sau 1s (giữ nhịp cho
            // client biết còn sống), không đốt băng thông 30fps khung giống hệt.
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 1_000_000L)
        }
    }

    private fun outputLoop() {
        val info = MediaCodec.BufferInfo()
        while (running) {
            try {
                pendingResize?.let { (w, h) ->
                    pendingResize = null
                    performResize(w, h)
                }
                val current = codec ?: break
                val index = current.dequeueOutputBuffer(info, 10_000L)
                when {
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        extractConfigFromFormat(current.outputFormat)
                    }
                    index >= 0 -> {
                        try {
                            handleOutputBuffer(current, index, info)
                        } finally {
                            try { current.releaseOutputBuffer(index, false) } catch (e: Exception) { /* bỏ qua */ }
                        }
                    }
                    // INFO_TRY_AGAIN_LATER / INFO_OUTPUT_BUFFERS_CHANGED: vòng lại.
                }
            } catch (e: IllegalStateException) {
                if (running) {
                    stats.log("encoder output error: ${e.message}")
                    listener.onEncoderError("Bộ mã hóa dừng bất ngờ: ${e.message}")
                }
                break
            } catch (e: Exception) {
                if (running) stats.log("encoder loop error: ${e.message}")
                // Lỗi tạm thời: nghỉ ngắn tránh quay vòng đốt CPU.
                try { Thread.sleep(50L) } catch (ignored: InterruptedException) { break }
            }
        }
    }

    private fun performResize(w: Int, h: Int) {
        stats.log("encoder resize ${width}x$height -> ${w}x$h")
        val oldCodec = codec
        val oldSurface = inputSurface
        codec = null
        try { oldCodec?.stop() } catch (e: Exception) { /* bỏ qua */ }
        try { oldCodec?.release() } catch (e: Exception) { /* bỏ qua */ }
        val newSurface = createCodec(w, h)
        listener.onSurfaceReplaced(newSurface)
        try { oldSurface?.release() } catch (e: Exception) { /* bỏ qua */ }
        requestKeyFrame("resize")
    }

    private fun handleOutputBuffer(current: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
        if (info.size <= 0) return
        val buffer: ByteBuffer = current.getOutputBuffer(index) ?: return
        buffer.position(info.offset)
        buffer.limit(info.offset + info.size)
        val bytes = ByteArray(info.size)
        buffer.get(bytes)

        if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
            codecConfig = bytes
            listener.onCodecConfig(bytes, width, height)
            return
        }
        val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
        var frame = bytes
        if (isKey) {
            val config = codecConfig
            if (config != null && !containsNalType(bytes, 7)) {
                // Đảm bảo khung khóa luôn mang SPS/PPS để client vào giữa
                // chừng giải mã được ngay không chờ cấu hình riêng.
                frame = config + bytes
            }
        }
        val nowUs = System.nanoTime() / 1000L
        if (info.presentationTimeUs > 0) {
            stats.noteEncodeDelay((nowUs - info.presentationTimeUs) / 1000.0)
        }
        stats.encodedFrames.incrementAndGet()
        stats.encodedBytes.addAndGet(frame.size.toLong())
        if (isKey) stats.keyFrames.incrementAndGet()
        // Cùng thang nanoTime với LiveStats/LiveServer để trừ ra khoảng cách đúng.
        stats.lastFrameElapsedMs = System.nanoTime() / 1_000_000L
        listener.onFrame(frame, isKey, info.presentationTimeUs)
    }

    private fun extractConfigFromFormat(format: MediaFormat) {
        try {
            val parts = mutableListOf<ByteArray>()
            for (key in listOf("csd-0", "csd-1")) {
                val buf = format.getByteBuffer(key) ?: continue
                val dup = buf.duplicate()
                val raw = ByteArray(dup.remaining())
                dup.get(raw)
                if (raw.isNotEmpty()) parts += ensureStartCode(raw)
            }
            if (parts.isNotEmpty()) {
                val combined = parts.fold(ByteArray(0)) { acc, p -> acc + p }
                codecConfig = combined
                listener.onCodecConfig(combined, width, height)
            }
        } catch (e: Exception) {
            stats.log("extract csd failed: ${e.message}")
        }
    }

    private fun ensureStartCode(raw: ByteArray): ByteArray {
        val hasStart = raw.size >= 4 &&
            raw[0] == 0.toByte() && raw[1] == 0.toByte() &&
            ((raw[2] == 0.toByte() && raw[3] == 1.toByte()) || raw[2] == 1.toByte())
        return if (hasStart) raw else byteArrayOf(0, 0, 0, 1) + raw
    }

    /** Quét các NAL đầu khung tìm loại cần (7 = SPS). */
    private fun containsNalType(data: ByteArray, nalType: Int): Boolean {
        var i = 0
        val limit = min(data.size - 4, 256)
        while (i < limit) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                val headerIndex = when {
                    data[i + 2] == 1.toByte() -> i + 3
                    data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte() -> i + 4
                    else -> -1
                }
                if (headerIndex in 0 until data.size) {
                    if ((data[headerIndex].toInt() and 0x1F) == nalType) return true
                    i = headerIndex + 1
                    continue
                }
            }
            i++
        }
        return false
    }

    companion object {
        /** Thu nhỏ giữ tỉ lệ, cạnh dài <= maxDimension, align 16 cho encoder phần cứng. */
        fun fitSize(displayWidth: Int, displayHeight: Int, maxDimension: Int): Pair<Int, Int> {
            val longest = max(displayWidth, displayHeight).coerceAtLeast(1)
            val scale = if (longest > maxDimension) maxDimension.toDouble() / longest else 1.0
            fun align(value: Double): Int {
                val v = (value.toInt() / 16) * 16
                return v.coerceIn(160, 1920)
            }
            return align(displayWidth * scale) to align(displayHeight * scale)
        }
    }
}
