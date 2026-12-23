package vn.motcham.dieukhien.tcpforward

import org.json.JSONObject
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Phiên chuyển tiếp TCP phía điện thoại: nhận frame tcp_fwd từ relay,
 * nối 127.0.0.1:cổng-phiên (Gỡ lỗi Wi-Fi trên chính máy) và bơm hai
 * chiều. Khớp tcp_forward.py phía VM.
 *
 * Điểm nối dây cho coordinator (KHÔNG sửa ở tuyến D):
 *  - CommandExecutor: thêm cmd "tcp_forward_start"/"tcp_forward_stop"
 *    gọi start(args)/stop(args) và trả result; hai cmd này KHÔNG vào
 *    fastCmds, và phải tôn trọng cổng pause như lệnh chạm (start bị giữ
 *    khi anh Tạm dừng). relay_bridge ALLOWED_CMDS thêm hai cmd này.
 *  - WsClient.handleMessage: message type=tcp_fwd -> handleFrame()
 *    TRƯỚC nhánh cmd, trên luồng riêng (không commandThread/fastThread)
 *    để dữ liệu ADB không xếp hàng sau sequence và ping vẫn nhanh.
 *    sender bọc webSocket.send(...) + kiểm queueSize: hàng đợi OkHttp
 *    quá ngưỡng thì trả false (backpressure cứng, đóng stream thay vì
 *    phình bộ nhớ). Chỉ gọi khi isAuthenticated (hello_ok) như cmd.
 *  - WsClient onClosed/onFailure/closeSocket: gọi onRelayDisconnected().
 *  - Anh bấm Tạm dừng giữa phiên: coordinator gọi stop() (watchdog ở đây
 *    cũng tự kiểm isPaused mỗi giây và tự đóng phiên).
 *  - AndroidManifest (coordinator): WRITE_SECURE_SETTINGS,
 *    CHANGE_WIFI_MULTICAST_STATE, ACCESS_WIFI_STATE cho chế độ auto.
 *
 * Bảo mật: chỉ 1 phiên tại một thời điểm, token chỉ giữ bản băm, frame
 * open phải kèm token khớp, đích nối duy nhất 127.0.0.1:cổng-phiên,
 * TTL cứng + idle timeout, hết phiên/mất relay/pause đều đóng stream và
 * (mặc định) tắt Gỡ lỗi Wi-Fi + kiểm chứng qua WirelessDebugLifecycle.
 * Log không chứa payload/token.
 */
class TcpForwardSession(
    private val sender: (JSONObject) -> Boolean,
    private val isPaused: () -> Boolean,
    private val announce: (String) -> Unit,
    private val log: (String) -> Unit,
    private val wifiDebug: WirelessDebugLifecycle? = null
) {
    private class StreamState(val id: Int, val socket: Socket) {
        val closed = AtomicBoolean(false)
        @Volatile var localEof = false      // adbd đóng chiều gửi
        @Volatile var peerEof = false       // VM đóng chiều gửi
        @Volatile var sendSeq = 0
        @Volatile var recvSeq = 0
        @Volatile var recvCreditLeft = TcpForwardProtocol.WINDOW
        val creditLock = Object()
        @Volatile var sendCredit = 0        // VM cấp cho điện thoại gửi
        val writeQueue = ArrayBlockingQueue<ByteArray?>(
            TcpForwardProtocol.WINDOW / TcpForwardProtocol.CHUNK + 2)
        val unacked = ConcurrentHashMap<Int, ByteArray>()
        @Volatile var sinceAck = 0
        val bytesUp = AtomicLong(0)         // điện thoại -> VM
        val bytesDown = AtomicLong(0)       // VM -> điện thoại
        @Volatile var lastActivityMs = System.currentTimeMillis()
    }

    @Volatile private var sid: String? = null
    @Volatile private var tokenHash: String = ""
    @Volatile private var targetPort: Int = 0
    @Volatile private var maxStreams: Int = 8
    @Volatile private var deadlineMs: Long = 0
    @Volatile private var autoWifiDebug: Boolean = false
    @Volatile private var disableOnStop: Boolean = true
    @Volatile private var suspended: Boolean = false
    @Volatile private var suspendDeadlineMs: Long = 0
    private val streams = ConcurrentHashMap<Int, StreamState>()
    private val watchdogRunning = AtomicBoolean(false)

    val isActive: Boolean
        get() = sid != null && System.currentTimeMillis() < deadlineMs

    /**
     * cmd tcp_forward_start. args: sid, token, port (0 = auto: tự bật
     * Gỡ lỗi Wi-Fi + tự tìm cổng), ttl_s, max_streams, window,
     * auto_wifi_debug, disable_wifi_debug_on_stop (mặc định true).
     * Chạy trên luồng nền (auto có discovery chặn tới ~20s).
     */
    @Synchronized
    fun start(args: JSONObject): JSONObject {
        if (isPaused()) return err("paused")
        val newSid = args.optString("sid")
        val token = args.optString("token")
        if (newSid.isEmpty() || token.length < 16) return err("bad_session")
        stopInternal("replaced_by_new_session", disableWifi = false)

        val auto = args.optBoolean("auto_wifi_debug", false) ||
            args.optInt("port", 0) == 0
        var port = args.optInt("port", 0)
        var wifiState = "unknown"
        if (auto) {
            val lifecycle = wifiDebug
                ?: return err("auto_unsupported_no_lifecycle")
            val enabled = lifecycle.enableAndFindPort()
            if (!enabled.ok) {
                // enableAndFindPort đã tự thử tắt lại khi lỗi giữa chừng.
                return JSONObject().put("ok", false)
                    .put("error", enabled.error ?: "wifi_debug_enable_failed")
                    .put("wifi_debug_state", enabled.state.name)
            }
            port = enabled.port
            wifiState = "on"
        }
        if (!TcpForwardProtocol.isValidTargetPort(port)) {
            if (auto) wifiDebug?.disableAndVerify()
            return err("bad_port")
        }
        val ttlS = args.optInt("ttl_s", 1800)
            .coerceIn(30, TcpForwardProtocol.TTL_CAP_S)
        sid = newSid
        tokenHash = TcpForwardProtocol.sha256Hex(token)
        targetPort = port
        maxStreams = args.optInt("max_streams", 8)
            .coerceIn(1, TcpForwardProtocol.MAX_STREAMS_CAP)
        deadlineMs = System.currentTimeMillis() + ttlS * 1000L
        autoWifiDebug = auto
        disableOnStop = args.optBoolean("disable_wifi_debug_on_stop", true)
        startWatchdog()
        announce("Đang mở đường ADB qua Một Chạm (cổng $port)")
        log("tcp_fwd phiên mở cổng đích $port auto=$auto ttl=${ttlS}s")
        return JSONObject().put("ok", true).put("sid", newSid)
            .put("port", port).put("wifi_debug", wifiState)
            .put("ttl_s", ttlS)
    }

    /** cmd tcp_forward_stop: đóng forward, tắt Gỡ lỗi Wi-Fi, kiểm chứng. */
    @Synchronized
    fun stop(args: JSONObject): JSONObject {
        val wantSid = args.optString("sid")
        if (sid != null && wantSid.isNotEmpty() && wantSid != sid) {
            return err("sid_mismatch")
        }
        val result = stopInternal("vm_stop_cmd", disableWifi = disableOnStop)
        announce("Đã đóng đường ADB qua Một Chạm")
        return result
    }

    /**
     * Relay rớt/đổi Wi-Fi-4G/mất mạng: TREO phiên, không giết stream,
     * không tắt Gỡ lỗi Wi-Fi, việc đã giao trên máy chạy offline tiếp.
     * VM resume trong grace (frame "resume" kèm token) thì retransmit
     * phần chưa ACK và chạy tiếp; hết grace watchdog mới đóng phiên +
     * tắt Gỡ lỗi Wi-Fi + kiểm chứng. Anh Tạm dừng thì đóng ngay như cũ.
     */
    fun onRelayDisconnected() {
        if (sid != null && !suspended) {
            suspended = true
            suspendDeadlineMs = System.currentTimeMillis() +
                TcpForwardProtocol.SUSPEND_GRACE_MS
            log("tcp_fwd treo phiên chờ relay nối lại (grace " +
                "${TcpForwardProtocol.SUSPEND_GRACE_MS / 1000}s)")
            streams.values.forEach { st ->
                synchronized(st.creditLock) { st.creditLock.notifyAll() }
            }
        }
    }

    val isSuspended: Boolean get() = suspended

    private fun stopInternal(reason: String, disableWifi: Boolean): JSONObject {
        val hadSession = sid != null
        val oldSid = sid
        sid = null
        suspended = false
        tokenHash = ""
        streams.values.forEach { closeStream(it, reason, notify = false) }
        streams.clear()
        var wifiLabel = "unknown"
        var setting: Int? = null
        var portClosed: Boolean? = null
        if (disableWifi && wifiDebug != null) {
            val off = wifiDebug.disableAndVerify()
            wifiLabel = off.wifiDebug
            setting = off.settingValue
            portClosed = off.portClosed
        } else if (!disableWifi) {
            wifiLabel = "left_on_by_request"
        }
        if (hadSession) {
            log("tcp_fwd phiên đóng ($reason) wifi_debug=$wifiLabel")
            if (oldSid != null) {
                sender(TcpForwardProtocol.frame(oldSid, "ended")
                    .put("reason", reason))
            }
        }
        return JSONObject().put("ok", true)
            .put("wifi_debug", wifiLabel)
            .put("verify", JSONObject()
                .put("setting", setting ?: JSONObject.NULL)
                .put("port_closed", portClosed ?: JSONObject.NULL))
    }

    /** Frame tcp_fwd từ VM. true nếu đã nhận xử lý (kể cả bỏ frame hỏng). */
    fun handleFrame(message: JSONObject): Boolean {
        if (!TcpForwardProtocol.isForwardFrame(message)) return false
        val currentSid = sid ?: return true
        if (message.optInt("v") != TcpForwardProtocol.VERSION ||
            message.optString("sid") != currentSid ||
            (!isActive && !suspended)
        ) {
            log("tcp_fwd bỏ frame sai phiên/phiên hết hạn")
            return true
        }
        when (message.optString("op")) {
            "ping" -> sender(TcpForwardProtocol.frame(currentSid, "pong")
                .put("t0", message.optLong("t0")))
            "end" -> synchronized(this) {
                stopInternal("vm_end", disableWifi = disableOnStop)
            }
            "resume" -> onResume(message, currentSid)
            "ack" -> streams[message.optInt("stream", -1)]?.let { st ->
                pruneUnacked(st, message.optInt("ack", -1))
            }
            "open" -> openStream(message, currentSid)
            "data" -> onData(message)
            "eof" -> streams[message.optInt("stream", -1)]?.let { st ->
                st.peerEof = true
                if (!st.writeQueue.offer(null)) {
                    closeStream(st, "write_queue_full", notify = true)
                }
            }
            "close" -> streams[message.optInt("stream", -1)]?.let {
                closeStream(it, "peer_close", notify = false)
            }
            "window" -> streams[message.optInt("stream", -1)]?.let { st ->
                pruneUnacked(st, message.optInt("ack", -1))
                val credit = message.optInt("credit", 0)
                if (credit in 1..4 * 1024 * 1024) {
                    synchronized(st.creditLock) {
                        st.sendCredit = minOf(
                            st.sendCredit + credit, 8 * 1024 * 1024)
                        st.creditLock.notifyAll()
                    }
                }
            }
            else -> log("tcp_fwd bỏ frame op lạ")
        }
        return true
    }

    private fun openStream(message: JSONObject, currentSid: String) {
        val streamId = message.optInt("stream", -1)
        fun fail(error: String) {
            sender(TcpForwardProtocol.frame(currentSid, "open_err")
                .put("stream", streamId).put("error", error))
        }
        if (streamId < 0) return
        if (!TcpForwardProtocol.tokenMatches(
                message.optString("token"), tokenHash)) {
            log("tcp_fwd open bị từ chối: token sai")
            fail("bad_token")
            return
        }
        if (streams.size >= maxStreams || streams.containsKey(streamId)) {
            fail("too_many_streams")
            return
        }
        // Đích: cổng phiên trên chính máy. adbd Gỡ lỗi Wi-Fi chỉ nghe
        // trên IP Wi-Fi của máy (không nghe loopback, chứng minh máy
        // thật 17/12: connect loopback fail, bytes_down=0), nên thử
        // loopback trước rồi IP IPv4 của giao diện mạng máy. Frame
        // không mang đích, token phiên vẫn bắt buộc.
        val hosts = mutableListOf("127.0.0.1")
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces.hasMoreElements()) {
                val addrs = ifaces.nextElement().inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is Inet4Address && !a.isLoopbackAddress) {
                        hosts.add(a.hostAddress ?: continue)
                    }
                }
            }
        }
        var socket: Socket? = null
        var lastErr: Exception? = null
        for (host in hosts.distinct()) {
            try {
                socket = Socket().apply {
                    tcpNoDelay = true
                    connect(InetSocketAddress(host, targetPort), 3_000)
                    soTimeout = 1_000
                }
                log("tcp_fwd nối đích $host:$targetPort")
                break
            } catch (e: Exception) {
                lastErr = e
            }
        }
        if (socket == null) {
            fail("connect_failed:${lastErr?.javaClass?.simpleName}")
            return
        }
        val st = StreamState(streamId, socket)
        streams[streamId] = st
        sender(TcpForwardProtocol.frame(currentSid, "opened")
            .put("stream", streamId)
            .put("window", TcpForwardProtocol.WINDOW))
        Thread({ pumpUp(st, currentSid) }, "tcpfwd-up-$streamId")
            .apply { isDaemon = true }.start()
        Thread({ pumpDown(st, currentSid) }, "tcpfwd-down-$streamId")
            .apply { isDaemon = true }.start()
    }

    /** adbd -> relay, tôn trọng credit VM cấp (backpressure thật). */
    private fun pumpUp(st: StreamState, sessionSid: String) {
        val input = st.socket.getInputStream()
        val buffer = ByteArray(TcpForwardProtocol.CHUNK)
        while (!st.closed.get()) {
            val credit = synchronized(st.creditLock) {
                while ((st.sendCredit <= 0 || suspended) &&
                    !st.closed.get()) {
                    st.creditLock.wait(1_000)
                }
                st.sendCredit
            }
            if (st.closed.get()) return
            val read = try {
                input.read(buffer, 0,
                    minOf(TcpForwardProtocol.CHUNK, credit))
            } catch (e: SocketTimeoutException) {
                continue
            } catch (e: Exception) {
                closeStream(st, "local_error", notify = true)
                return
            }
            if (read < 0) {                 // adbd EOF -> nửa đóng
                st.localEof = true
                sender(TcpForwardProtocol.frame(sessionSid, "eof")
                    .put("stream", st.id))
                maybeFinish(st)
                return
            }
            if (read == 0) continue
            synchronized(st.creditLock) { st.sendCredit -= read }
            st.lastActivityMs = System.currentTimeMillis()
            st.bytesUp.addAndGet(read.toLong())
            st.unacked[st.sendSeq] = buffer.copyOf(read)
            if (st.unacked.values.sumOf { it.size } >
                TcpForwardProtocol.WINDOW + TcpForwardProtocol.CHUNK) {
                closeStream(st, "unacked_overflow", notify = true)
                return
            }
            val sent = sender(TcpForwardProtocol.frame(sessionSid, "data")
                .put("stream", st.id).put("seq", st.sendSeq)
                .put("b64", TcpForwardProtocol.encodeData(buffer, read)))
            st.sendSeq++
            if (!sent) {
                // Relay vừa rớt: giữ unacked, treo chờ resume retransmit.
                onRelayDisconnected()
            }
        }
    }

    /** Hàng đợi ghi -> adbd; ghi xong mới cấp credit tiếp cho VM. */
    private fun pumpDown(st: StreamState, sessionSid: String) {
        val output: OutputStream = st.socket.getOutputStream()
        var creditPending = 0
        while (!st.closed.get()) {
            val item = try {
                st.writeQueue.poll(1, TimeUnit.SECONDS)
            } catch (e: InterruptedException) {
                return
            }
            if (item == null) {
                if (st.peerEof) {
                    try {
                        st.socket.shutdownOutput()
                    } catch (e: Exception) {
                        // socket đã đóng phía kia: bỏ qua
                    }
                    maybeFinish(st)
                    return
                }
                continue
            }
            try {
                output.write(item)
                output.flush()
            } catch (e: Exception) {
                closeStream(st, "local_write_error", notify = true)
                return
            }
            st.lastActivityMs = System.currentTimeMillis()
            creditPending += item.size
            if (creditPending >= TcpForwardProtocol.CHUNK) {
                synchronized(st.creditLock) {
                    st.recvCreditLeft += creditPending
                }
                sender(TcpForwardProtocol.frame(sessionSid, "window")
                    .put("stream", st.id).put("credit", creditPending)
                    .put("ack", st.recvSeq))
                creditPending = 0
            }
        }
    }

    private fun onData(message: JSONObject) {
        val st = streams[message.optInt("stream", -1)] ?: return
        val seq = message.optInt("seq", -1)
        if (seq < st.recvSeq) {
            // Retransmit sau resume của frame đã nhận: bỏ êm, ACK lại.
            sid?.let { sender(TcpForwardProtocol.frame(it, "ack")
                .put("stream", st.id).put("ack", st.recvSeq)) }
            return
        }
        if (seq != st.recvSeq) {
            log("tcp_fwd stream ${st.id} seq lệch, đóng")
            closeStream(st, "seq_gap", notify = true)
            return
        }
        val raw = TcpForwardProtocol.decodeData(message.optString("b64"))
        if (raw == null) {
            closeStream(st, "bad_frame", notify = true)
            return
        }
        synchronized(st.creditLock) {
            if (raw.size > st.recvCreditLeft) {
                closeStream(st, "credit_violation", notify = true)
                return
            }
            st.recvCreditLeft -= raw.size
        }
        st.recvSeq++
        st.bytesDown.addAndGet(raw.size.toLong())
        if (++st.sinceAck >= 8) {
            st.sinceAck = 0
            sid?.let { sender(TcpForwardProtocol.frame(it, "ack")
                .put("stream", st.id).put("ack", st.recvSeq)) }
        }
        st.lastActivityMs = System.currentTimeMillis()
        if (!st.writeQueue.offer(raw)) {
            closeStream(st, "write_queue_full", notify = true)
        }
    }

    private fun pruneUnacked(st: StreamState, ack: Int) {
        if (ack < 0) return
        st.unacked.keys.filter { it < ack }
            .forEach { st.unacked.remove(it) }
    }

    /**
     * VM resume sau khi relay nối lại (đổi mạng xong): kiểm token, báo
     * trạng thái đồng bộ (wifi_debug/port/stream/recv_seq), retransmit
     * phần VM chưa ACK. Stream VM không còn biết thì đóng phía máy.
     */
    private fun onResume(message: JSONObject, currentSid: String) {
        if (!TcpForwardProtocol.tokenMatches(
                message.optString("token"), tokenHash)) {
            log("tcp_fwd resume bị từ chối: token sai")
            return
        }
        val peerRecv = HashMap<Int, Int>()
        val arr = message.optJSONArray("streams")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                peerRecv[item.optInt("stream", -1)] =
                    item.optInt("recv_seq", 0)
            }
        }
        suspended = false
        val infos = org.json.JSONArray()
        streams.values.forEach { st ->
            infos.put(JSONObject().put("stream", st.id)
                .put("recv_seq", st.recvSeq).put("alive", true))
            val want = peerRecv[st.id]
            if (want == null) {
                closeStream(st, "peer_stream_gone", notify = false)
            } else {
                st.unacked.keys.sorted().forEach { seq ->
                    if (seq >= want) {
                        val raw = st.unacked[seq]
                        if (raw != null) {
                            sender(TcpForwardProtocol
                                .frame(currentSid, "data")
                                .put("stream", st.id).put("seq", seq)
                                .put("b64", TcpForwardProtocol
                                    .encodeData(raw, raw.size)))
                        }
                    } else {
                        st.unacked.remove(seq)
                    }
                }
            }
            synchronized(st.creditLock) { st.creditLock.notifyAll() }
        }
        sender(TcpForwardProtocol.frame(currentSid, "resumed")
            .put("streams", infos)
            .put("wifi_debug", if (autoWifiDebug) "on" else "unknown")
            .put("port", targetPort))
        log("tcp_fwd resume xong, đồng bộ trạng thái về VM")
    }

    private fun maybeFinish(st: StreamState) {
        if (st.localEof && st.peerEof) {
            closeStream(st, "eof_both", notify = true)
        }
    }

    private fun closeStream(st: StreamState, reason: String,
                            notify: Boolean) {
        if (!st.closed.compareAndSet(false, true)) return
        streams.remove(st.id)
        synchronized(st.creditLock) { st.creditLock.notifyAll() }
        if (notify) {
            sid?.let { currentSid ->
                sender(TcpForwardProtocol.frame(currentSid, "close")
                    .put("stream", st.id).put("reason", reason))
            }
        }
        try {
            st.socket.close()
        } catch (e: Exception) {
            // đã đóng: bỏ qua
        }
        log("tcp_fwd stream ${st.id} đóng ($reason) " +
            "up=${st.bytesUp.get()}B down=${st.bytesDown.get()}B")
    }

    /** TTL phiên, idle stream, cổng pause: kiểm mỗi giây. */
    private fun startWatchdog() {
        if (!watchdogRunning.compareAndSet(false, true)) return
        Thread({
            try {
                while (sid != null) {
                    Thread.sleep(1_000)
                    val now = System.currentTimeMillis()
                    when {
                        suspended && now >= suspendDeadlineMs ->
                            synchronized(this) {
                                stopInternal("suspend_grace_expired",
                                    disableWifi = disableOnStop)
                            }
                        isPaused() -> synchronized(this) {
                            stopInternal("paused_by_user",
                                disableWifi = disableOnStop)
                        }
                        now >= deadlineMs -> synchronized(this) {
                            stopInternal("ttl_expired",
                                disableWifi = disableOnStop)
                        }
                        else -> streams.values.forEach { st ->
                            if (now - st.lastActivityMs >
                                TcpForwardProtocol.IDLE_TIMEOUT_MS) {
                                closeStream(st, "idle_timeout",
                                    notify = true)
                            }
                        }
                    }
                }
            } catch (e: InterruptedException) {
                // watchdog dừng theo phiên
            } finally {
                watchdogRunning.set(false)
            }
        }, "tcpfwd-watchdog").apply { isDaemon = true }.start()
    }

    private fun err(error: String): JSONObject =
        JSONObject().put("ok", false).put("error", error)
}
