package vn.motcham.dieukhien.livestream

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Đường truyền chính qua relay (anh chốt 22:00): điện thoại tự nối RA
 * ngoài bằng một WebSocket riêng tới relay trên mọi Wi-Fi/4G — không mở
 * cổng nghe, không phụ thuộc Wi-Fi nhà, không giành đường điều khiển
 * chính (kết nối riêng, video nghẽn không chặn lệnh).
 *
 * Hợp đồng phía relay worker (coordinator triển khai, xem báo cáo C):
 *  - Điện thoại nối wss://<relay>/live-phone, header x-relay-key +
 *    x-live-session. Người xem mở https://<relay>/live (chứng chỉ thật
 *    nên WebCodecs chạy ngay, không cảnh báo tự ký), POST /live/auth,
 *    POST /live/stop, WS /live/ws?s=<session>.
 *  - Relay chuyển tiếp: POST auth/stop thành tin text
 *    {type:"http_auth"|"http_stop", req, ...} cho điện thoại và chờ
 *    {type:"http_auth_result"|"http_stop_result", req, ...} trả HTTP.
 *    Người xem WS: relay báo {type:"viewer_joined"|"viewer_left", viewer}
 *    và bọc tin của người xem thành {type:"viewer_msg", viewer, data}.
 *  - Điện thoại gửi: binary LiveWire (relay phát cho người xem ĐÃ xác
 *    thực), text {type:"to_viewer", viewer, data},
 *    {type:"broadcast", data}, {type:"viewer_authed", viewer} (relay
 *    bắt đầu phát binary cho người xem đó).
 *  - Điện thoại rớt relay: relay đóng các WS người xem; trang xem hiện
 *    nút Nối lại. PIN/token luôn kiểm trên điện thoại (LiveAuthGate).
 *
 * Độ trễ qua relay/4G phụ thuộc mạng, KHÔNG hứa <200ms như xem thẳng
 * trong nhà. Mất mạng: tự nối lại trong 60 giây; quá hạn thì báo
 * onRelayDownFinal để service dừng stream sạch — việc nền khác trên
 * máy không bị đụng tới.
 */
class LiveRelayClient(
    private val config: LiveConfig,
    private val stats: LiveStats,
    private val authGate: LiveAuthGate,
    private val relayWsUrl: String,
    private val relayKey: String,
    private val sessionId: String,
    private val callbacks: Callbacks,
) {
    interface Callbacks {
        fun onViewerJoined(activeViewers: Int)
        fun onViewerLeft(activeViewers: Int)
        fun onStopRequested(source: String)
        fun onKeyframeRequested(reason: String)
        fun onClientFeedback(decodeQueue: Int)
        fun onRelayState(state: String)
        fun onRelayDownFinal(reason: String)
    }

    @Volatile var state: String = STATE_CONNECTING
        private set
    @Volatile var everHadViewer: Boolean = false
        private set
    @Volatile var lastViewerLeftNanoMs: Long = 0L
        private set
    @Volatile var lastFeedbackDecodeQueue: Int = 0
        private set
    @Volatile var lastFeedbackNanoMs: Long = 0L
        private set
    @Volatile private var videoWidth = 0
    @Volatile private var videoHeight = 0

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    @Volatile private var socket: WebSocket? = null
    private val closedByUs = AtomicBoolean(false)
    private val reconnectLoopRunning = AtomicBoolean(false)
    private val viewers = ConcurrentHashMap<String, Boolean>() // viewerId -> đã xác thực
    @Volatile private var lastConfigWire: ByteArray? = null
    @Volatile private var awaitingKeyFrame = true
    @Volatile private var firstFailureNanoMs = 0L

    fun activeViewers(): Int = viewers.values.count { it }
    fun queueBytes(): Long = socket?.queueSize() ?: 0L
    fun isConnected(): Boolean = state == STATE_CONNECTED

    fun start() {
        connect()
        Thread({ statsLoop() }, "motcham-live-relay-stats").apply { isDaemon = true; start() }
    }

    fun close() {
        closedByUs.set(true)
        state = STATE_CLOSED
        try { socket?.close(1000, "live session ended") } catch (e: Exception) { /* bỏ qua */ }
        socket = null
        viewers.clear()
    }

    fun broadcastConfigWire(wire: ByteArray, width: Int, height: Int) {
        videoWidth = width
        videoHeight = height
        lastConfigWire = wire
        awaitingKeyFrame = true
        sendBinary(wire, isFrame = false)
        stats.log("relay codec config ${width}x$height")
    }

    fun broadcastFrameWire(wire: ByteArray, isKeyFrame: Boolean) {
        if (!isConnected() || activeViewers() == 0) return
        if (awaitingKeyFrame && !isKeyFrame) return
        val queued = queueBytes()
        if (!isKeyFrame && queued > MAX_QUEUE_BYTES) {
            // Mạng yếu: thả khung thường thay vì tích trễ trong hàng đợi.
            stats.droppedFrames.incrementAndGet()
            if (!awaitingKeyFrame) {
                awaitingKeyFrame = true
                callbacks.onKeyframeRequested("relay congested")
            }
            return
        }
        if (isKeyFrame) awaitingKeyFrame = false
        sendBinary(wire, isFrame = true)
    }

    private fun sendBinary(wire: ByteArray, isFrame: Boolean) {
        val ws = socket ?: return
        val ok = try {
            ws.send(ByteString.of(*wire))
        } catch (e: Exception) {
            false
        }
        if (ok && isFrame) {
            stats.sentFrames.incrementAndGet()
            stats.sentBytes.addAndGet(wire.size.toLong())
        } else if (!ok && isFrame) {
            stats.droppedFrames.incrementAndGet()
            awaitingKeyFrame = true
        }
    }

    private fun sendText(json: JSONObject) {
        try {
            socket?.send(json.toString())
        } catch (e: Exception) { /* rớt mạng, vòng nối lại xử lý */ }
    }

    private fun connect() {
        if (closedByUs.get()) return
        val request = Request.Builder()
            .url(relayWsUrl)
            .header("x-relay-key", relayKey)
            .header("x-live-session", sessionId)
            .build()
        socket = http.newWebSocket(request, listener)
    }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (webSocket !== socket) return
            state = STATE_CONNECTED
            firstFailureNanoMs = 0L
            stats.log("relay connected $relayWsUrl")
            callbacks.onRelayState(state)
            sendText(
                JSONObject().put("type", "live_hello")
                    .put("session_id", sessionId)
                    .put("width", videoWidth).put("height", videoHeight)
                    .put("max_clients", config.maxClients),
            )
            lastConfigWire?.let { sendBinary(it, isFrame = false) }
            awaitingKeyFrame = true
            callbacks.onKeyframeRequested("relay connected")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (webSocket !== socket) return
            handleRelayText(text)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (webSocket !== socket) return
            onDisconnected("relay đóng kết nối ($code $reason)")
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (webSocket !== socket) return
            onDisconnected("mất kết nối relay: ${t.message}")
        }
    }

    private fun onDisconnected(reason: String) {
        if (closedByUs.get()) return
        val hadViewers = activeViewers()
        viewers.clear()
        if (hadViewers > 0) {
            lastViewerLeftNanoMs = System.nanoTime() / 1_000_000L
            callbacks.onViewerLeft(0)
        }
        val now = System.nanoTime() / 1_000_000L
        if (firstFailureNanoMs == 0L) firstFailureNanoMs = now
        if (now - firstFailureNanoMs > RECONNECT_WINDOW_MS) {
            state = STATE_DOWN
            stats.log("relay down final: $reason")
            callbacks.onRelayState(state)
            callbacks.onRelayDownFinal(reason)
            return
        }
        state = STATE_RECONNECTING
        callbacks.onRelayState(state)
        stats.log("relay reconnecting: $reason")
        if (!reconnectLoopRunning.compareAndSet(false, true)) return
        Thread({
            var backoffMs = 1_000L
            while (!closedByUs.get() && state == STATE_RECONNECTING) {
                try {
                    Thread.sleep(backoffMs)
                } catch (e: InterruptedException) {
                    break
                }
                if (closedByUs.get()) break
                val elapsed = System.nanoTime() / 1_000_000L - firstFailureNanoMs
                if (elapsed > RECONNECT_WINDOW_MS) {
                    state = STATE_DOWN
                    callbacks.onRelayState(state)
                    callbacks.onRelayDownFinal(reason)
                    break
                }
                connect()
                // Chờ kết quả nối: onOpen đổi state, onFailure gọi lại
                // onDisconnected (firstFailure giữ nguyên mốc đầu).
                var waited = 0L
                while (!closedByUs.get() && state == STATE_RECONNECTING && waited < 12_000L) {
                    try { Thread.sleep(250L) } catch (e: InterruptedException) { break }
                    waited += 250L
                }
                backoffMs = minOf(backoffMs * 2, 10_000L)
            }
            reconnectLoopRunning.set(false)
        }, "motcham-live-relay-reconnect").apply { isDaemon = true; start() }
    }

    private fun handleRelayText(text: String) {
        val json = try {
            JSONObject(text)
        } catch (e: Exception) {
            return
        }
        when (json.optString("type")) {
            "http_auth" -> {
                val req = json.optString("req")
                when (val result = authGate.tryAuth(json.optString("pin"), json.optString("token"))) {
                    is LiveAuthGate.Result.Ok -> sendText(
                        JSONObject().put("type", "http_auth_result").put("req", req)
                            .put("ok", true).put("status", 200)
                            .put("session", result.session)
                            .put("width", videoWidth).put("height", videoHeight),
                    )
                    is LiveAuthGate.Result.Locked -> sendText(
                        JSONObject().put("type", "http_auth_result").put("req", req)
                            .put("ok", false).put("status", 429)
                            .put("error", "Nhập sai PIN quá nhiều lần. Chờ ${result.retryAfterSeconds} giây rồi thử lại."),
                    )
                    is LiveAuthGate.Result.TooManySessions -> sendText(
                        JSONObject().put("type", "http_auth_result").put("req", req)
                            .put("ok", false).put("status", 429)
                            .put("error", "Đã đủ số người xem cho phép."),
                    )
                    is LiveAuthGate.Result.Wrong -> sendText(
                        JSONObject().put("type", "http_auth_result").put("req", req)
                            .put("ok", false).put("status", 401)
                            .put("error", "PIN không đúng."),
                    )
                }
            }
            "http_stop" -> {
                val req = json.optString("req")
                val ok = authGate.validSession(json.optString("session"))
                sendText(
                    JSONObject().put("type", "http_stop_result").put("req", req)
                        .put("ok", ok).put("status", if (ok) 200 else 401),
                )
                if (ok) callbacks.onStopRequested("relay-web")
            }
            "viewer_joined" -> {
                val viewer = json.optString("viewer")
                if (viewer.isNotEmpty()) viewers.putIfAbsent(viewer, false)
            }
            "viewer_left" -> {
                val viewer = json.optString("viewer")
                val wasAuthed = viewers.remove(viewer) == true
                if (wasAuthed) {
                    lastViewerLeftNanoMs = System.nanoTime() / 1_000_000L
                    callbacks.onViewerLeft(activeViewers())
                }
            }
            "viewer_msg" -> {
                val viewer = json.optString("viewer")
                val data = json.optJSONObject("data") ?: return
                if (viewer.isNotEmpty()) handleViewerMessage(viewer, data)
            }
        }
    }

    private fun handleViewerMessage(viewer: String, data: JSONObject) {
        when (data.optString("type")) {
            "auth_session" -> {
                if (authGate.validSession(data.optString("session"))) {
                    markViewerAuthed(viewer)
                } else {
                    sendToViewer(
                        viewer,
                        JSONObject().put("type", "auth_error")
                            .put("error", "Phiên xem đã hết hạn, hãy nhập lại PIN."),
                    )
                }
            }
            "auth" -> {
                // Đường dự phòng nếu worker không làm POST /live/auth:
                // người xem gửi PIN thẳng qua WS, điện thoại vẫn là nơi kiểm.
                when (val result = authGate.tryAuth(data.optString("pin"), data.optString("token"))) {
                    is LiveAuthGate.Result.Ok -> {
                        sendToViewer(
                            viewer,
                            JSONObject().put("type", "auth_ok").put("session", result.session),
                        )
                        markViewerAuthed(viewer)
                    }
                    else -> sendToViewer(
                        viewer,
                        JSONObject().put("type", "auth_error").put("error", "PIN không đúng hoặc đang bị khóa."),
                    )
                }
            }
            "ping" -> sendToViewer(
                viewer,
                JSONObject().put("type", "pong")
                    .put("t0", data.optDouble("t0", 0.0))
                    .put("server_nano", System.nanoTime()),
            )
            "keyframe" -> {
                awaitingKeyFrame = true
                callbacks.onKeyframeRequested("relay viewer request")
            }
            "feedback" -> {
                lastFeedbackDecodeQueue = data.optInt("decode_queue", 0).coerceIn(0, 100)
                lastFeedbackNanoMs = System.nanoTime() / 1_000_000L
                callbacks.onClientFeedback(lastFeedbackDecodeQueue)
            }
            "stop" -> if (viewers[viewer] == true) callbacks.onStopRequested("relay-web-ws")
        }
    }

    private fun markViewerAuthed(viewer: String) {
        if (activeViewers() >= config.maxClients && viewers[viewer] != true) {
            sendToViewer(
                viewer,
                JSONObject().put("type", "auth_error")
                    .put("error", "Đã đủ số người xem cho phép."),
            )
            return
        }
        viewers[viewer] = true
        everHadViewer = true
        stats.clientsServed.incrementAndGet()
        sendText(JSONObject().put("type", "viewer_authed").put("viewer", viewer))
        sendToViewer(
            viewer,
            JSONObject().put("type", "hello")
                .put("width", videoWidth).put("height", videoHeight)
                .put("server_nano", System.nanoTime()),
        )
        lastConfigWire?.let { sendBinary(it, isFrame = false) }
        awaitingKeyFrame = true
        callbacks.onKeyframeRequested("relay viewer joined")
        stats.log("relay viewer authed active=${activeViewers()}")
        callbacks.onViewerJoined(activeViewers())
    }

    private fun sendToViewer(viewer: String, data: JSONObject) {
        sendText(JSONObject().put("type", "to_viewer").put("viewer", viewer).put("data", data))
    }

    private fun statsLoop() {
        while (!closedByUs.get()) {
            try {
                Thread.sleep(1_000L)
            } catch (e: InterruptedException) {
                break
            }
            if (!isConnected() || activeViewers() == 0) continue
            val data = JSONObject()
                .put("type", "stats")
                .put("clients", activeViewers())
                .put("width", videoWidth)
                .put("height", videoHeight)
                .put("bitrate_kbps", stats.currentBitrateBps / 1000)
                .put("dropped", stats.droppedFrames.get())
                .put("encode_delay_ms", stats.encodeDelayMsEma)
                .put("server_nano", System.nanoTime())
            sendText(JSONObject().put("type", "broadcast").put("data", data))
        }
    }

    companion object {
        const val STATE_CONNECTING = "connecting"
        const val STATE_CONNECTED = "connected"
        const val STATE_RECONNECTING = "reconnecting"
        const val STATE_DOWN = "down"
        const val STATE_CLOSED = "closed"
        private const val MAX_QUEUE_BYTES = 512_000L
        private const val RECONNECT_WINDOW_MS = 60_000L
    }
}
