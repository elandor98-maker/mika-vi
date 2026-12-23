package vn.motcham.dieukhien.livestream

import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLServerSocket

/**
 * Server xem trực tiếp trong app: HTTPS phục vụ trang xem + WSS binary
 * H.264, bind CHỈ vào IP riêng LAN/Tailscale (xem NetAddrs), không bao
 * giờ 0.0.0.0. Cổng HTTP phụ chỉ hiện trang chỉ đường sang HTTPS —
 * PIN không bao giờ đi qua HTTP thường.
 *
 * Xác thực: PIN 6 số (sai 5 lần khóa 60s, nhân đôi mỗi lần khóa tiếp)
 * hoặc token một lần trong link; đổi lấy session token ngẫu nhiên cho
 * WebSocket. Giới hạn số client, hàng đợi mỗi client có trần: nghẽn
 * thì thả khung thường, chờ keyframe kế tiếp thay vì tích trễ.
 */
class LiveServer(
    private val config: LiveConfig,
    private val stats: LiveStats,
    private val authGate: LiveAuthGate,
    private val pageProvider: () -> ByteArray,
    private val callbacks: Callbacks,
) {
    interface Callbacks {
        fun onClientJoined(activeClients: Int)
        fun onClientLeft(activeClients: Int)
        fun onStopRequested(source: String)
        fun onKeyframeRequested(reason: String)
        fun onClientFeedback(decodeQueue: Int)
    }

    class BoundUrl(val url: String, val kind: String, val host: String, val port: Int)

    @Volatile var httpsUrls: List<BoundUrl> = emptyList()
        private set
    @Volatile var httpUrls: List<BoundUrl> = emptyList()
        private set
    @Volatile var certFingerprint: String = ""
        private set
    @Volatile var startedElapsedMs: Long = 0L
        private set
    @Volatile var everHadClient: Boolean = false
        private set
    /** Mốc client cuối rời đi (elapsedRealtime), 0 nếu chưa từng có client. */
    @Volatile var lastClientLeftElapsedMs: Long = 0L
        private set
    @Volatile var lastFeedbackDecodeQueue: Int = 0
        private set
    @Volatile var lastFeedbackElapsedMs: Long = 0L
        private set

    private val running = AtomicBoolean(false)
    private val serverSockets = mutableListOf<ServerSocket>()
    private val acceptThreads = mutableListOf<Thread>()
    private val clients = ConcurrentHashMap.newKeySet<Client>()

    @Volatile private var lastConfigWire: ByteArray? = null
    @Volatile private var videoWidth = 0
    @Volatile private var videoHeight = 0

    fun activeClients(): Int = clients.size

    fun tokenConsumed(): Boolean = authGate.tokenConsumed()

    /** Bind và bắt đầu nhận kết nối. Ném Exception với lý do rõ nếu không bind được. */
    fun start() {
        val candidates = NetAddrs.candidates()
        if (candidates.isEmpty()) {
            throw IllegalStateException(
                "Không thấy địa chỉ mạng riêng (Wi-Fi nhà/Tailscale) để mở trang xem. " +
                    "Hãy nối điện thoại vào Wi-Fi nhà hoặc bật Tailscale rồi thử lại.",
            )
        }
        val cert = SelfSignedCert.create(candidates.map { it.address })
        certFingerprint = cert.fingerprintSha256

        var boundHttpsPort = -1
        var lastError: Exception? = null
        // Thử cổng mong muốn rồi nhảy dần; cuối cùng xin cổng trống bất kỳ.
        val portAttempts = (0..10).map { config.httpsPort + it * 2 } + listOf(0)
        for (port in portAttempts) {
            val opened = mutableListOf<ServerSocket>()
            try {
                var actualPort = port
                for (candidate in candidates) {
                    val socket = cert.serverSocketFactory
                        .createServerSocket(actualPort, BACKLOG, candidate.address) as SSLServerSocket
                    socket.enabledProtocols = socket.supportedProtocols
                        .filter { it == "TLSv1.2" || it == "TLSv1.3" }.toTypedArray()
                    if (actualPort == 0) actualPort = socket.localPort
                    opened += socket
                }
                serverSockets += opened
                boundHttpsPort = actualPort
                httpsUrls = candidates.map {
                    BoundUrl("https://${it.address.hostAddress}:$actualPort/", it.kind, it.address.hostAddress ?: "", actualPort)
                }
                break
            } catch (e: Exception) {
                lastError = e
                opened.forEach { runCatching { it.close() } }
            }
        }
        if (boundHttpsPort < 0) {
            throw IllegalStateException("Không mở được cổng xem trực tiếp: ${lastError?.message}", lastError)
        }

        // Cổng HTTP chỉ đường (không bắt buộc; hỏng thì bỏ qua, HTTPS vẫn chạy).
        val httpPort = if (boundHttpsPort < 65535) boundHttpsPort + 1 else boundHttpsPort - 1
        val httpOpened = mutableListOf<ServerSocket>()
        try {
            for (candidate in candidates) {
                httpOpened += ServerSocket(httpPort, BACKLOG, candidate.address)
            }
            serverSockets += httpOpened
            httpUrls = candidates.map {
                BoundUrl("http://${it.address.hostAddress}:$httpPort/", it.kind, it.address.hostAddress ?: "", httpPort)
            }
        } catch (e: Exception) {
            httpOpened.forEach { runCatching { it.close() } }
            stats.log("http info port $httpPort unavailable: ${e.message}")
        }

        startedElapsedMs = elapsedMs()
        running.set(true)
        for (socket in serverSockets) {
            val isTls = socket is SSLServerSocket
            val thread = Thread({ acceptLoop(socket, isTls) }, "motcham-live-accept-${socket.localPort}")
            thread.isDaemon = true
            thread.start()
            acceptThreads += thread
        }
        Thread({ statsLoop() }, "motcham-live-stats").apply { isDaemon = true; start() }
        stats.log(
            "server bound https=${httpsUrls.joinToString(",") { it.url }} " +
                "http=${httpUrls.joinToString(",") { it.url }}",
        )
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        for (socket in serverSockets) runCatching { socket.close() }
        serverSockets.clear()
        for (client in clients.toList()) client.close("server stopping")
        clients.clear()
        stats.log("server stopped")
    }

    /** Cấu hình SPS/PPS mới (đã đóng gói LiveWire): gửi mọi client, chờ keyframe. */
    fun broadcastConfigWire(wire: ByteArray, width: Int, height: Int) {
        videoWidth = width
        videoHeight = height
        lastConfigWire = wire
        for (client in clients) {
            client.awaitingKeyFrame = true
            client.enqueueBinary(wire, isConfig = true)
        }
        stats.log("codec config broadcast ${width}x$height clients=${clients.size}")
    }

    /** Một khung H.264 đã đóng gói LiveWire -> mọi client đang xem. */
    fun broadcastFrameWire(wire: ByteArray, isKeyFrame: Boolean) {
        if (clients.isEmpty()) return
        for (client in clients) client.offerFrame(wire, isKeyFrame)
    }

    // ------------------------------------------------------------------
    // Nhận kết nối + HTTP
    // ------------------------------------------------------------------

    private fun acceptLoop(serverSocket: ServerSocket, isTls: Boolean) {
        while (running.get()) {
            val socket = try {
                serverSocket.accept()
            } catch (e: Exception) {
                if (running.get()) stats.log("accept error: ${e.message}")
                break
            }
            Thread({ handleConnection(socket, isTls) }, "motcham-live-conn").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun handleConnection(socket: Socket, isTls: Boolean) {
        var handedToClient = false
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = 15_000
            val remote = socket.inetAddress
            if (remote == null || !(remote.isLoopbackAddress || NetAddrs.isPrivateOrTailscale(remote))) {
                stats.log("rejected non-private remote ${remote?.hostAddress}")
                return
            }
            val input = BufferedInputStream(socket.getInputStream(), 8192)
            val output = socket.getOutputStream()
            val request = readHttpRequest(input) ?: return
            val path = request.path.substringBefore('?')
            val query = parseQuery(request.path.substringAfter('?', ""))

            when {
                request.method == "GET" && (path == "/" || path == "/index.html") -> {
                    if (isTls) {
                        respondBytes(output, 200, "text/html; charset=utf-8", pageProvider())
                    } else {
                        respondBytes(output, 200, "text/html; charset=utf-8", infoPageBytes(request))
                    }
                }
                request.method == "POST" && path == "/api/auth" && isTls -> handleAuth(output, request)
                request.method == "POST" && path == "/api/stop" && isTls -> {
                    if (authGate.validSession(request.headers["x-session"])) {
                        respondJson(output, 200, JSONObject().put("ok", true))
                        callbacks.onStopRequested("web")
                    } else {
                        respondJson(output, 401, errorJson("Phiên xem đã hết hạn, hãy nhập lại PIN."))
                    }
                }
                request.method == "GET" && path == "/api/status" && isTls -> {
                    if (authGate.validSession(request.headers["x-session"])) {
                        respondJson(output, 200, statusJson())
                    } else {
                        respondJson(output, 401, errorJson("Phiên xem đã hết hạn, hãy nhập lại PIN."))
                    }
                }
                request.method == "GET" && path == "/ws" && isTls -> {
                    handedToClient = handleWebSocketUpgrade(socket, input, output, request, query)
                }
                path == "/favicon.ico" -> respondBytes(output, 404, "text/plain", ByteArray(0))
                else -> respondJson(output, 404, errorJson("Không có trang này."))
            }
        } catch (e: Exception) {
            // Kết nối hỏng giữa chừng là chuyện thường (trình duyệt đóng tab).
            stats.log("connection ended: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            if (!handedToClient) runCatching { socket.close() }
        }
    }

    private class HttpRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    private fun readHttpRequest(input: InputStream): HttpRequest? {
        val headerBytes = ByteArrayOutputStream()
        var matched = 0
        val terminator = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
        while (headerBytes.size() <= MAX_HEADER_BYTES) {
            val b = input.read()
            if (b < 0) return null
            headerBytes.write(b)
            matched = if (b.toByte() == terminator[matched]) matched + 1 else if (b == '\r'.code) 1 else 0
            if (matched == 4) break
        }
        if (headerBytes.size() > MAX_HEADER_BYTES) throw IllegalArgumentException("header too large")
        val headerText = headerBytes.toString(Charsets.US_ASCII.name())
        val lines = headerText.split("\r\n")
        val requestLine = lines.firstOrNull()?.split(' ') ?: return null
        if (requestLine.size < 2) return null
        val headers = mutableMapOf<String, String>()
        for (line in lines.drop(1)) {
            val idx = line.indexOf(':')
            if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
        }
        if (headers.containsKey("transfer-encoding")) {
            throw IllegalArgumentException("chunked body not supported")
        }
        val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
        if (contentLength < 0 || contentLength > MAX_BODY_BYTES) {
            throw IllegalArgumentException("body too large")
        }
        val body = ByteArray(contentLength)
        var offset = 0
        while (offset < contentLength) {
            val n = input.read(body, offset, contentLength - offset)
            if (n < 0) throw EOFException("body truncated")
            offset += n
        }
        return HttpRequest(requestLine[0].uppercase(), requestLine[1], headers, body)
    }

    private fun handleAuth(output: OutputStream, request: HttpRequest) {
        val json = try {
            JSONObject(String(request.body, Charsets.UTF_8))
        } catch (e: Exception) {
            respondJson(output, 400, errorJson("Dữ liệu không hợp lệ."))
            return
        }
        when (val result = authGate.tryAuth(json.optString("pin"), json.optString("token"))) {
            is LiveAuthGate.Result.Ok -> respondJson(
                output, 200,
                JSONObject().put("ok", true).put("session", result.session)
                    .put("width", videoWidth).put("height", videoHeight),
            )
            is LiveAuthGate.Result.Locked -> respondJson(
                output, 429,
                errorJson("Nhập sai PIN quá nhiều lần. Chờ ${result.retryAfterSeconds} giây rồi thử lại."),
            )
            is LiveAuthGate.Result.TooManySessions -> respondJson(
                output, 429, errorJson("Đã đủ số người xem cho phép."),
            )
            is LiveAuthGate.Result.Wrong -> respondJson(
                output, 401, errorJson("PIN không đúng."),
            )
        }
    }

    private fun statusJson(): JSONObject = JSONObject().apply {
        put("ok", true)
        put("clients", activeClients())
        put("width", videoWidth)
        put("height", videoHeight)
        put("stats", stats.toJson(elapsedMs(), activeClients()))
    }

    // ------------------------------------------------------------------
    // WebSocket
    // ------------------------------------------------------------------

    private fun handleWebSocketUpgrade(
        socket: Socket,
        input: InputStream,
        output: OutputStream,
        request: HttpRequest,
        query: Map<String, String>,
    ): Boolean {
        if (!authGate.validSession(query["s"])) {
            respondJson(output, 401, errorJson("Phiên xem đã hết hạn, hãy nhập lại PIN."))
            return false
        }
        if (clients.size >= config.maxClients) {
            respondJson(output, 503, errorJson("Đã đủ số người xem cho phép."))
            return false
        }
        val key = request.headers["sec-websocket-key"]
        val upgrade = request.headers["upgrade"]?.lowercase()
        if (key.isNullOrBlank() || upgrade != "websocket") {
            respondJson(output, 400, errorJson("Yêu cầu WebSocket không hợp lệ."))
            return false
        }
        val response = buildString {
            append("HTTP/1.1 101 Switching Protocols\r\n")
            append("Upgrade: websocket\r\n")
            append("Connection: Upgrade\r\n")
            append("Sec-WebSocket-Accept: ${WsCodec.acceptKey(key)}\r\n")
            append("\r\n")
        }
        output.write(response.toByteArray(Charsets.US_ASCII))
        output.flush()
        socket.soTimeout = 60_000

        val client = Client(socket, input, output)
        clients += client
        everHadClient = true
        stats.clientsServed.incrementAndGet()
        stats.log("client joined active=${clients.size} from ${socket.inetAddress?.hostAddress}")
        client.start()
        client.enqueueText(
            JSONObject()
                .put("type", "hello")
                .put("width", videoWidth)
                .put("height", videoHeight)
                .put("server_nano", System.nanoTime())
                .toString(),
        )
        lastConfigWire?.let { client.enqueueBinary(it, isConfig = true) }
        client.awaitingKeyFrame = true
        callbacks.onKeyframeRequested("new client")
        callbacks.onClientJoined(clients.size)
        return true
    }

    private sealed class Outbound(val opcode: Int, val payload: ByteArray, val isFrame: Boolean)
    private class BinaryOut(payload: ByteArray, isFrame: Boolean) :
        Outbound(WsCodec.OP_BINARY, payload, isFrame)
    private class TextOut(text: String) :
        Outbound(WsCodec.OP_TEXT, text.toByteArray(Charsets.UTF_8), false)
    private class ControlOut(opcode: Int, payload: ByteArray) : Outbound(opcode, payload, false)

    private inner class Client(
        private val socket: Socket,
        private val input: InputStream,
        private val output: OutputStream,
    ) {
        @Volatile var awaitingKeyFrame = true
        private val queue = LinkedBlockingQueue<Outbound>(MAX_QUEUE_FRAMES)
        private val queuedBytes = AtomicLong(0)
        private val closed = AtomicBoolean(false)
        @Volatile private var lastActivityMs = System.currentTimeMillis()

        fun start() {
            Thread({ writerLoop() }, "motcham-live-ws-writer").apply { isDaemon = true; start() }
            Thread({ readerLoop() }, "motcham-live-ws-reader").apply { isDaemon = true; start() }
        }

        fun offerFrame(wire: ByteArray, isKeyFrame: Boolean) {
            if (closed.get()) return
            if (awaitingKeyFrame && !isKeyFrame) return
            val congested = queue.size >= MAX_QUEUE_FRAMES / 2 || queuedBytes.get() > MAX_QUEUE_BYTES
            if (congested && !isKeyFrame) {
                // Thả khung thường và chờ keyframe kế: trễ không tích lũy.
                stats.droppedFrames.incrementAndGet()
                if (!awaitingKeyFrame) {
                    awaitingKeyFrame = true
                    callbacks.onKeyframeRequested("client congested")
                }
                return
            }
            if (isKeyFrame) {
                // Keyframe mới thay thế toàn bộ hàng đợi cũ đã lỗi thời.
                drainQueue()
                awaitingKeyFrame = false
            }
            enqueueBinary(wire, isConfig = false)
        }

        fun enqueueBinary(wire: ByteArray, isConfig: Boolean) {
            if (closed.get()) return
            if (queue.offer(BinaryOut(wire, isFrame = !isConfig))) {
                queuedBytes.addAndGet(wire.size.toLong())
            } else if (!isConfig) {
                stats.droppedFrames.incrementAndGet()
                awaitingKeyFrame = true
            }
        }

        fun enqueueText(text: String) {
            if (!closed.get()) queue.offer(TextOut(text))
        }

        fun enqueuePing() {
            if (!closed.get()) queue.offer(ControlOut(WsCodec.OP_PING, ByteArray(0)))
        }

        private fun drainQueue() {
            while (true) {
                val item = queue.poll() ?: break
                if (item.opcode == WsCodec.OP_BINARY) {
                    queuedBytes.addAndGet(-item.payload.size.toLong())
                }
            }
        }

        private fun writerLoop() {
            try {
                while (!closed.get() && running.get()) {
                    val item = queue.poll(1, java.util.concurrent.TimeUnit.SECONDS) ?: continue
                    val started = System.nanoTime()
                    WsCodec.writeFrame(output, item.opcode, item.payload)
                    if (item.opcode == WsCodec.OP_BINARY) {
                        queuedBytes.addAndGet(-item.payload.size.toLong())
                        if (item.isFrame) {
                            stats.sentFrames.incrementAndGet()
                            stats.sentBytes.addAndGet(item.payload.size.toLong())
                            stats.noteSocketWrite((System.nanoTime() - started) / 1_000_000.0)
                        }
                    }
                }
            } catch (e: Exception) {
                // Client biến mất giữa chừng.
            } finally {
                close("writer ended")
            }
        }

        private fun readerLoop() {
            var fragmentOpcode = -1
            var fragmentBuffer = ByteArrayOutputStream()
            try {
                while (!closed.get() && running.get()) {
                    val frame = WsCodec.readFrame(input, MAX_CLIENT_PAYLOAD)
                    lastActivityMs = System.currentTimeMillis()
                    when (frame.opcode) {
                        WsCodec.OP_PING ->
                            queue.offer(ControlOut(WsCodec.OP_PONG, frame.payload))
                        WsCodec.OP_PONG -> Unit
                        WsCodec.OP_CLOSE -> break
                        WsCodec.OP_TEXT, WsCodec.OP_BINARY -> {
                            if (fragmentOpcode != -1) {
                                throw WsCodec.ProtocolException(1002, "new message during fragment")
                            }
                            if (frame.fin) {
                                handleClientMessage(frame.opcode, frame.payload)
                            } else {
                                fragmentOpcode = frame.opcode
                                fragmentBuffer = ByteArrayOutputStream()
                                fragmentBuffer.write(frame.payload)
                            }
                        }
                        WsCodec.OP_CONTINUATION -> {
                            if (fragmentOpcode == -1) {
                                throw WsCodec.ProtocolException(1002, "continuation without start")
                            }
                            fragmentBuffer.write(frame.payload)
                            if (fragmentBuffer.size() > MAX_CLIENT_PAYLOAD) {
                                throw WsCodec.ProtocolException(1009, "message too large")
                            }
                            if (frame.fin) {
                                handleClientMessage(fragmentOpcode, fragmentBuffer.toByteArray())
                                fragmentOpcode = -1
                            }
                        }
                    }
                }
            } catch (e: WsCodec.ProtocolException) {
                stats.log("ws protocol error ${e.closeCode}: ${e.message}")
                runCatching {
                    val payload = byteArrayOf(
                        (e.closeCode ushr 8).toByte(), e.closeCode.toByte(),
                    )
                    synchronized(output) { WsCodec.writeFrame(output, WsCodec.OP_CLOSE, payload) }
                }
            } catch (e: Exception) {
                // Đóng tab / rớt mạng / hết hạn đọc 60s.
            } finally {
                close("reader ended")
            }
        }

        private fun handleClientMessage(opcode: Int, payload: ByteArray) {
            if (opcode == WsCodec.OP_BINARY) {
                throw WsCodec.ProtocolException(1003, "binary from client not accepted")
            }
            val json = try {
                JSONObject(String(payload, Charsets.UTF_8))
            } catch (e: Exception) {
                return
            }
            when (json.optString("type")) {
                "ping" -> enqueueText(
                    JSONObject()
                        .put("type", "pong")
                        .put("t0", json.optDouble("t0", 0.0))
                        .put("server_nano", System.nanoTime())
                        .toString(),
                )
                "keyframe" -> {
                    awaitingKeyFrame = true
                    callbacks.onKeyframeRequested("client request")
                }
                "feedback" -> {
                    lastFeedbackDecodeQueue = json.optInt("decode_queue", 0).coerceIn(0, 100)
                    lastFeedbackElapsedMs = elapsedMs()
                    callbacks.onClientFeedback(lastFeedbackDecodeQueue)
                }
                "stop" -> callbacks.onStopRequested("web-ws")
            }
        }

        fun close(reason: String) {
            if (!closed.compareAndSet(false, true)) return
            runCatching { socket.close() }
            if (clients.remove(this)) {
                lastClientLeftElapsedMs = elapsedMs()
                stats.log("client left ($reason) active=${clients.size}")
                callbacks.onClientLeft(clients.size)
            }
        }
    }

    /** Gửi số liệu 1 giây/lần + ping giữ nhịp 15 giây/lần cho client. */
    private fun statsLoop() {
        var tick = 0
        while (running.get()) {
            try {
                Thread.sleep(1_000L)
            } catch (e: InterruptedException) {
                break
            }
            if (!running.get() || clients.isEmpty()) continue
            tick++
            val text = JSONObject()
                .put("type", "stats")
                .put("clients", clients.size)
                .put("width", videoWidth)
                .put("height", videoHeight)
                .put("bitrate_kbps", stats.currentBitrateBps / 1000)
                .put("dropped", stats.droppedFrames.get())
                .put("encode_delay_ms", stats.encodeDelayMsEma)
                .put("server_nano", System.nanoTime())
                .toString()
            for (client in clients) {
                client.enqueueText(text)
                if (tick % 15 == 0) client.enqueuePing()
            }
        }
    }

    // ------------------------------------------------------------------
    // Tiện ích HTTP
    // ------------------------------------------------------------------

    private fun infoPageBytes(request: HttpRequest): ByteArray {
        val hostHeader = request.headers["host"]?.substringBefore(':')?.trim().orEmpty()
        val target = httpsUrls.firstOrNull { it.host == hostHeader } ?: httpsUrls.firstOrNull()
        val link = target?.url ?: "#"
        val html = """<!DOCTYPE html><html lang="vi"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Xem trực tiếp Một Chạm</title></head>
<body style="font-family:sans-serif;background:#111;color:#eee;padding:24px;line-height:1.6">
<h2>Xem trực tiếp màn hình điện thoại</h2>
<p>Trang xem chạy ở bản HTTPS (để trình duyệt giải mã video được và PIN không bị nghe lén trong mạng nhà).</p>
<p><a href="$link" style="color:#6cf;font-size:20px">Mở trang xem HTTPS</a></p>
<p>Lần đầu trình duyệt sẽ cảnh báo chứng chỉ tự ký của điện thoại: bấm <b>Nâng cao</b> rồi <b>Tiếp tục</b>. Sau đó nhập PIN 6 số được cấp.</p>
</body></html>"""
        return html.toByteArray(Charsets.UTF_8)
    }

    private fun respondJson(output: OutputStream, status: Int, json: JSONObject) {
        respondBytes(output, status, "application/json; charset=utf-8", json.toString().toByteArray(Charsets.UTF_8))
    }

    private fun errorJson(message: String): JSONObject =
        JSONObject().put("ok", false).put("error", message)

    private fun respondBytes(output: OutputStream, status: Int, contentType: String, body: ByteArray) {
        val reason = when (status) {
            200 -> "OK"; 400 -> "Bad Request"; 401 -> "Unauthorized"
            404 -> "Not Found"; 429 -> "Too Many Requests"; 503 -> "Service Unavailable"
            else -> "OK"
        }
        val head = buildString {
            append("HTTP/1.1 $status $reason\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Cache-Control: no-store\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("Referrer-Policy: no-referrer\r\n")
            append(
                "Content-Security-Policy: default-src 'none'; script-src 'unsafe-inline'; " +
                    "style-src 'unsafe-inline'; connect-src 'self'; img-src data:; base-uri 'none'; form-action 'none'\r\n",
            )
            append("Connection: close\r\n\r\n")
        }
        output.write(head.toByteArray(Charsets.US_ASCII))
        output.write(body)
        output.flush()
    }

    private fun parseQuery(query: String): Map<String, String> {
        if (query.isEmpty()) return emptyMap()
        return query.split('&').mapNotNull { pair ->
            val idx = pair.indexOf('=')
            if (idx <= 0) null else pair.substring(0, idx) to pair.substring(idx + 1)
        }.toMap()
    }

    private fun elapsedMs(): Long = System.nanoTime() / 1_000_000L

    companion object {
        private const val BACKLOG = 8
        private const val MAX_HEADER_BYTES = 16_384
        private const val MAX_BODY_BYTES = 4_096
        private const val MAX_CLIENT_PAYLOAD = 65_536
        // Luồng liên tục trễ <200ms trong nhà: hàng đợi chỉ giữ ~8 khung
        // (30fps ≈ 267ms trần, nghẽn từ 4 khung ≈ 133ms là thả khung
        // thường chờ keyframe) — bản cũ 60 khung tích tới ~1-2s trễ
        // trước khi thả, đúng kiểu đọc từng lần chậm anh chê.
        private const val MAX_QUEUE_FRAMES = 8
        private const val MAX_QUEUE_BYTES = 512_000L
    }
}
