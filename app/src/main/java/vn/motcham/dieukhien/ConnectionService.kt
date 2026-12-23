package vn.motcham.dieukhien

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import vn.motcham.dieukhien.jobqueue.JobExecutor
import vn.motcham.dieukhien.jobqueue.JobQueueEngine
import vn.motcham.dieukhien.jobqueue.PausePolicy
import vn.motcham.dieukhien.jobqueue.SchedulerConfig
import java.io.File

/**
 * Dịch vụ nền giữ kết nối WebSocket tới Muse: thông báo trạng thái,
 * tự nối lại nhanh backoff 0,3→2,5s + watchdog 3s tự mở lại phiên, nối lại ngay khi mạng đổi Wi-Fi↔4G/5G.
 */
class ConnectionService : Service(), WsClient.Listener {

    private lateinit var wsClient: WsClient
    private lateinit var jobEngine: JobQueueEngine
    @Volatile private var jobLoopAlive = false
    private var jobThread: Thread? = null
    private val handler = Handler(Looper.getMainLooper())
    private var backoffMs = 300L
    private var wakeLock: PowerManager.WakeLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val reconnectRunnable = Runnable {
        if (Prefs.isEnabled(this)) connectNow()
    }

    /** Watchdog 3s: phiên tự dừng/rớt lặng là tự mở lại ngay, anh không
     *  phải mở app. Muse im quá 20s dù socket còn = phiên chết lặng,
     *  đóng socket nối lại phiên mới. */
    private var lastNotifPaused: Boolean? = null

    private val watchdogRunnable = object : Runnable {
        override fun run() {
            // Nhãn Tạm dừng/Tiếp tục trên thông báo đổi theo trạng thái.
            val pausedNow = ControlIndicator.isPaused(this@ConnectionService)
            if (lastNotifPaused != pausedNow) {
                lastNotifPaused = pausedNow
                updateNotification()
            }
            if (Prefs.isEnabled(this@ConnectionService)) {
                when {
                    !wsClient.isActive -> connectNow()
                    wsClient.isAuthenticated &&
                        ControlIndicator.claudeSilentSeconds() > 20 -> {
                        wsClient.closeSocket()
                        backoffMs = 300L
                        connectNow()
                    }
                }
            }
            handler.postDelayed(this, 3_000L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        val executor = CommandExecutor(applicationContext)
        // E jobqueue: engine tự khôi phục việc/outbox từ đĩa khi tạo
        // (reboot qua BootReceiver -> service này). Pause mặc định
        // PAUSE_ALL cổng cứng: anh Tạm dừng là mọi việc nền dừng,
        // không tự vượt. Executor mọi type đi qua CommandExecutor để
        // giữ cổng nhạy cảm/ngân hàng/pause theo display đích.
        val jobRunner = JobExecutor { job, ctx -> executor.executeJob(job, ctx) }
        jobEngine = JobQueueEngine(
            dir = File(filesDir, "jobqueue"),
            executors = mapOf(
                "sequence" to jobRunner,
                "sequence_fast" to jobRunner,
                "bgdisplay" to jobRunner,
                "tcpforward" to jobRunner,
                "command" to jobRunner
            ),
            config = SchedulerConfig(pausePolicy = PausePolicy.PAUSE_ALL)
        )
        executor.attachJobEngine(jobEngine)
        wsClient = WsClient(applicationContext, executor, this, jobEngine)
        startJobLoop()
        ControlIndicator.ensureShown(this)
        acquireWakeLock()
        registerNetworkCallback()
        handler.postDelayed(watchdogRunnable, 3_000L)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Dịch vụ được dựng bằng startForegroundService thì BẮT BUỘC gọi
        // startForeground ngay, kể cả khi sắp dừng — thiếu là hệ thống giết app.
        startForegroundWithNotification()
        when (intent?.action) {
            ACTION_STOP -> {
                // Vuốt xuống bấm Ngắt kết nối = ngắt hẳn (anh chốt
                // 13:04 13/12), khác ✕ tạm dừng trên bảng.
                ControlIndicator.emitDisconnected(this)
                Prefs.setEnabled(this, false)
                ControlIndicator.requestStop()
                handler.removeCallbacks(reconnectRunnable)
                wsClient.closeSocket()
                ConnectionState.update(LinkState.DISCONNECTED, "Đã ngắt")
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_PAUSE -> {
                // Vuốt xuống: Tạm dừng/Tiếp tục ngay trên thông báo.
                // Tiếp tục là tự kêu Muse dậy làm tiếp việc dang dở.
                ControlIndicator.togglePaused(this)
                ControlIndicator.show(this)
                updateNotification()
                return START_STICKY
            }
            ACTION_SHOW_INDICATOR -> {
                // Vuốt xuống bấm Hiện bảng: hiện lại bảng chỉ báo
                // (anh bấm ✕ tắt bảng, việc vẫn chạy bình thường).
                ControlIndicator.show(this)
                updateNotification()
                return START_STICKY
            }
            ACTION_RECONNECT -> {
                startForegroundWithNotification()
                handler.removeCallbacks(reconnectRunnable)
                backoffMs = 300L
                wsClient.closeSocket()
                if (Prefs.isEnabled(this)) connectNow()
                return START_STICKY
            }
            else -> {
                if (!Prefs.isEnabled(this)) {
                    // Hệ thống dựng lại dịch vụ nhưng anh đã tắt: dừng luôn.
                    stopSelf()
                    return START_NOT_STICKY
                }
                startForegroundWithNotification()
                if (!wsClient.isActive) {
                    backoffMs = 300L
                    connectNow()
                }
                return START_STICKY
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * Vòng việc nền bền: chạy cả khi mất relay/mạng (tiêu chí 6), kết
     * quả vào outbox, drain khi relay nối lại. Một thread gọi runOnce
     * (scheduler giữ trần 1 việc nặng); rảnh thì tick + ngủ 1s.
     * Anh bấm Tiếp tục (pause true->false) thì resumePaused việc đã giữ.
     */
    private fun startJobLoop() {
        jobLoopAlive = true
        jobThread = Thread({
            var wasPaused = ControlIndicator.isPaused(this)
            while (jobLoopAlive) {
                try {
                    val paused = ControlIndicator.isPaused(this)
                    if (wasPaused && !paused) {
                        runCatching { jobEngine.resumePaused() }
                    }
                    wasPaused = paused
                    val ran = jobEngine.runOnce(userPaused = paused)
                    if (ran) {
                        runCatching { wsClient.drainOutbox() }
                    } else {
                        jobEngine.tick(userPaused = paused)
                        Thread.sleep(1_000L)
                    }
                } catch (e: InterruptedException) {
                    break
                } catch (e: Exception) {
                    runCatching { Thread.sleep(1_000L) }
                }
            }
        }, "mot-cham-jobs").apply { isDaemon = true; start() }
    }

    override fun onDestroy() {
        jobLoopAlive = false
        jobThread?.interrupt()
        handler.removeCallbacks(reconnectRunnable)
        handler.removeCallbacks(watchdogRunnable)
        unregisterNetworkCallback()
        wsClient.shutdown()
        wakeLock?.let { if (it.isHeld) it.release() }
        if (!Prefs.isEnabled(this)) {
            ConnectionState.update(LinkState.DISCONNECTED, "Đã ngắt")
        }
        super.onDestroy()
    }

    // ---------- WsClient.Listener ----------

    override fun onAuthenticated() {
        backoffMs = 300L
        handler.removeCallbacks(reconnectRunnable)
        ConnectionState.update(LinkState.CONNECTED, "Đã kết nối")
        ControlIndicator.resetStop()
        ControlIndicator.ensureShown(this)
        updateNotification()
    }

    override fun onDisconnected(reason: String) {
        if (!Prefs.isEnabled(this)) {
            ConnectionState.update(LinkState.DISCONNECTED, "Đã ngắt")
            return
        }
        val wait = backoffMs
        backoffMs = (backoffMs * 2).coerceAtMost(2_500L)
        ConnectionState.update(
            LinkState.CONNECTING,
            "$reason, thử lại sau ${wait}ms…"
        )
        updateNotification()
        handler.removeCallbacks(reconnectRunnable)
        handler.postDelayed(reconnectRunnable, wait)
    }

    // ---------- Kết nối ----------

    private fun connectNow() {
        if (wsClient.isActive) return
        val url = Prefs.serverUrl(this)
        val key = Prefs.pairingKey(this)
        // Không hiện địa chỉ/khóa lên màn hình chính — chỉ một dòng ngắn.
        ConnectionState.update(LinkState.CONNECTING, "Đang kết nối…")
        updateNotification()
        runCatching { wsClient.connect(url, key) }
            .onFailure { onDisconnected("Địa chỉ không hợp lệ") }
    }

    private fun registerNetworkCallback() {
        val connectivity = getSystemService(ConnectivityManager::class.java) ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                // Mạng mới (Wi-Fi↔5G): socket cũ coi như chết, nối lại ngay.
                handler.post {
                    if (Prefs.isEnabled(this@ConnectionService) && !wsClient.isAuthenticated) {
                        handler.removeCallbacks(reconnectRunnable)
                        backoffMs = 300L
                        wsClient.closeSocket()
                        connectNow()
                    }
                }
            }

            override fun onLost(network: Network) {
                handler.post {
                    // Đang xác thực mà một mạng cũ rớt (đổi Wi-Fi/5G, cài đè)
                    // thì socket vẫn sống — KHÔNG hạ trạng thái xuống
                    // "đang kết nối lại", đó là gốc lỗi kẹt trạng thái cũ.
                    if (Prefs.isEnabled(this@ConnectionService) && !wsClient.isAuthenticated) {
                        ConnectionState.update(
                            LinkState.CONNECTING,
                            "Mất mạng, chờ mạng…"
                        )
                        updateNotification()
                    }
                }
            }
        }
        networkCallback = callback
        runCatching {
            connectivity.registerNetworkCallback(NetworkRequest.Builder().build(), callback)
        }
    }

    private fun unregisterNetworkCallback() {
        val callback = networkCallback ?: return
        val connectivity = getSystemService(ConnectivityManager::class.java)
        runCatching { connectivity?.unregisterNetworkCallback(callback) }
        networkCallback = null
    }

    private fun acquireWakeLock() {
        val power = getSystemService(PowerManager::class.java) ?: return
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MotCham:connection").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    // ---------- Thông báo ----------

    private fun startForegroundWithNotification() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification() {
        val manager = getSystemService(android.app.NotificationManager::class.java)
        manager?.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            packageManager.getLaunchIntentForPackage(packageName).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, ConnectionService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val pauseIntent = PendingIntent.getService(
            this, 2,
            Intent(this, ConnectionService::class.java).setAction(ACTION_TOGGLE_PAUSE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val showIntent = PendingIntent.getService(
            this, 3,
            Intent(this, ConnectionService::class.java)
                .setAction(ACTION_SHOW_INDICATOR),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val pauseLabel =
            if (ControlIndicator.isPaused(this)) "Tiếp tục" else "Tạm dừng"
        val text = when {
            ControlIndicator.isPaused(this) ->
                "Đang tạm dừng, giữ nguyên việc — bấm Tiếp tục để Muse làm tiếp"
            ConnectionState.state == LinkState.CONNECTED ->
                if (ControlAccessibilityService.isRunning()) {
                    "Muse đang nối được điện thoại này"
                } else {
                    "Đã nối — Trợ năng đang tắt, Muse chưa điều khiển được"
                }
            ConnectionState.state == LinkState.CONNECTING -> "Đang kết nối…"
            else -> "Chưa kết nối"
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Một Chạm")
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(
                Notification.Action.Builder(null, pauseLabel, pauseIntent).build()
            )
            .addAction(
                Notification.Action.Builder(null, "Hiện bảng", showIntent).build()
            )
            .addAction(
                Notification.Action.Builder(null, "Ngắt kết nối", stopIntent).build()
            )
            .build()
    }

    companion object {
        const val CHANNEL_ID = "mot_cham_connection"
        private const val NOTIFICATION_ID = 1001
        private const val ACTION_STOP = "vn.motcham.dieukhien.STOP"
        private const val ACTION_RECONNECT = "vn.motcham.dieukhien.RECONNECT"
        private const val ACTION_TOGGLE_PAUSE = "vn.motcham.dieukhien.TOGGLE_PAUSE"
        private const val ACTION_SHOW_INDICATOR = "vn.motcham.dieukhien.SHOW_INDICATOR"

        fun start(context: Context) {
            Prefs.setEnabled(context, true)
            context.startForegroundService(Intent(context, ConnectionService::class.java))
        }

        fun stop(context: Context) {
            Prefs.setEnabled(context, false)
            context.startService(
                Intent(context, ConnectionService::class.java).setAction(ACTION_STOP)
            )
        }

        /** Nối lại ngay với địa chỉ/khóa mới (sau khi anh sửa trong app). */
        fun reconnect(context: Context) {
            if (!Prefs.isEnabled(context)) return
            context.startForegroundService(
                Intent(context, ConnectionService::class.java).setAction(ACTION_RECONNECT)
            )
        }
    }
}
