package vn.motcham.dieukhien.livestream

import android.content.Context
import android.content.Intent
import android.view.Surface
import org.json.JSONArray
import org.json.JSONObject
import vn.motcham.dieukhien.Prefs
import java.security.SecureRandom

/**
 * Cửa vào duy nhất của tính năng xem trực tiếp cho coordinator tích hợp
 * vào CommandExecutor. Ba lệnh JSON:
 *
 *   live_start  {max_dimension?, fps?, bitrate_kbps?, max_clients?,
 *                timeout_min?, no_client_timeout_s?, port?, display_id?}
 *               -> {ok, state, pin, token_once, url_hint, note}
 *                  (màn hình điện thoại hiện hộp xin phép ghi màn hình;
 *                   gọi live_status để lấy URL cuối cùng sau khi bind)
 *   live_stop   {reason?} -> {ok, state}
 *   live_status {} -> {ok, state, url, urls, pin, clients, stats, ...}
 *
 * Chế độ màn hình ảo (lane A): startExternalSurface() nhận callback
 * Surface của encoder để lane A gắn VirtualDisplay của nó vào; callback
 * được gọi lại với Surface mới nếu encoder đổi kích thước. Không cần
 * xin phép MediaProjection ở chế độ này.
 */
object LiveStreamManager {

    enum class State { IDLE, STARTING, WAITING_CONSENT, STREAMING, STOPPING }

    private val lock = Any()
    private val random = SecureRandom()

    @Volatile var state: State = State.IDLE
        private set
    @Volatile var config: LiveConfig = LiveConfig()
        private set
    @Volatile var sessionId: String = ""
        private set
    @Volatile var pin: String = ""
        private set
    @Volatile var oneTimeToken: String = ""
        private set
    @Volatile var startedAtMs: Long = 0L
        private set
    @Volatile var lastError: String = ""
        private set
    @Volatile var lastStopReason: String = ""
        private set
    @Volatile var stats: LiveStats? = null
        private set
    @Volatile var server: LiveServer? = null
        private set
    @Volatile var encoder: ScreenEncoder? = null
        private set
    @Volatile var relayClient: LiveRelayClient? = null
        private set
    @Volatile var authGate: LiveAuthGate? = null
        private set
    /** URL trang xem qua relay (https://<relay>/live), rỗng nếu không dùng relay. */
    @Volatile var relayViewerUrl: String = ""
        private set
    @Volatile internal var relayWsUrl: String = ""
        private set
    @Volatile internal var relayKey: String = ""
        private set

    @Volatile internal var externalWidth: Int = 0
        private set
    @Volatile internal var externalHeight: Int = 0
        private set
    @Volatile internal var externalSurfaceConsumer: ((Surface) -> Unit)? = null
        private set
    @Volatile internal var externalStopCallback: (() -> Unit)? = null
        private set

    val isActive: Boolean get() = state != State.IDLE

    /** Coordinator chỉ cần gắn 3 dòng này vào when(cmd) của CommandExecutor. */
    fun handleCommand(context: Context, cmd: String, args: JSONObject): JSONObject? = when (cmd) {
        "live_start" -> start(context, args)
        "live_stop" -> stop(context, args.optString("reason").ifBlank { "lệnh live_stop" })
        "live_status" -> status()
        else -> null
    }

    fun start(context: Context, args: JSONObject): JSONObject {
        val cfg = LiveConfig.fromJson(args)
        if (cfg.mode == LiveConfig.MODE_EXTERNAL) {
            return errorJson(
                "mode=external cần Surface màn hình ảo nên không gọi qua JSON được; " +
                    "lane A dùng LiveStreamManager.startExternalSurface() trong code.",
            )
        }
        synchronized(lock) {
            if (state == State.WAITING_CONSENT) {
                // Gọi lại khi đang chờ anh bấm Cho phép: hiện lại hộp xin phép.
                launchConsent(context)
                return status().put("note", "Đang chờ anh bấm Cho phép trên điện thoại; đã hiện lại hộp xin phép.")
            }
            if (isActive) {
                return status().put("already_running", true)
                    .put("note", "Phiên xem trực tiếp đang chạy; live_stop trước nếu muốn mở phiên mới.")
            }
            beginSessionLocked(context, cfg)
        }
        if (cfg.useRelay && !cfg.useLan && relayWsUrl.isEmpty()) {
            val message = lastError.ifBlank { "Chưa có địa chỉ relay để xem từ xa." }
            onServiceStopped("relay unavailable", message)
            return errorJson(message)
        }
        return launchServiceAndConsent(context)
    }

    fun startExternalSurface(
        context: Context,
        args: JSONObject,
        onSurface: (Surface) -> Unit,
        onStop: (() -> Unit)? = null,
        displayWidth: Int = 0,
        displayHeight: Int = 0,
    ): JSONObject {
        val cfg = LiveConfig.fromJson(args).copy(mode = LiveConfig.MODE_EXTERNAL)
        synchronized(lock) {
            if (isActive) {
                return status().put("already_running", true)
            }
            externalSurfaceConsumer = onSurface
            externalStopCallback = onStop
            externalWidth = displayWidth
            externalHeight = displayHeight
            beginSessionLocked(context, cfg)
        }
        val result = launchService(context)
        if (!result.optBoolean("ok")) {
            synchronized(lock) {
                externalSurfaceConsumer = null
                externalStopCallback = null
            }
        }
        return result
    }

    fun stop(context: Context, reason: String): JSONObject {
        synchronized(lock) {
            if (!isActive) {
                return JSONObject().put("ok", true).put("state", stateName())
                    .put("note", "Không có phiên xem trực tiếp nào đang chạy.")
            }
            state = State.STOPPING
            lastStopReason = reason
        }
        val intent = Intent(context, LiveForegroundService::class.java).apply {
            action = LiveForegroundService.ACTION_STOP
            putExtra(LiveForegroundService.EXTRA_SESSION_ID, sessionId)
            putExtra(LiveForegroundService.EXTRA_REASON, reason)
        }
        try {
            context.startService(intent)
        } catch (e: Exception) {
            // Bị chặn mở service từ nền: dừng thẳng service, onDestroy dọn dẹp.
            try {
                context.stopService(Intent(context, LiveForegroundService::class.java))
            } catch (ignored: Exception) { /* bỏ qua */ }
        }
        return JSONObject().put("ok", true).put("state", stateName()).put("reason", reason)
    }

    fun status(): JSONObject {
        val srv = server
        val json = JSONObject()
        json.put("ok", true)
        json.put("state", stateName())
        json.put("mode", config.mode)
        json.put("display_id", config.displayId)
        json.put("session_id", sessionId)
        json.put("consent_pending", state == State.WAITING_CONSENT)
        json.put("started_at_ms", startedAtMs)
        json.put("last_error", lastError)
        json.put("last_stop_reason", lastStopReason)
        json.put("config", config.toJson())
        if (isActive) {
            json.put("pin", pin)
            val urls = srv?.httpsUrls.orEmpty()
            json.put("urls", JSONArray().apply {
                urls.forEach {
                    put(JSONObject().put("url", it.url).put("kind", it.kind))
                }
            })
            json.put("http_urls", JSONArray().apply {
                srv?.httpUrls.orEmpty().forEach {
                    put(JSONObject().put("url", it.url).put("kind", it.kind))
                }
            })
            val primary = urls.firstOrNull()
            if (primary != null) {
                json.put("url", primary.url)
                if (srv != null && !srv.tokenConsumed()) {
                    // Link bấm một lần vào thẳng, khỏi nhập PIN; dùng một lần là hết.
                    json.put("url_with_token", primary.url + "?t=" + oneTimeToken)
                }
            }
            json.put("cert_fingerprint_sha256", srv?.certFingerprint ?: "")
            val lanClients = srv?.activeClients() ?: 0
            val relayClients = relayClient?.activeViewers() ?: 0
            json.put("clients", lanClients + relayClients)
            json.put("clients_lan", lanClients)
            json.put("clients_relay", relayClients)
            json.put("transport", config.transport)
            json.put("relay_state", relayClient?.state ?: if (config.useRelay) "connecting" else "off")
            if (relayViewerUrl.isNotEmpty()) {
                json.put("relay_url", relayViewerUrl)
                if (authGate?.tokenConsumed() == false) {
                    json.put("relay_url_with_token", relayViewerUrl + "?t=" + oneTimeToken)
                }
                // Đường chính là relay: url chính trỏ relay, LAN là url phụ trễ thấp.
                json.put("url", relayViewerUrl)
                if (authGate?.tokenConsumed() == false) {
                    json.put("url_with_token", relayViewerUrl + "?t=" + oneTimeToken)
                }
            }
        }
        stats?.let {
            val totalClients = (srv?.activeClients() ?: 0) + (relayClient?.activeViewers() ?: 0)
            json.put("stats", it.toJson(System.nanoTime() / 1_000_000L, totalClients))
        }
        json.put(
            "flag_secure_note",
            "App ngân hàng/màn hình khóa dùng FLAG_SECURE sẽ hiện đen trong trang xem; " +
                "đó là cơ chế bảo vệ của Android, không phải lỗi kết nối.",
        )
        return json
    }

    // ------------------------------------------------------------------
    // Nội bộ: service gọi lại các hàm này
    // ------------------------------------------------------------------

    internal fun registerRuntime(srv: LiveServer?, enc: ScreenEncoder?) {
        if (srv != null) server = srv
        if (enc != null) encoder = enc
    }

    internal fun registerRelay(client: LiveRelayClient?) {
        relayClient = client
    }

    internal fun markWaitingConsent() {
        if (state == State.STARTING) state = State.WAITING_CONSENT
    }

    internal fun markStreaming() {
        if (isActive) state = State.STREAMING
    }

    internal fun noteError(message: String) {
        lastError = message
        stats?.log("error: $message")
    }

    internal fun onServiceStopped(reason: String, error: String?) {
        synchronized(lock) {
            state = State.IDLE
            lastStopReason = reason
            if (!error.isNullOrBlank()) lastError = error
            server = null
            encoder = null
            relayClient = null
            authGate = null
            relayKey = ""
            externalSurfaceConsumer = null
            externalStopCallback = null
            externalWidth = 0
            externalHeight = 0
            pin = ""
            oneTimeToken = ""
            // Giữ stats + sessionId của phiên vừa xong để live_status
            // còn số liệu đối chiếu sau khi tắt.
        }
    }

    // ------------------------------------------------------------------

    private fun beginSessionLocked(context: Context, cfg: LiveConfig) {
        config = cfg
        sessionId = randomHex(8)
        pin = "%06d".format(random.nextInt(1_000_000))
        oneTimeToken = randomHex(12)
        startedAtMs = System.currentTimeMillis()
        lastError = ""
        lastStopReason = ""
        val newStats = LiveStats(System.nanoTime() / 1_000_000L)
        stats = newStats
        authGate = LiveAuthGate(
            pin = pin,
            oneTimeToken = oneTimeToken,
            sessionTtlMs = cfg.sessionMaxMs,
            maxSessions = cfg.maxClients + 2,
            stats = newStats,
        )
        server = null
        encoder = null
        relayClient = null
        // Suy địa chỉ relay từ địa chỉ điều khiển hiện tại:
        // wss://<host>/phone -> wss://<host>/live-phone + https://<host>/live
        relayWsUrl = ""
        relayViewerUrl = ""
        relayKey = ""
        if (cfg.useRelay) {
            val serverUrl = Prefs.serverUrl(context)
            val host = serverUrl.removePrefix("wss://").substringBefore('/').substringBefore('?')
            if (serverUrl.startsWith("wss://") && host.isNotEmpty()) {
                relayWsUrl = "wss://$host/live-phone"
                relayViewerUrl = "https://$host/live"
                relayKey = Prefs.pairingKey(context)
            } else {
                lastError = "Địa chỉ relay hiện tại không phải wss:// nên chưa xem qua relay được; " +
                    "dùng transport=lan trong nhà hoặc khôi phục địa chỉ relay."
            }
        }
        state = State.STARTING
    }

    private fun launchServiceAndConsent(context: Context): JSONObject {
        val result = launchService(context)
        if (result.optBoolean("ok")) {
            // KHÔNG hiện hộp xin phép ngay: Android 16/HyperOS đòi FGS
            // (specialUse) dựng xong trước, anh bấm Cho phép xong service
            // mới nâng loại mediaProjection rồi getMediaProjection.
            // LiveForegroundService gọi launchConsentNow() khi sẵn sàng.
            result.put(
                "note",
                "Đang dựng dịch vụ xem; hộp xin phép ghi màn hình sẽ hiện ngay sau, anh bấm Bắt đầu ngay. " +
                    "Gọi live_status để lấy URL cuối cùng rồi mở bằng Chrome/Edge, nhập PIN hoặc dùng link token một lần.",
            )
        }
        return result
    }

    /** Service gọi khi FGS đã lên và đường LAN sẵn sàng (mirror). */
    internal fun launchConsentNow(context: Context) {
        if (state == State.STARTING || state == State.WAITING_CONSENT) {
            launchConsent(context)
        }
    }

    private fun launchService(context: Context): JSONObject {
        val intent = Intent(context, LiveForegroundService::class.java).apply {
            action = LiveForegroundService.ACTION_START
            putExtra(LiveForegroundService.EXTRA_SESSION_ID, sessionId)
        }
        return try {
            context.startForegroundService(intent)
            val hint = if (config.useRelay && relayViewerUrl.isNotEmpty()) {
                relayViewerUrl
            } else {
                predictedUrl()
            }
            JSONObject().apply {
                put("ok", true)
                put("state", stateName())
                put("session_id", sessionId)
                put("pin", pin)
                put("token_once", oneTimeToken)
                if (hint != null) put("url_hint", hint + "?t=" + oneTimeToken)
                put("mode", config.mode)
                put("transport", config.transport)
                if (relayViewerUrl.isNotEmpty()) put("relay_url", relayViewerUrl)
                put("display_id", config.displayId)
            }
        } catch (e: Exception) {
            val message = "Không mở được dịch vụ xem trực tiếp: ${e.message}"
            onServiceStopped("start failed", message)
            errorJson(message)
        }
    }

    private fun launchConsent(context: Context) {
        val intent = Intent(context, LiveConsentActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(LiveConsentActivity.EXTRA_SESSION_ID, sessionId)
        }
        try {
            context.startActivity(intent)
            markWaitingConsent()
        } catch (e: Exception) {
            noteError(
                "Không hiện được hộp xin phép ghi màn hình (${e.message}). " +
                    "Anh mở app Một Chạm rồi gọi live_start lại.",
            )
        }
    }

    private fun predictedUrl(): String? {
        val candidate = NetAddrs.candidates().firstOrNull() ?: return null
        return "https://${candidate.address.hostAddress}:${config.httpsPort}/"
    }

    private fun stateName(): String = state.name.lowercase()

    private fun randomHex(bytes: Int): String =
        ByteArray(bytes).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }

    private fun errorJson(message: String): JSONObject =
        JSONObject().put("ok", false).put("state", stateName()).put("error", message)
}
