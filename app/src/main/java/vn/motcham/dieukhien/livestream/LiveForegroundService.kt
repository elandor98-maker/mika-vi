package vn.motcham.dieukhien.livestream

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Surface
import android.view.WindowManager
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Dịch vụ nền giữ phiên xem trực tiếp: foreground service loại
 * mediaProjection (chế độ mirror) hoặc specialUse (chế độ màn hình ảo
 * lane A), thông báo thường trực có nút Dừng, tự tắt khi hết giờ /
 * không còn người xem / anh bấm dừng trên thông báo hay trang web.
 *
 * Thứ tự Android 14+/16: FGS specialUse trước, hiện hộp xin phép,
 * anh Cho phép xong nâng FGS mediaProjection, rồi mới
 * getMediaProjection và createVirtualDisplay (mỗi giấy phép
 * chỉ dùng một lần cho mỗi việc). Coordinator khai manifest:
 * FOREGROUND_SERVICE_MEDIA_PROJECTION + service này với
 * foregroundServiceType="mediaProjection|specialUse".
 */
class LiveForegroundService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private val cleanedUp = AtomicBoolean(false)
    @Volatile private var sessionId: String = ""
    @Volatile private var server: LiveServer? = null
    @Volatile private var relay: LiveRelayClient? = null
    @Volatile private var everHadViewer = false
    @Volatile private var lastViewerLeftNanoMs = 0L
    @Volatile private var encoder: ScreenEncoder? = null
    @Volatile private var projection: MediaProjection? = null
    @Volatile private var virtualDisplay: VirtualDisplay? = null
    @Volatile private var wakeLock: PowerManager.WakeLock? = null

    @Volatile private var sessionStartedElapsedMs = 0L
    @Volatile private var consentDeadlineElapsedMs = 0L
    @Volatile private var streamingSinceElapsedMs = 0L
    private var cleanWindowsInRow = 0
    private var lastDroppedSeen = 0L

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            // Anh bấm dừng ghi màn hình ở thanh trạng thái, hoặc hệ thống thu hồi.
            handler.post { stopSession("MediaProjection bị dừng từ hệ thống/anh", null) }
        }
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            checkTimeouts()
            if (!cleanedUp.get()) handler.postDelayed(this, 1_000L)
        }
    }

    private val adaptRunnable = object : Runnable {
        override fun run() {
            adaptBitrate()
            if (!cleanedUp.get()) handler.postDelayed(this, 2_000L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID, "Xem trực tiếp màn hình", NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Hiện khi màn hình đang được xem trực tiếp trong mạng nhà"
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // startForegroundService bắt buộc gọi startForeground ngay,
        // kể cả khi sắp dừng vì intent lạ/phiên cũ.
        val foregroundOk = startForegroundNow()
        val action = intent?.action
        val intentSession = intent?.getStringExtra(EXTRA_SESSION_ID).orEmpty()
        if (!LiveStreamManager.isActive || intentSession != LiveStreamManager.sessionId) {
            // Intent của phiên cũ (vd bấm Dừng chậm, kết quả xin phép đến
            // muộn): bỏ qua, tuyệt đối không giết phiên đang chạy.
            if (!LiveStreamManager.isActive) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            return START_NOT_STICKY
        }
        if (!foregroundOk) {
            stopSession(
                "Không dựng được foreground service",
                "Thiếu quyền/loại foreground service mediaProjection trong manifest.",
            )
            return START_NOT_STICKY
        }
        when (action) {
            ACTION_START -> beginSession(intentSession)
            ACTION_GRANTED -> {
                // Android 14+/16: chỉ SAU khi anh bấm Cho phép mới được
                // nâng FGS lên loại mediaProjection, và phải nâng TRƯỚC
                // getMediaProjection/createVirtualDisplay. Nâng sớm lúc
                // chưa có giấy phép bị hệ thống từ chối trên HyperOS.
                if (!promoteToMediaProjection()) {
                    stopSession(
                        "Không nâng được foreground service mediaProjection",
                        "Kiểm tra quyền FOREGROUND_SERVICE_MEDIA_PROJECTION + " +
                            "foregroundServiceType=mediaProjection|specialUse trong manifest.",
                    )
                } else {
                    onConsentGranted(intent)
                }
            }
            ACTION_DENIED -> stopSession(
                "Anh đã từ chối ghi màn hình",
                "Anh bấm từ chối ở hộp xin phép ghi màn hình nên phiên xem chưa mở.",
            )
            ACTION_STOP -> stopSession(
                intent.getStringExtra(EXTRA_REASON) ?: "lệnh dừng",
                null,
            )
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Xoay máy: chỉ mirror màn chính mới đổi kích thước encoder;
        // màn hình ảo giữ nguyên cỡ của nó.
        if (LiveStreamManager.config.mode == LiveConfig.MODE_EXTERNAL) return
        val enc = encoder ?: return
        val (w, h) = displaySize()
        enc.requestResize(w, h, LiveStreamManager.config.maxDimension)
    }

    override fun onDestroy() {
        // HyperOS giết nền / stopService từ manager: dọn dẹp ở đây nếu
        // stopSession chưa chạy. Không tự khởi động lại (START_NOT_STICKY)
        // vì giấy phép ghi màn hình đã dùng không tái sử dụng được.
        if (!cleanedUp.get()) {
            cleanup("dịch vụ bị hệ thống dừng", null)
        }
        super.onDestroy()
    }

    // ------------------------------------------------------------------

    private fun beginSession(intentSession: String) {
        if (sessionId == intentSession && server != null) return // intent trùng
        sessionId = intentSession
        cleanedUp.set(false)
        sessionStartedElapsedMs = SystemClock.elapsedRealtime()
        val config = LiveStreamManager.config
        val stats = LiveStreamManager.stats ?: LiveStats(System.nanoTime() / 1_000_000L)
        consentDeadlineElapsedMs = sessionStartedElapsedMs + config.consentTimeoutMs
        acquireWakeLock(config.sessionMaxMs + 60_000L)
        updateNotification("Đang mở trang xem trong mạng nhà…")
        stats.log("service begin mode=${config.mode} display_id=${config.displayId}")

        // Mở các đường truyền trên luồng riêng, không chặn main:
        // relay = điện thoại nối ra (đường chính), LAN = bind IP riêng.
        // Một đường hỏng mà đường kia sống thì phiên vẫn chạy.
        Thread({
            val gate = LiveStreamManager.authGate
            var lanError: String? = null
            var relayError: String? = null
            if (config.useLan) {
                try {
                    val srv = LiveServer(
                        config = config,
                        stats = stats,
                        authGate = gate ?: throw IllegalStateException("Thiếu cổng xác thực."),
                        pageProvider = { loadPageBytes() },
                        callbacks = serverCallbacks,
                    )
                    srv.start()
                    server = srv
                    LiveStreamManager.registerRuntime(srv, null)
                } catch (e: Exception) {
                    lanError = e.message
                    stats.log("LAN server failed: ${e.message}")
                }
            }
            if (config.useRelay) {
                try {
                    if (LiveStreamManager.relayWsUrl.isEmpty()) {
                        throw IllegalStateException(
                            LiveStreamManager.lastError.ifBlank { "Chưa có địa chỉ relay." },
                        )
                    }
                    val client = LiveRelayClient(
                        config = config,
                        stats = stats,
                        authGate = gate ?: throw IllegalStateException("Thiếu cổng xác thực."),
                        relayWsUrl = LiveStreamManager.relayWsUrl,
                        relayKey = LiveStreamManager.relayKey,
                        sessionId = sessionId,
                        callbacks = relayCallbacks,
                    )
                    relay = client
                    LiveStreamManager.registerRelay(client)
                    client.start()
                } catch (e: Exception) {
                    relayError = e.message
                    stats.log("relay client failed: ${e.message}")
                }
            }
            val lanOk = server != null
            val relayOk = relay != null
            handler.post {
                if (cleanedUp.get()) {
                    server?.stop()
                    relay?.close()
                    return@post
                }
                if (!lanOk && !relayOk) {
                    stopSession(
                        "Không mở được đường xem nào",
                        listOfNotNull(lanError, relayError).joinToString(" | "),
                    )
                    return@post
                }
                if (lanError != null) {
                    LiveStreamManager.noteError("Đường LAN hỏng ($lanError); vẫn xem qua relay.")
                }
                if (relayError != null) {
                    LiveStreamManager.noteError("Đường relay hỏng ($relayError); vẫn xem trong nhà qua LAN.")
                }
                handler.postDelayed(tickRunnable, 1_000L)
                handler.postDelayed(adaptRunnable, 2_000L)
                // Anh bấm Cho phép nhanh hơn lúc mở đường truyền xong:
                // phát lại cấu hình codec + xin keyframe.
                encoder?.let { enc ->
                    enc.codecConfigSnapshot()?.let { cfg ->
                        val wire = LiveWire.configWire(cfg, enc.width, enc.height)
                        server?.broadcastConfigWire(wire, enc.width, enc.height)
                        relay?.broadcastConfigWire(wire, enc.width, enc.height)
                    }
                    enc.requestKeyFrame("transport ready after encoder")
                }
                if (config.mode == LiveConfig.MODE_EXTERNAL) {
                    startExternalEncoder()
                } else {
                    LiveStreamManager.markWaitingConsent()
                    updateNotification("Đang chờ anh bấm Cho phép ghi màn hình")
                    // FGS specialUse đã lên + LAN đã bind: giờ mới hiện
                    // hộp xin phép (thứ tự đúng Android 16).
                    LiveStreamManager.launchConsentNow(this@LiveForegroundService)
                }
            }
        }, "motcham-live-transport").apply { isDaemon = true; start() }
    }

    private fun onConsentGranted(intent: Intent?) {
        if (projection != null) return // giấy phép chỉ dùng một lần
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(EXTRA_PROJECTION_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_PROJECTION_DATA)
        }
        if (data == null) {
            stopSession("Thiếu dữ liệu xin phép", "Hộp xin phép không trả dữ liệu ghi màn hình.")
            return
        }
        Thread({
            try {
                val manager = getSystemService(MediaProjectionManager::class.java)
                val proj = manager.getMediaProjection(resultCode, data)
                proj.registerCallback(projectionCallback, handler)
                projection = proj
                val enc = createEncoder()
                val surface = enc.start(displaySize().first, displaySize().second, LiveStreamManager.config)
                encoder = enc
                LiveStreamManager.registerRuntime(null, enc)
                val dpi = resources.displayMetrics.densityDpi
                virtualDisplay = proj.createVirtualDisplay(
                    "MotChamLive",
                    enc.width, enc.height, dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    surface, null, handler,
                )
                streamingSinceElapsedMs = SystemClock.elapsedRealtime()
                LiveStreamManager.markStreaming()
                enc.requestKeyFrame("session start")
                handler.post { updateNotification("Đang xem trực tiếp — chờ người vào xem") }
                LiveStreamManager.stats?.log(
                    "virtual display ${enc.width}x${enc.height} dpi=$dpi created",
                )
            } catch (e: Exception) {
                handler.post {
                    stopSession("Không bắt đầu ghi màn hình được", e.message)
                }
            }
        }, "motcham-live-projection").apply { isDaemon = true; start() }
    }

    private fun startExternalEncoder() {
        Thread({
            try {
                val consumer = LiveStreamManager.externalSurfaceConsumer
                    ?: throw IllegalStateException("Lane A chưa cấp callback Surface.")
                val enc = createEncoder()
                // Kích thước màn hình ảo thật (helper báo), không lấy màn chính.
                val ew = LiveStreamManager.externalWidth
                val eh = LiveStreamManager.externalHeight
                val (w, h) = if (ew > 0 && eh > 0) ew to eh else displaySize()
                val surface = enc.start(w, h, LiveStreamManager.config)
                encoder = enc
                LiveStreamManager.registerRuntime(null, enc)
                consumer(surface)
                streamingSinceElapsedMs = SystemClock.elapsedRealtime()
                LiveStreamManager.markStreaming()
                enc.requestKeyFrame("external session start")
                handler.post { updateNotification("Đang xem trực tiếp màn hình ảo — chờ người vào xem") }
            } catch (e: Exception) {
                handler.post {
                    stopSession("Không bắt đầu mã hóa màn hình ảo được", e.message)
                }
            }
        }, "motcham-live-external").apply { isDaemon = true; start() }
    }

    private fun createEncoder(): ScreenEncoder {
        val stats = LiveStreamManager.stats ?: LiveStats(System.nanoTime() / 1_000_000L)
        return ScreenEncoder(stats, object : ScreenEncoder.Listener {
            override fun onCodecConfig(configAnnexB: ByteArray, width: Int, height: Int) {
                val wire = LiveWire.configWire(configAnnexB, width, height)
                server?.broadcastConfigWire(wire, width, height)
                relay?.broadcastConfigWire(wire, width, height)
            }

            override fun onFrame(annexB: ByteArray, isKeyFrame: Boolean, ptsUs: Long) {
                val wire = LiveWire.frameWire(annexB, isKeyFrame, ptsUs)
                server?.broadcastFrameWire(wire, isKeyFrame)
                relay?.broadcastFrameWire(wire, isKeyFrame)
            }

            override fun onEncoderError(message: String) {
                handler.post { stopSession("Bộ mã hóa lỗi", message) }
            }

            override fun onSurfaceReplaced(newSurface: Surface) {
                val vd = virtualDisplay
                if (vd != null) {
                    try {
                        val enc = encoder
                        if (enc != null) {
                            vd.resize(enc.width, enc.height, resources.displayMetrics.densityDpi)
                        }
                        vd.setSurface(newSurface)
                    } catch (e: Exception) {
                        LiveStreamManager.stats?.log("vd setSurface failed: ${e.message}")
                    }
                } else {
                    // Chế độ màn hình ảo: lane A gắn lại VD của nó vào surface mới.
                    try {
                        LiveStreamManager.externalSurfaceConsumer?.invoke(newSurface)
                    } catch (e: Exception) {
                        LiveStreamManager.stats?.log("external surface reattach failed: ${e.message}")
                    }
                }
            }
        })
    }

    private fun activeViewers(): Int =
        (server?.activeClients() ?: 0) + (relay?.activeViewers() ?: 0)

    private fun noteViewerJoined() {
        everHadViewer = true
        handler.post {
            updateNotification("Đang xem trực tiếp — ${activeViewers()} người đang xem")
        }
    }

    private fun noteViewerLeft() {
        if (activeViewers() == 0) {
            lastViewerLeftNanoMs = System.nanoTime() / 1_000_000L
        }
        handler.post {
            updateNotification(
                if (activeViewers() > 0) "Đang xem trực tiếp — ${activeViewers()} người đang xem"
                else "Đang xem trực tiếp — chờ người vào xem",
            )
        }
    }

    private val relayCallbacks = object : LiveRelayClient.Callbacks {
        override fun onViewerJoined(activeViewers: Int) = noteViewerJoined()
        override fun onViewerLeft(activeViewers: Int) = noteViewerLeft()
        override fun onStopRequested(source: String) {
            handler.post { stopSession("Anh bấm Dừng trên trang xem ($source)", null) }
        }
        override fun onKeyframeRequested(reason: String) {
            encoder?.requestKeyFrame(reason)
        }
        override fun onClientFeedback(decodeQueue: Int) { /* adapt đọc theo nhịp */ }
        override fun onRelayState(state: String) {
            handler.post {
                if (state == LiveRelayClient.STATE_RECONNECTING) {
                    updateNotification("Mất mạng relay, đang nối lại…")
                }
            }
        }
        override fun onRelayDownFinal(reason: String) {
            handler.post {
                if (server != null) {
                    // Còn đường LAN trong nhà: stream tiếp, chỉ báo relay mất.
                    LiveStreamManager.noteError("Mất relay ($reason); vẫn xem được trong nhà qua LAN.")
                    updateNotification("Mất relay — vẫn xem được trong nhà")
                } else {
                    // Dừng stream sạch; việc nền khác trên máy không bị đụng.
                    stopSession(
                        "Mất mạng relay quá 60 giây, đã dừng stream sạch",
                        reason,
                    )
                }
            }
        }
    }

    private val serverCallbacks = object : LiveServer.Callbacks {
        override fun onClientJoined(activeClients: Int) = noteViewerJoined()
        override fun onClientLeft(activeClients: Int) = noteViewerLeft()
        override fun onStopRequested(source: String) {
            handler.post { stopSession("Anh bấm Dừng trên trang xem ($source)", null) }
        }
        override fun onKeyframeRequested(reason: String) {
            encoder?.requestKeyFrame(reason)
        }
        override fun onClientFeedback(decodeQueue: Int) { /* adapt đọc theo nhịp */ }
    }

    // ------------------------------------------------------------------
    // Hẹn giờ tắt + thích ứng bitrate
    // ------------------------------------------------------------------

    private fun checkTimeouts() {
        if (cleanedUp.get()) return
        val now = SystemClock.elapsedRealtime()
        val config = LiveStreamManager.config
        if (server == null && relay == null) return
        when {
            now - sessionStartedElapsedMs > config.sessionMaxMs ->
                stopSession("Hết thời gian tối đa của phiên xem", null)
            LiveStreamManager.state == LiveStreamManager.State.WAITING_CONSENT &&
                now > consentDeadlineElapsedMs ->
                stopSession(
                    "Quá lâu chưa bấm Cho phép ghi màn hình",
                    "Anh chưa bấm Cho phép trong ${config.consentTimeoutMs / 1000} giây nên phiên tự đóng.",
                )
            streamingSinceElapsedMs > 0 && !everHadViewer &&
                now - streamingSinceElapsedMs > config.firstClientTimeoutMs ->
                stopSession("Không ai vào xem trong thời gian chờ", null)
            config.noClientTimeoutMs > 0 && everHadViewer && activeViewers() == 0 &&
                lastViewerLeftNanoMs > 0 &&
                System.nanoTime() / 1_000_000L - lastViewerLeftNanoMs > config.noClientTimeoutMs ->
                stopSession("Không còn người xem", null)
        }
    }

    /**
     * Thích ứng bitrate theo tín hiệu nghẽn thật: khung bị thả, thời gian
     * ghi socket, hàng đợi giải mã phía trình duyệt. Hạ nhanh khi nghẽn,
     * tăng chậm khi sạch 3 nhịp liên tiếp, không vượt mức cấu hình đầu.
     */
    private fun adaptBitrate() {
        val enc = encoder ?: return
        val stats = LiveStreamManager.stats ?: return
        if (activeViewers() == 0) return
        val droppedNow = stats.droppedFrames.get()
        val droppedInWindow = droppedNow - lastDroppedSeen
        lastDroppedSeen = droppedNow
        val nowNanoMs = System.nanoTime() / 1_000_000L
        val lanFeedbackFresh = server?.let {
            it.lastFeedbackElapsedMs > 0 && nowNanoMs - it.lastFeedbackElapsedMs < 5_000L &&
                it.lastFeedbackDecodeQueue > 3
        } ?: false
        val relayFeedbackFresh = relay?.let {
            it.lastFeedbackNanoMs > 0 && nowNanoMs - it.lastFeedbackNanoMs < 5_000L &&
                it.lastFeedbackDecodeQueue > 3
        } ?: false
        val congested = droppedInWindow > 2 ||
            stats.socketWriteMsEma > 40.0 ||
            (relay?.queueBytes() ?: 0L) > 256_000L ||
            lanFeedbackFresh || relayFeedbackFresh
        val current = enc.currentBitrateBps()
        if (congested) {
            cleanWindowsInRow = 0
            enc.setBitrate((current * 0.7).toInt().coerceAtLeast(500_000))
        } else {
            cleanWindowsInRow++
            if (cleanWindowsInRow >= 3 && current < LiveStreamManager.config.bitrateBps) {
                cleanWindowsInRow = 0
                enc.setBitrate(
                    minOf((current * 1.25).toInt(), LiveStreamManager.config.bitrateBps),
                )
            }
        }
    }

    // ------------------------------------------------------------------
    // Dừng / dọn dẹp
    // ------------------------------------------------------------------

    private fun stopSession(reason: String, error: String?) {
        if (cleanedUp.get()) return
        cleanup(reason, error)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun cleanup(reason: String, error: String?) {
        if (!cleanedUp.compareAndSet(false, true)) return
        handler.removeCallbacks(tickRunnable)
        handler.removeCallbacks(adaptRunnable)
        LiveStreamManager.stats?.log("stopping: $reason${if (error != null) " error=$error" else ""}")
        try { server?.stop() } catch (e: Exception) { /* bỏ qua */ }
        server = null
        try { relay?.close() } catch (e: Exception) { /* bỏ qua */ }
        relay = null
        try { encoder?.stop() } catch (e: Exception) { /* bỏ qua */ }
        encoder = null
        try { virtualDisplay?.release() } catch (e: Exception) { /* bỏ qua */ }
        virtualDisplay = null
        try { projection?.unregisterCallback(projectionCallback) } catch (e: Exception) { /* bỏ qua */ }
        try { projection?.stop() } catch (e: Exception) { /* bỏ qua */ }
        projection = null
        try { LiveStreamManager.externalStopCallback?.invoke() } catch (e: Exception) { /* bỏ qua */ }
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (e: Exception) { /* bỏ qua */ }
        wakeLock = null
        LiveStreamManager.onServiceStopped(reason, error)
    }

    // ------------------------------------------------------------------
    // Thông báo / foreground / tiện ích
    // ------------------------------------------------------------------

    private fun startForegroundNow(): Boolean {
        // Luôn khởi đầu specialUse: mirror chưa có giấy phép ghi màn
        // hình ở bước này, khai mediaProjection sớm bị Android 16 từ
        // chối; anh Cho phép xong promoteToMediaProjection() nâng loại.
        return try {
            startForeground(
                NOTIFICATION_ID, buildNotification("Đang mở xem trực tiếp…"),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
            true
        } catch (e: Exception) {
            LiveStreamManager.noteError("startForeground thất bại: ${e.message}")
            false
        }
    }

    private fun promoteToMediaProjection(): Boolean {
        return try {
            startForeground(
                NOTIFICATION_ID, buildNotification("Đang bắt đầu ghi màn hình…"),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
            LiveStreamManager.stats?.log("FGS promoted to mediaProjection after consent")
            true
        } catch (e: Exception) {
            LiveStreamManager.noteError(
                "startForeground(mediaProjection) thất bại: " +
                    "${e.javaClass.simpleName}: ${e.message}"
            )
            false
        }
    }

    private fun updateNotification(text: String) {
        if (cleanedUp.get()) return
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val stopIntent = Intent(this, LiveForegroundService::class.java).apply {
            action = ACTION_STOP
            putExtra(EXTRA_SESSION_ID, LiveStreamManager.sessionId)
            putExtra(EXTRA_REASON, "Anh bấm Dừng trên thông báo")
        }
        val stopPending = PendingIntent.getService(
            this, 7412, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val openIntent = packageManager.getLaunchIntentForPackage(packageName)
        val openPending = openIntent?.let {
            PendingIntent.getActivity(
                this, 7413, it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("Xem trực tiếp màn hình Một Chạm")
            .setContentText(text)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_SECRET)
            .setContentIntent(openPending)
            .addAction(
                Notification.Action.Builder(null, "Dừng xem", stopPending).build(),
            )
            .build()
    }

    private fun acquireWakeLock(timeoutMs: Long) {
        try {
            val power = getSystemService(PowerManager::class.java)
            wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MotCham:Live").apply {
                setReferenceCounted(false)
                acquire(timeoutMs)
            }
        } catch (e: Exception) {
            LiveStreamManager.stats?.log("wake lock failed: ${e.message}")
        }
    }

    private fun displaySize(): Pair<Int, Int> {
        return try {
            val windowManager = getSystemService(WindowManager::class.java)
            val bounds = windowManager.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } catch (e: Exception) {
            val metrics = resources.displayMetrics
            metrics.widthPixels to metrics.heightPixels
        }
    }

    private fun loadPageBytes(): ByteArray {
        return try {
            assets.open("livestream/index.html").use { it.readBytes() }
        } catch (e: Exception) {
            // Thiếu asset vẫn trả trang báo lỗi rõ thay vì trắng trang.
            ("<!DOCTYPE html><html lang=\"vi\"><meta charset=\"utf-8\">" +
                "<body style=\"font-family:sans-serif;background:#111;color:#eee;padding:24px\">" +
                "<h2>Thiếu trang xem</h2><p>File assets/livestream/index.html chưa được đóng gói vào app.</p>" +
                "</body></html>").toByteArray(Charsets.UTF_8)
        }
    }

    companion object {
        const val ACTION_START = "vn.motcham.dieukhien.live.START"
        const val ACTION_GRANTED = "vn.motcham.dieukhien.live.GRANTED"
        const val ACTION_DENIED = "vn.motcham.dieukhien.live.DENIED"
        const val ACTION_STOP = "vn.motcham.dieukhien.live.STOP"
        const val EXTRA_SESSION_ID = "session_id"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_PROJECTION_DATA = "projection_data"
        const val EXTRA_REASON = "reason"
        private const val CHANNEL_ID = "motcham_live"
        private const val NOTIFICATION_ID = 7411
    }
}
