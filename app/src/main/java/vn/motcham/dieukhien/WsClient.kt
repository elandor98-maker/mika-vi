package vn.motcham.dieukhien

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import vn.motcham.dieukhien.bgdisplay.BgCommands
import vn.motcham.dieukhien.jobqueue.JobQueueEngine
import vn.motcham.dieukhien.tcpforward.TcpForwardProtocol
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * WebSocket CLIENT chủ động nối ra ngoài tới Muse qua relay
 * (wss://mot-cham-relay.haohao-chat.workers.dev/phone, khóa gửi qua
 * header x-relay-key — không để khóa trong URL), chạy trên Wi-Fi lẫn
 * 4G/5G, không cần Tailscale. Không mở cổng nghe trên điện thoại.
 * Địa chỉ dự phòng ws:// cũ giữ nguyên cách cũ (khóa ở ?key=).
 *
 * Hợp đồng không đổi: nối xong gửi hello kèm khóa; máy chủ trả hello_ok
 * mới tính là đã nối và CHỈ khi đó mới thực thi lệnh — cmd đến trước
 * hello_ok bị bỏ qua. Ngoại lệ duy nhất: ping JSON thăm dò hiện diện
 * luôn được trả pong (kể cả trước hello_ok), kèm gửi lại hello nếu
 * chưa xác thực — điện thoại nối relay trước VM thì hello đầu bị relay
 * bỏ vì phía VM chưa có mặt, không gửi lại là không bao giờ có hello_ok.
 * Lệnh {id,cmd,args} -> trả {id,ok,result,ms}.
 */
class WsClient(
    private val context: Context,
    private val executor: CommandExecutor,
    private val listener: Listener,
    private val jobEngine: JobQueueEngine? = null
) {
    interface Listener {
        fun onAuthenticated()
        fun onDisconnected(reason: String)
    }

    private val http = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // WebSocket sống lâu
        .pingInterval(10, TimeUnit.SECONDS)    // ping/pong giữ kết nối 10s, rớt phát hiện nhanh
        .retryOnConnectionFailure(true)
        .build()

    // Lệnh chạy tuần tự trên một luồng riêng: sequence dài không chặn ping/pong.
    private val commandThread = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "mot-cham-commands").apply { isDaemon = true }
    }
    // 4.2: lenh doc/khai di lan rieng, khong xep hang sau sequence/
    // chup anh dai (ping do 11,1s luc phu dang danh co 20:20).
    private val fastThread = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "mot-cham-fast").apply { isDaemon = true }
    }
    private val fastCmds = setOf(
        "ping", "announce", "accessibility", "permissions_status",
        "pattern_status", "pause_control", "check_permission",
        "job_status", "job_list", "outbox_status", "outbox_peek", "live_status"
    )
    // Mốc ẩn: việc nền dài (bootstrap/helper) chạy lane riêng, không
    // chặn commandThread của màn chính (head-of-line). bg_* tuần tự
    // với nhau trên một thread để seq/deadline helper không chồng.
    private val bgThread = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "mot-cham-bgdisplay").apply { isDaemon = true }
    }
    // D tcpforward: lệnh start/stop (discovery tới ~20s) lane riêng;
    // frame dữ liệu ADB lane riêng nữa, không xếp sau start/sequence.
    private val fwdCmdThread = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "mot-cham-tcpfwd-cmd").apply { isDaemon = true }
    }
    private val fwdFrameThread = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "mot-cham-tcpfwd-frame").apply { isDaemon = true }
    }
    private val bgCmds = BgCommands.ALL.toSet() + "bg_bootstrap"
    private val fwdCmds = setOf("tcp_forward_start", "tcp_forward_stop")

    // E outbox: seq đã gửi trong phiên relay này, chờ ack tích lũy của
    // server mới gửi tiếp mục sau (at-least-once, server dedup jobId+seq).
    @Volatile private var lastOutboxSentSeq: Long = 0L
    private val outboxDrainLock = Object()

    @Volatile private var socket: WebSocket? = null
    @Volatile private var heartbeatSentAtMs: Long = 0L
    private val heartbeatHandler = Handler(Looper.getMainLooper())
    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            val ws = socket
            if (ws != null && isActive && isAuthenticated) {
                heartbeatSentAtMs = System.currentTimeMillis()
                ws.send(JSONObject().put("type", "ping").toString())
                heartbeatHandler.postDelayed(this, 5_000L)
            }
        }
    }
    @Volatile var isActive: Boolean = false
        private set
    @Volatile var isAuthenticated: Boolean = false
        private set

    init {
        // D tcpforward sender: socket hiện hành + backpressure cứng theo
        // queueSize OkHttp (quá ~1MB trả false, session đóng stream thay
        // vì phình bộ nhớ). Chỉ gửi khi đã hello_ok.
        executor.relaySender = { frame ->
            val ws = socket
            if (ws == null || !isActive || !isAuthenticated) false
            else if (ws.queueSize() > 1_000_000L) false
            else ws.send(frame.toString())
        }
        // Anh bấm Tạm dừng/Tiếp tục trên bảng: gửi sự kiện về Muse
        // ngay để app tự kêu Muse dậy làm tiếp (anh chốt 12:56
        // 13/12). Chưa nối/chưa xác thực thì trả false, sự kiện nằm
        // trong Prefs và được gửi bù ở hello_ok.
        ControlIndicator.wakeEventListener = { event ->
            val ws = socket
            if (ws != null && isActive && isAuthenticated) {
                ws.send(event.toString())
            } else false
        }
    }

    /** Gửi bù sự kiện Tạm dừng/Tiếp tục anh bấm lúc mất mạng. */
    private fun flushPendingWakeEvent(webSocket: WebSocket) {
        val pending = Prefs.pendingWakeEvent(context) ?: return
        if (webSocket.send(pending)) {
            Prefs.setPendingWakeEvent(context, null)
        }
    }

    fun connect(url: String, key: String) {
        closeSocket()
        isActive = true
        isAuthenticated = false
        // Relay (wss://): khóa qua header x-relay-key, URL sạch khóa.
        // Dự phòng ws:// cũ: giữ nguyên cách cũ (?key= + hello kèm khóa).
        val isRelay = url.startsWith("wss://", ignoreCase = true)
        val (connectUrl, effectiveKey) = if (isRelay) {
            stripKeyParam(url, key)
        } else {
            urlWithKey(url, key) to key
        }
        val requestBuilder = Request.Builder().url(connectUrl)
        if (isRelay) requestBuilder.header("x-relay-key", effectiveKey)
        socket = http.newWebSocket(requestBuilder.build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                sendHello(webSocket, effectiveKey)
                scheduleHelloRetry(webSocket, effectiveKey, 1)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleMessage(webSocket, text, effectiveKey)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (socket === webSocket) {
                    isActive = false
                    isAuthenticated = false
                    // D: treo phiên forward trong grace, resume khi nối lại.
                    executor.onRelayDisconnected()
                    lastOutboxSentSeq = 0L
                    listener.onDisconnected(
                        if (code == 1008 || code == 4001 || reason.contains("key", true) ||
                            reason.contains("auth", true)
                        ) "Khóa bị từ chối"
                        else "Kết nối đã đóng"
                    )
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (socket === webSocket) {
                    isActive = false
                    isAuthenticated = false
                    executor.onRelayDisconnected()
                    lastOutboxSentSeq = 0L
                    // Relay từ chối khóa ở bước nâng cấp WebSocket (401/403).
                    listener.onDisconnected(
                        if (response?.code == 401 || response?.code == 403) "Khóa bị từ chối"
                        else "Không nối được"
                    )
                }
            }
        })
    }

    private val helloHandler = Handler(Looper.getMainLooper())

    /** Chưa hello_ok sau 700ms thì gửi lại hello (VM/relay chưa có mặt lúc nối
     *  đầu) — tối đa ~30s, nối được là trạng thái chuyển đã nối ngay. */
    private fun scheduleHelloRetry(webSocket: WebSocket, key: String, attempt: Int) {
        if (attempt > 40) return
        helloHandler.postDelayed({
            if (socket === webSocket && isActive && !isAuthenticated) {
                sendHello(webSocket, key)
                scheduleHelloRetry(webSocket, key, attempt + 1)
            }
        }, 700L)
    }

    private fun sendHello(webSocket: WebSocket, key: String) {
        val hello = JSONObject().apply {
            put("type", "hello")
            put("key", key)
            put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
            val (versionName, versionCode) = AppVersion.get(context)
            put("version", versionName)
            put("version_code", versionCode)
        }
        webSocket.send(hello.toString())
    }

    /**
     * Relay: gỡ ?key= khỏi URL (khóa đi bằng header x-relay-key, tránh lộ
     * khóa trong URL/log). Địa chỉ sửa tay đã có sẵn key= thì lấy khóa đó
     * làm khóa hiệu lực cho cả header lẫn hello, rồi gỡ khỏi URL.
     * Trả (URL sạch, khóa hiệu lực).
     */
    private fun stripKeyParam(url: String, storedKey: String): Pair<String, String> {
        val queryStart = url.indexOf('?')
        if (queryStart < 0) return url to storedKey
        val base = url.substring(0, queryStart)
        val rest = url.substring(queryStart + 1)
        val fragmentStart = rest.indexOf('#')
        val query = if (fragmentStart >= 0) rest.substring(0, fragmentStart) else rest
        val fragment = if (fragmentStart >= 0) rest.substring(fragmentStart) else ""
        val params = query.split('&').filter { it.isNotEmpty() }
        val manualKey = params.firstOrNull { it.startsWith("key=") }
            ?.substringAfter("key=")
            ?.let { raw ->
                runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
            }
        val kept = params.filterNot { it.startsWith("key=") }
        val clean = base +
            (if (kept.isEmpty()) "" else "?" + kept.joinToString("&")) + fragment
        return clean to (manualKey?.takeIf { it.isNotBlank() } ?: storedKey)
    }

    /**
     * Đường dự phòng ws:// cũ: gắn khóa vào địa chỉ ...?key=<khóa> như cũ.
     * Địa chỉ đã có sẵn key= (sửa tay trong cài đặt) thì giữ nguyên.
     */
    private fun urlWithKey(url: String, key: String): String {
        if (url.contains("key=")) return url
        val separator = if (url.contains('?')) "&" else "?"
        return url + separator + "key=" + URLEncoder.encode(key, "UTF-8")
    }

    private fun handleMessage(webSocket: WebSocket, text: String, key: String) {
        // Socket cũ (đã bị thay khi nối lại) không được xác thực/thực thi nữa.
        if (socket !== webSocket) return
        val message = runCatching { JSONObject(text) }.getOrNull() ?: return
        // E outbox ack từ server: xóa tích lũy rồi drain tiếp mục sau.
        if (message.optString("kind") == "outbox_ack") {
            if (isAuthenticated) {
                jobEngine?.ackOutbox(message.optLong("ack_seq", 0L))
                drainOutbox(webSocket)
            }
            return
        }
        // D frame forward: chỉ sau hello_ok, lane riêng, không qua cmd.
        if (TcpForwardProtocol.isForwardFrame(message)) {
            if (isAuthenticated) {
                fwdFrameThread.execute {
                    if (socket === webSocket && isAuthenticated) {
                        runCatching {
                            executor.tcpForwardSession().handleFrame(message)
                        }
                    }
                }
            }
            return
        }
        when (message.optString("type")) {
            "hello_ok" -> {
                isAuthenticated = true
                flushPendingWakeEvent(webSocket)
                // Relay nối lại: đồng bộ kết quả việc offline (tiêu chí 6).
                drainOutbox(webSocket)
                ControlIndicator.noteConnected()
                heartbeatHandler.removeCallbacks(heartbeatRunnable)
                heartbeatHandler.postDelayed(heartbeatRunnable, 1_000L)
                listener.onAuthenticated()
            }
            "claude_heartbeat" -> ControlIndicator.noteClaudeHeartbeat()
            "ping" -> {
                ControlIndicator.noteHeartbeat()
                // Bridge thăm dò hiện diện: luôn trả pong, kể cả trước
                // hello_ok — không pong thì status phía VM báo stale oan.
                webSocket.send(JSONObject().put("type", "pong").toString())
                if (!isAuthenticated) {
                    // Điện thoại nối trước VM: hello đầu bị relay bỏ vì
                    // phía VM chưa có mặt. Gửi lại hello để nhận hello_ok,
                    // nếu không lệnh sẽ bị bỏ qua mãi (cổng hello_ok ở dưới).
                    sendHello(webSocket, key)
                }
            }
            "pong" -> {
                // Vòng kết nối đo thật cho viên chỉ báo.
                if (heartbeatSentAtMs > 0) {
                    ControlIndicator.noteRtt(
                        System.currentTimeMillis() - heartbeatSentAtMs
                    )
                    heartbeatSentAtMs = 0L
                } else ControlIndicator.noteHeartbeat()
            }
            else -> {
                // CHỈ thực thi lệnh sau hello_ok; trước đó bỏ qua cmd.
                if (message.has("cmd") && isAuthenticated) {
                    ControlIndicator.noteHeartbeat()
                    // Lệnh tới được = đang nối thật: khẳng định lại trạng
                    // thái, tránh kẹt "đang kết nối lại" sau cài đè/đổi mạng.
                    listener.onAuthenticated()
                    val cmdName = message.optString("cmd")
                    // bg_bootstrap status/external_* phải qua được trong
                    // lúc bg_open_app đang chờ helper trên bgThread.
                    val bgBootstrapFast = cmdName == "bg_bootstrap" &&
                        message.optJSONObject("args")
                            ?.optString("action", "status")?.lowercase() in
                        setOf("status", "external_status", "external_done")
                    val lane = when {
                        cmdName in fastCmds || bgBootstrapFast -> fastThread
                        cmdName in bgCmds -> bgThread
                        cmdName in fwdCmds -> fwdCmdThread
                        else -> commandThread
                    }
                    // Mốc xếp hàng cho StepTimer queue (fastlane).
                    message.put("_queued_at_ms", System.currentTimeMillis())
                    lane.execute {
                        // Kiểm lại lúc chạy: socket có thể đã rớt/bị thay
                        // trong lúc lệnh còn xếp hàng.
                        if (socket !== webSocket || !isAuthenticated) return@execute
                        val response = executor.execute(message)
                        webSocket.send(response.toString())
                    }
                }
            }
        }
    }

    /**
     * E drain outbox đúng thứ tự seq: gửi một mục, chờ server ack
     * tích lũy (kind=outbox_ack) mới gửi mục kế. Gọi khi hello_ok,
     * khi nhận ack, và từ vòng job của ConnectionService khi việc
     * vừa xong lúc đang nối. Server dedup (jobId, seq).
     */
    fun drainOutbox(webSocket: WebSocket? = socket) {
        val engine = jobEngine ?: return
        val ws = webSocket ?: return
        if (!isAuthenticated || socket !== ws) return
        synchronized(outboxDrainLock) {
            val entry = engine.peekOutbox() ?: return
            if (entry.seq <= lastOutboxSentSeq) return // đang chờ ack
            val payload = runCatching { JSONObject(entry.payloadJson) }
                .getOrElse { JSONObject().put("raw", entry.payloadJson) }
            val frame = JSONObject().apply {
                put("kind", "outbox")
                put("seq", entry.seq)
                put("jobId", entry.jobId)
                put("job_kind", entry.kind)
                put("payload", payload)
            }
            if (ws.send(frame.toString())) {
                engine.markOutboxSent(entry.seq)
                lastOutboxSentSeq = entry.seq
            }
        }
    }

    /** Đóng socket hiện tại (không báo onDisconnected cho lần đóng chủ động này). */
    fun closeSocket() {
        heartbeatHandler.removeCallbacks(heartbeatRunnable)
        heartbeatSentAtMs = 0L
        val old = socket
        socket = null
        isActive = false
        isAuthenticated = false
        if (old != null) {
            // D: treo phiên forward (grace/resume), không giết adbd ngay.
            executor.onRelayDisconnected()
            lastOutboxSentSeq = 0L
        }
        old?.cancel()
    }

    fun shutdown() {
        closeSocket()
        commandThread.shutdownNow()
        fastThread.shutdownNow()
        bgThread.shutdownNow()
        fwdCmdThread.shutdownNow()
        fwdFrameThread.shutdownNow()
        http.dispatcher.executorService.shutdown()
    }
}
