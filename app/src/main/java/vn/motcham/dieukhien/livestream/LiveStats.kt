package vn.motcham.dieukhien.livestream

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

/**
 * Số liệu + nhật ký mốc thời gian của một phiên live.
 * Chỉ chứa số đếm và sự kiện kỹ thuật, không chứa nội dung màn hình,
 * không chứa PIN/token. Nhật ký vòng 60 dòng để live_status trả về
 * đối chiếu khi đo độ trễ / tìm nguyên nhân đứng hình.
 */
class LiveStats(private val startedElapsedMs: Long) {

    val encodedFrames = AtomicLong(0)
    val encodedBytes = AtomicLong(0)
    val keyFrames = AtomicLong(0)
    val droppedFrames = AtomicLong(0)
    val sentFrames = AtomicLong(0)
    val sentBytes = AtomicLong(0)
    val authFailures = AtomicLong(0)
    val clientsServed = AtomicLong(0)

    @Volatile var encodeWidth: Int = 0
    @Volatile var encodeHeight: Int = 0
    @Volatile var currentBitrateBps: Int = 0
    @Volatile var encoderName: String = ""
    /** Trễ mã hóa ước tính: lúc lấy được khung ra khỏi MediaCodec trừ PTS của khung. */
    @Volatile var encodeDelayMsEma: Double = 0.0
    /** Thời gian ghi socket trung bình mỗi khung (ms), EMA. */
    @Volatile var socketWriteMsEma: Double = 0.0
    @Volatile var lastFrameElapsedMs: Long = 0L

    private val logLock = Any()
    private val logLines = ArrayDeque<String>()

    fun log(event: String) {
        val t = System.currentTimeMillis()
        synchronized(logLock) {
            logLines.addLast("$t $event")
            while (logLines.size > 60) logLines.removeFirst()
        }
    }

    fun noteEncodeDelay(ms: Double) {
        if (ms < 0.0 || ms > 5_000.0) return
        encodeDelayMsEma = if (encodeDelayMsEma == 0.0) ms else encodeDelayMsEma * 0.9 + ms * 0.1
    }

    fun noteSocketWrite(ms: Double) {
        if (ms < 0.0 || ms > 10_000.0) return
        socketWriteMsEma = if (socketWriteMsEma == 0.0) ms else socketWriteMsEma * 0.9 + ms * 0.1
    }

    fun toJson(nowElapsedMs: Long, activeClients: Int): JSONObject {
        val uptimeMs = (nowElapsedMs - startedElapsedMs).coerceAtLeast(0L)
        val frames = encodedFrames.get()
        return JSONObject().apply {
            put("uptime_ms", uptimeMs)
            put("active_clients", activeClients)
            put("clients_served", clientsServed.get())
            put("encode_width", encodeWidth)
            put("encode_height", encodeHeight)
            put("encoder", encoderName)
            put("current_bitrate_kbps", currentBitrateBps / 1000)
            put("encoded_frames", frames)
            put("encoded_kb", encodedBytes.get() / 1024L)
            put("key_frames", keyFrames.get())
            put("dropped_frames", droppedFrames.get())
            put("sent_frames", sentFrames.get())
            put("sent_kb", sentBytes.get() / 1024L)
            put("auth_failures", authFailures.get())
            put("avg_encoded_fps", if (uptimeMs > 0) frames * 1000.0 / uptimeMs else 0.0)
            put("encode_delay_ms_est", encodeDelayMsEma)
            put("socket_write_ms_avg", socketWriteMsEma)
            put(
                "ms_since_last_frame",
                if (lastFrameElapsedMs == 0L) -1L else nowElapsedMs - lastFrameElapsedMs,
            )
            put("log_tail", JSONArray().apply {
                synchronized(logLock) { logLines.forEach { put(it) } }
            })
        }
    }
}
