package vn.motcham.dieukhien.bgdisplay

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.NetworkInterface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Bootstrap trên máy qua Gỡ lỗi Wi-Fi — đường chính, không Tailscale,
 * không ADB từ máy ảo/máy tính (quyết định 21:56–21:57).
 *
 * Vòng đời an toàn:
 *  1. Ghép một lần bằng mã 6 số ([BgAdbPairing]) khi anh rảnh; khóa ADB
 *     nằm trong AndroidKeyStore, GUID máy được lưu để nhận diện mDNS.
 *  2. WRITE_SECURE_SETTINGS cấp MỘT lần qua ADB lúc cổng nối bền còn
 *     sống và anh rảnh/khóa máy (coordinator làm, module chỉ kiểm tra):
 *       adb shell pm grant vn.motcham.dieukhien \
 *           android.permission.WRITE_SECURE_SETTINGS
 *  3. Khi cần helper: tự bật Gỡ lỗi Wi-Fi (Settings.Global
 *     adb_wifi_enabled), quét mDNS _adb-tls-connect._tcp tìm cổng mới,
 *     nối ADB thẳng tới adbd trên máy, chạy helper shell.
 *  4. Helper trao Binder về app (transport binder) nên không cần giữ
 *     kênh ADB: xác nhận helper sống xong là đóng ADB, TỰ TẮT Gỡ lỗi
 *     Wi-Fi và kiểm chứng đã tắt (setting + mDNS biến mất). Cửa sổ bật
 *     tối đa [MAX_ON_WINDOW_MS] kể cả khi lỗi — không để cổng gỡ lỗi
 *     mở quên trên mạng nhà.
 *  5. Reboot/đổi Wi-Fi: cổng đổi, pairing còn nguyên; watchdog quét lại
 *     mDNS và bootstrap lại khi anh rảnh, có backoff và trần lần thử.
 *
 * Không bao giờ bật Gỡ lỗi Wi-Fi khi anh đang dùng máy trừ khi
 * coordinator xác nhận rảnh/khóa qua [BgWirelessPolicy.userIdle] hoặc
 * ép rõ ràng. Tắt thì luôn được phép (an toàn hơn).
 *
 * Coordinator cần khai báo manifest: CHANGE_WIFI_MULTICAST_STATE +
 * ACCESS_WIFI_STATE (mDNS), BgHandoffProvider (trao Binder).
 */
data class BgWirelessPolicy(
    /** Tự bật/tắt Gỡ lỗi Wi-Fi bằng WRITE_SECURE_SETTINGS. */
    val autoToggle: Boolean = true,
    /** Xong bootstrap là tắt ngay (chỉ khả thi với transport binder). */
    val autoOffAfterBootstrap: Boolean = true,
    /** Anh đang rảnh/khóa máy chưa — cổng an toàn cho việc bật gỡ lỗi. */
    val userIdle: () -> Boolean = { false },
    /** Ép bật kể cả khi chưa xác nhận rảnh (chỉ khi anh ra lệnh trực tiếp). */
    val forceToggle: Boolean = false
)

enum class BgWirelessState {
    UNPAIRED,            // chưa ghép mã 6 số lần nào
    PAIRED_IDLE,         // đã ghép, gỡ lỗi đang tắt, helper không chạy
    ENABLING,            // đang bật gỡ lỗi + quét cổng
    BOOTSTRAPPING,       // đang nối ADB + khởi động helper
    HELPER_RUNNING,      // helper sống, gỡ lỗi đã tắt lại (trạng thái đích)
    HELPER_RUNNING_WIFI_ON, // helper sống nhưng gỡ lỗi còn bật (stdio hoặc chưa tắt được)
    BLOCKED_BY_ROM,      // HyperOS/ROM chặn ghi setting hoặc không hiện mDNS
    NEEDS_USER,          // cần anh: ghép mã, cấp quyền, hoặc bấm bật tay
    ERROR
}

data class BgAdbEndpoint(val host: String, val port: Int, val serviceName: String) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("host", host); put("port", port); put("service_name", serviceName)
    }
}

/** Điều khiển + kiểm chứng trạng thái Gỡ lỗi Wi-Fi và khám phá mDNS. */
class BgWirelessDebugging(private val context: Context) {
    private val appContext = context.applicationContext

    fun hasWriteSecureSettings(): Boolean =
        appContext.checkSelfPermission(WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED

    /** Trạng thái setting thật; null nếu ROM không cho đọc. */
    fun isEnabled(): Boolean? = try {
        Settings.Global.getInt(appContext.contentResolver, SETTING_ADB_WIFI, 0) == 1
    } catch (e: Exception) {
        Log.w(BG_TAG, "đọc $SETTING_ADB_WIFI lỗi", e)
        null
    }

    /**
     * Ghi setting bật/tắt. Trả false khi thiếu quyền hoặc ROM chặn —
     * người gọi phải kiểm chứng bằng [awaitEnabled]/[awaitDisabled],
     * không tin riêng giá trị trả về này (HyperOS có thể nhận ghi mà
     * không thực thi, hoặc thực thi chậm).
     */
    fun setEnabled(enabled: Boolean): Boolean {
        if (!hasWriteSecureSettings()) {
            Log.w(BG_TAG, "chưa có WRITE_SECURE_SETTINGS, không tự bật/tắt gỡ lỗi được")
            return false
        }
        return try {
            Settings.Global.putInt(
                appContext.contentResolver, SETTING_ADB_WIFI, if (enabled) 1 else 0
            )
        } catch (e: Exception) {
            Log.w(BG_TAG, "ghi $SETTING_ADB_WIFI=$enabled lỗi", e)
            false
        }
    }

    /** Chờ setting bật thật + thấy cổng nối mDNS của chính máy. */
    fun awaitEnabled(timeoutMs: Long, pairedGuid: String?): BgAdbEndpoint? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (isEnabled() == true) {
                val remain = deadline - System.currentTimeMillis()
                if (remain <= 0) break
                discoverEndpoint(SERVICE_CONNECT, remain, pairedGuid)?.let { return it }
            }
            Thread.sleep(300)
        }
        return null
    }

    /** Chờ tắt thật: setting về 0 VÀ không còn thấy cổng nối của máy. */
    fun awaitDisabled(timeoutMs: Long, pairedGuid: String?): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        var settingOff = false
        while (System.currentTimeMillis() < deadline) {
            if (isEnabled() == false) {
                settingOff = true
                break
            }
            Thread.sleep(300)
        }
        if (!settingOff) return false
        // mDNS có thể còn cache ít giây; chờ ngắn để xác nhận biến mất,
        // nhưng setting đã tắt là bằng chứng chính.
        val remain = (deadline - System.currentTimeMillis()).coerceIn(0, 5_000)
        if (remain > 0) {
            val stillThere = discoverEndpoint(SERVICE_CONNECT, remain, pairedGuid)
            if (stillThere != null) {
                Log.w(BG_TAG, "setting đã tắt nhưng mDNS còn thấy ${stillThere.toJson()}")
                return false
            }
        }
        return true
    }

    /** Tìm cổng ghép khi hộp ghép đang mở trên máy. */
    fun discoverPairingEndpoint(timeoutMs: Long): BgAdbEndpoint? =
        discoverEndpoint(SERVICE_PAIRING, timeoutMs, pairedGuid = null)

    /**
     * Quét mDNS một dịch vụ, chỉ nhận endpoint của CHÍNH máy này:
     * địa chỉ thuộc interface của máy, hoặc tên instance chứa GUID đã
     * ghép. Không nối bừa tới adbd của thiết bị khác trên mạng nhà.
     */
    fun discoverEndpoint(
        serviceType: String, timeoutMs: Long, pairedGuid: String?
    ): BgAdbEndpoint? {
        val nsd = appContext.getSystemService(NsdManager::class.java) ?: return null
        val ownAddresses = ownIpAddresses()
        val latch = CountDownLatch(1)
        var found: BgAdbEndpoint? = null
        val multicastLock = acquireMulticastLock()

        // Android không cho dùng lại một ResolveListener cho nhiều lần
        // resolve đồng thời; mỗi ứng viên một listener riêng.
        fun newResolveListener() = object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(BG_TAG, "mDNS resolve lỗi $errorCode cho ${serviceInfo.serviceName}")
            }

            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                @Suppress("DEPRECATION")
                val host = serviceInfo.host?.hostAddress ?: return
                val name = serviceInfo.serviceName ?: ""
                val isOwn = host in ownAddresses ||
                    (pairedGuid != null && pairedGuid.isNotEmpty() && name.contains(pairedGuid))
                if (!isOwn) {
                    Log.i(BG_TAG, "mDNS bỏ qua endpoint không phải máy này: $name $host")
                    return
                }
                if (found == null) {
                    found = BgAdbEndpoint(host, serviceInfo.port, name)
                    latch.countDown()
                }
            }
        }
        val discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(BG_TAG, "mDNS discovery không bắt đầu được: $errorCode")
                latch.countDown()
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                // Resolve từng ứng viên; lọc máy mình ở onServiceResolved.
                runCatching { nsd.resolveService(serviceInfo, newResolveListener()) }
                    .onFailure { Log.w(BG_TAG, "mDNS resolveService lỗi", it) }
            }
        }
        return try {
            nsd.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
            latch.await(timeoutMs.coerceAtLeast(1), TimeUnit.MILLISECONDS)
            found
        } catch (e: Exception) {
            Log.w(BG_TAG, "mDNS discovery lỗi", e)
            found
        } finally {
            runCatching { nsd.stopServiceDiscovery(discoveryListener) }
            runCatching { multicastLock?.release() }
        }
    }

    private fun acquireMulticastLock(): WifiManager.MulticastLock? = try {
        val wifi = appContext.getSystemService(WifiManager::class.java)
        wifi?.createMulticastLock("motcham-bg-mdns")?.apply {
            setReferenceCounted(false)
            acquire()
        }
    } catch (e: Exception) {
        Log.w(BG_TAG, "không lấy được multicast lock (thiếu quyền manifest?)", e)
        null
    }

    fun ownIpAddresses(): Set<String> {
        val out = HashSet<String>()
        runCatching {
            val wifi = appContext.getSystemService(WifiManager::class.java)
            @Suppress("DEPRECATION")
            val ip = wifi?.connectionInfo?.ipAddress ?: 0
            if (ip != 0) out.add(
                "${ip and 0xff}.${ip shr 8 and 0xff}.${ip shr 16 and 0xff}.${ip shr 24 and 0xff}"
            )
        }
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return out
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.inetAddresses) {
                    addr.hostAddress?.let { out.add(it.substringBefore('%')) }
                }
            }
        } catch (e: Exception) {
            Log.w(BG_TAG, "liệt kê địa chỉ IP của máy lỗi", e)
        }
        return out
    }

    /** Intent mở trang tùy chọn nhà phát triển để anh bật tay khi ROM chặn. */
    fun developerSettingsIntent(): Intent =
        Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun statusJson(pairedGuid: String?): JSONObject = JSONObject().apply {
        put("sdk", Build.VERSION.SDK_INT)
        put("wireless_debugging_enabled", isEnabled() ?: JSONObject.NULL)
        put("write_secure_settings", hasWriteSecureSettings())
        if (!hasWriteSecureSettings()) {
            put("grant_command_once",
                "adb shell pm grant ${appContext.packageName} " +
                    "android.permission.WRITE_SECURE_SETTINGS")
            put("grant_note",
                "Cấp một lần qua ADB khi cổng nối bền còn sống và anh rảnh/khóa máy; " +
                    "sau đó Một Chạm tự bật/tắt Gỡ lỗi Wi-Fi")
        }
        put("paired_guid", pairedGuid ?: JSONObject.NULL)
    }

    companion object {
        const val SETTING_ADB_WIFI = "adb_wifi_enabled"
        const val SERVICE_CONNECT = "_adb-tls-connect._tcp"
        const val SERVICE_PAIRING = "_adb-tls-pairing._tcp"
        private const val WRITE_SECURE_SETTINGS =
            "android.permission.WRITE_SECURE_SETTINGS"
    }
}

/**
 * Bộ điều phối bootstrap Wi-Fi: ghép một lần, bật/tìm cổng/nối ADB/chạy
 * helper/tắt kiểm chứng, trạng thái bền qua reboot (SharedPreferences).
 */
class BgWirelessBootstrap(
    context: Context,
    private val policy: BgWirelessPolicy = BgWirelessPolicy(),
    spake2: BgSpake2Engine = KotlinSpake2Engine
) {
    private val appContext = context.applicationContext

    init { BgAdbKey.init(appContext) }

    val debugging = BgWirelessDebugging(appContext)
    private val pairing = BgAdbPairing(spake2)
    private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Volatile var state: BgWirelessState = initialState()
        private set
    @Volatile private var lastError: String? = null
    @Volatile private var weTurnedOnAtMs: Long = 0
    @Volatile private var toggleAttemptsInWindow: Int = 0
    @Volatile private var toggleWindowStartedMs: Long = 0

    // Kênh ADB/exec giữ tạm trong lúc bootstrap binder, đóng ở finishBootstrap.
    @Volatile private var pendingConnection: BgAdbConnection? = null
    @Volatile private var pendingStream: BgAdbExecStream? = null
    // 6.19: phiên binder đang sống giữ kênh ADB + gỡ lỗi bật suốt phiên
    // như stdio. Máy thật 11:32 18/12: finishBootstrap đóng stream ADB
    // + tắt gỡ lỗi ngay sau bg_open_app làm helper (con của shell ADB,
    // chưa tách phiên) chết trong ~1s, VirtualDisplay bị gỡ theo.
    @Volatile private var sessionKeepsAdb = false

    val pairedGuid: String? get() = prefs.getString(KEY_GUID, null)
    val isPaired: Boolean get() = pairedGuid != null

    private fun initialState(): BgWirelessState =
        if (prefs.getString(KEY_GUID, null) != null) BgWirelessState.PAIRED_IDLE
        else BgWirelessState.UNPAIRED

    /**
     * Ghép một lần bằng mã 6 số. Coordinator gọi khi anh đã mở hộp ghép
     * trên máy và nhập/đọc được mã; mã không được lưu.
     */
    fun pairOnce(pairingCode: String, timeoutMs: Long = 30_000): JSONObject {
        val timer = StageTimer("wireless_pair")
        ensureEnabledForBootstrap(timer)
        val endpoint = debugging.discoverPairingEndpoint(timeoutMs)
            ?: throw BgException(
                "PAIRING_ENDPOINT_NOT_FOUND",
                "Không thấy cổng ghép mDNS — hộp ghép mã trên máy có thể chưa mở/đã đóng",
                "Mở Cài đặt → Tùy chọn nhà phát triển → Gỡ lỗi Wi-Fi → Ghép bằng mã, " +
                    "giữ nguyên hộp đó rồi ghép lại"
            )
        timer.mark("discover_pairing")
        val guid = pairing.pair(endpoint.host, endpoint.port, pairingCode)
        timer.mark("pair")
        prefs.edit()
            .putString(KEY_GUID, guid)
            .putLong(KEY_PAIRED_AT, System.currentTimeMillis())
            .apply()
        state = BgWirelessState.PAIRED_IDLE
        return JSONObject().apply {
            put("paired", true)
            put("guid", guid)
            put("endpoint", endpoint.toJson())
            putTiming(timer)
        }
    }

    /**
     * Ghép bằng mã đọc ngay trên máy (luồng tự ghép một nút kiểu Mika).
     * Khác [pairOnce]: không đòi endpoint nối trước, vì hộp ghép đang
     * mở trên màn hình và Gỡ lỗi Wi-Fi đã bật bằng tay/app điều hướng.
     * Mã chỉ sống trong bộ nhớ tiến trình, không log, không lưu.
     */
    fun pairWithCodeOnDevice(pairingCode: String, timeoutMs: Long = 30_000): JSONObject {
        val timer = StageTimer("wireless_self_pair")
        val endpoint = debugging.discoverPairingEndpoint(timeoutMs)
            ?: throw BgException(
                "PAIRING_ENDPOINT_NOT_FOUND",
                "Không thấy cổng ghép mDNS — hộp ghép mã trên máy có thể chưa mở/đã đóng",
                "Giữ nguyên hộp ghép đang mở rồi bấm Bật chạy ẩn lại"
            )
        timer.mark("discover_pairing")
        val guid = pairing.pair(endpoint.host, endpoint.port, pairingCode)
        timer.mark("pair")
        prefs.edit()
            .putString(KEY_GUID, guid)
            .putLong(KEY_PAIRED_AT, System.currentTimeMillis())
            .apply()
        state = BgWirelessState.PAIRED_IDLE
        return JSONObject().apply {
            put("paired", true)
            put("guid", guid)
            putTiming(timer)
        }
    }

    /**
     * Ghép tay dự phòng 6.5: anh tự nhập mã (+ cổng nếu biết) ngay
     * trong app Một Chạm trên điện thoại. Mã chỉ sống trong bộ nhớ
     * tiến trình lúc ghép: không log, không lưu, không qua relay/chat.
     * Cổng trống thì tìm cổng ghép qua mDNS như luồng tự ghép.
     */
    fun pairManualOnDevice(pairingCode: String, port: Int?): JSONObject {
        val timer = StageTimer("wireless_manual_pair")
        val guid = if (port != null && port in 1..65535) {
            // adbd nghe mọi interface; thử IP của chính máy rồi loopback.
            val hosts = (debugging.ownIpAddresses().toList() + "127.0.0.1").distinct()
            var last: Exception? = null
            var result: String? = null
            for (host in hosts) {
                try {
                    result = pairing.pair(host, port, pairingCode)
                    break
                } catch (e: Exception) {
                    last = e
                    // Lỗi sau handshake (mã sai/SPAKE2) thì không thử host khác.
                    val code = (e as? BgException)?.errorCode
                    if (code != null && code != "PAIRING_TLS_HANDSHAKE" &&
                        code != "PAIRING_FAILED"
                    ) throw e
                }
            }
            result ?: throw (last ?: BgException(
                "PAIRING_FAILED", "Ghép tay thất bại ở mọi địa chỉ của máy"))
        } else {
            val endpoint = debugging.discoverPairingEndpoint(15_000)
                ?: throw BgException(
                    "PAIRING_ENDPOINT_NOT_FOUND",
                    "Không thấy cổng ghép — giữ hộp ghép mã đang mở, " +
                        "hoặc nhập thêm cổng hiện trong hộp ghép",
                    "Cài đặt → Gỡ lỗi Wi-Fi → Ghép bằng mã: hộp hiện mã + cổng"
                )
            pairing.pair(endpoint.host, endpoint.port, pairingCode)
        }
        timer.mark("pair")
        prefs.edit()
            .putString(KEY_GUID, guid)
            .putLong(KEY_PAIRED_AT, System.currentTimeMillis())
            .apply()
        state = BgWirelessState.PAIRED_IDLE
        return JSONObject().apply {
            put("paired", true)
            put("guid", guid)
            putTiming(timer)
        }
    }

    /**
     * Cấp WRITE_SECURE_SETTINGS cho chính app qua kênh ADB shell vừa
     * ghép, để các lần sau app tự bật/tắt Gỡ lỗi Wi-Fi không cần tay
     * anh. Kiểm chứng bằng checkSelfPermission thật sau khi cấp.
     */
    fun grantWriteSecureSettingsViaAdb(): JSONObject {
        val timer = StageTimer("grant_write_secure_settings")
        if (debugging.hasWriteSecureSettings()) {
            return JSONObject().apply {
                put("granted", true)
                put("already", true)
                putTiming(timer)
            }
        }
        val connection = connectAdb(timer)
        try {
            val out = connection.execOnce(
                "pm grant ${appContext.packageName} " +
                    "android.permission.WRITE_SECURE_SETTINGS",
                10_000
            )
            timer.mark("pm_grant")
            val granted = debugging.hasWriteSecureSettings()
            if (!granted) {
                throw BgException(
                    "GRANT_FAILED",
                    "pm grant chạy xong nhưng quyền chưa về app: ${out.trim().take(200)}",
                    "HyperOS có thể chặn cấp quyền này qua ADB; kiểm tra tay " +
                        "trong Cài đặt hoặc thử lại khi hộp ghép còn mở"
                )
            }
            return JSONObject().apply {
                put("granted", true)
                put("already", false)
                putTiming(timer)
            }
        } finally {
            runCatching { connection.close() }
        }
    }

    /** 6.10: dò kênh ADB ngắn, trả banner/vết gói/uid/grant để chẩn đoán. */
    fun probeAdb(): JSONObject {
        val timer = StageTimer("adb_probe")
        val connection = connectAdb(timer)
        try {
            return JSONObject().apply {
                put("uid_shell", true)
                put("banner", connection.deviceBanner.take(300))
                put("packets", connection.traceText())
                put("write_secure_settings", debugging.hasWriteSecureSettings())
                put("bootstrap", statusJson())
                putTiming(timer)
            }
        } finally {
            runCatching { connection.close() }
        }
    }

    /**
     * Launcher cho BgDisplayManager. Transport binder (mặc định đích):
     * helper trao Binder về app, sau đó coordinator gọi [finishBootstrap]
     * khi bg_status xác nhận helper sống để đóng ADB + tắt gỡ lỗi.
     * Transport stdio: giữ kênh ADB suốt phiên, gỡ lỗi phải ở trạng thái
     * bật — chỉ dùng khi binder handoff không khả thi.
     */
    fun createLauncher(transportMode: String): BgShellLauncher {
        return if (transportMode == BgDisplayManager.TRANSPORT_BINDER) {
            BinderHandoffLauncher { spec, secretWire ->
                execHelperOneShot(spec, secretWire)
            }
        } else {
            object : BgShellLauncher {
                override val launcherName = "wireless_adb_stdio"
                override fun launch(
                    spec: BgBootstrapSpec, secretWire: String
                ): BgHelperTransport = execHelperStdio(spec, secretWire)
            }
        }
    }

    /** Chạy helper qua ADB một lần (binder handoff), giữ kênh tới finishBootstrap. */
    private fun execHelperOneShot(spec: BgBootstrapSpec, secretWire: String) {
        sessionKeepsAdb = false
        val timer = StageTimer("wireless_bootstrap")
        val connection = connectAdb(timer)
        try {
            state = BgWirelessState.BOOTSTRAPPING
            val stream = connection.exec(spec.shellCommand())
            pendingConnection = connection
            pendingStream = stream
            val writer = BufferedWriter(OutputStreamWriter(stream.output, Charsets.UTF_8))
            writer.write(secretWire)
            writer.newLine()
            writer.flush()
            timer.mark("exec_helper")
            // Không đóng stream ở đây: helper cần sống qua lúc trao Binder.
            // finishBootstrap() đóng kênh + tắt gỡ lỗi sau khi xác nhận.
            startAutoOffWatchdog()
        } catch (e: Exception) {
            runCatching { connection.close() }
            state = BgWirelessState.ERROR
            lastError = e.message
            throw e
        }
    }

    /** Chạy helper giữ pipe stdio qua kênh ADB (gỡ lỗi ở lại trạng thái bật). */
    private fun execHelperStdio(spec: BgBootstrapSpec, secretWire: String): BgHelperTransport {
        val timer = StageTimer("wireless_bootstrap_stdio")
        val connection = connectAdb(timer)
        try {
            state = BgWirelessState.BOOTSTRAPPING
            val stream = connection.exec(spec.shellCommand())
            val writer = BufferedWriter(OutputStreamWriter(stream.output, Charsets.UTF_8))
            val reader = BufferedReader(InputStreamReader(stream.input, Charsets.UTF_8))
            writer.write(secretWire)
            writer.newLine()
            writer.flush()
            timer.mark("exec_helper")
            state = BgWirelessState.HELPER_RUNNING_WIFI_ON
            return StdioBgHelperTransport(writer, reader) {
                runCatching { stream.close() }
                runCatching { connection.close() }
                // Phiên stdio kết thúc thì tắt gỡ lỗi nếu chính mình bật.
                if (policy.autoToggle && policy.autoOffAfterBootstrap) {
                    turnOffAndVerify()
                }
            }
        } catch (e: Exception) {
            runCatching { connection.close() }
            state = BgWirelessState.ERROR
            lastError = e.message
            throw e
        }
    }

    /**
     * Gọi sau khi bg_status xác nhận helper sống qua Binder: đóng kênh
     * ADB tạm, tắt Gỡ lỗi Wi-Fi, kiểm chứng đã tắt. Trả trạng thái thật.
     */
    /**
     * 6.19: helper binder đã sống + display đã tạo thì GIỮ kênh ADB và
     * Gỡ lỗi Wi-Fi bật suốt phiên (như stdio đã chứng minh 10:54);
     * đóng kênh/tắt gỡ lỗi ngay giết helper. bg_release stop_helper
     * mới gọi finishBootstrap đóng + tắt + kiểm chứng.
     */
    fun keepAdbForSession(): JSONObject {
        sessionKeepsAdb = true
        state = BgWirelessState.HELPER_RUNNING_WIFI_ON
        return statusJson().apply {
            put("wifi_off_verified", false)
            put("wifi_note", "Gỡ lỗi Wi-Fi còn bật suốt phiên chạy ẩn để giữ helper sống; " +
                "bg_release {stop_helper:true} sẽ đóng ADB, tắt + kiểm chứng")
        }
    }

    fun finishBootstrap(): JSONObject {
        sessionKeepsAdb = false
        val timer = StageTimer("wireless_finish_bootstrap")
        runCatching { pendingStream?.close() }
        runCatching { pendingConnection?.close() }
        pendingStream = null
        pendingConnection = null
        timer.mark("close_adb")
        val offVerified = if (policy.autoToggle && policy.autoOffAfterBootstrap) {
            turnOffAndVerify()
        } else {
            debugging.isEnabled() == false
        }
        timer.mark("wifi_off_verify")
        state = if (offVerified) BgWirelessState.HELPER_RUNNING
        else BgWirelessState.HELPER_RUNNING_WIFI_ON
        return statusJson().apply {
            put("wifi_off_verified", offVerified)
            putTiming(timer)
        }
    }

    /** Tắt gỡ lỗi + kiểm chứng; luôn được phép, kể cả anh đang dùng máy. */
    fun turnOffAndVerify(timeoutMs: Long = 15_000): Boolean {
        if (debugging.isEnabled() == false) {
            weTurnedOnAtMs = 0
            return true
        }
        val wrote = debugging.setEnabled(false)
        if (!wrote && !debugging.hasWriteSecureSettings()) {
            state = BgWirelessState.NEEDS_USER
            lastError = "Chưa có WRITE_SECURE_SETTINGS nên chưa tự tắt Gỡ lỗi Wi-Fi được"
            Log.w(BG_TAG, lastError ?: "")
            return false
        }
        val verified = debugging.awaitDisabled(timeoutMs, pairedGuid)
        if (verified) {
            weTurnedOnAtMs = 0
            Log.i(BG_TAG, "Gỡ lỗi Wi-Fi đã tắt và kiểm chứng đạt")
        } else {
            lastError = "Đã ghi tắt Gỡ lỗi Wi-Fi nhưng chưa kiểm chứng được đã tắt " +
                "(HyperOS có thể chặn/chậm); cần kiểm tra tay trong Cài đặt"
            Log.w(BG_TAG, lastError ?: "")
        }
        return verified
    }

    /**
     * Watchdog cửa sổ bật: quá [MAX_ON_WINDOW_MS] mà chưa finishBootstrap
     * thì tự đóng kênh + tắt gỡ lỗi. An toàn mạng nhà thắng bootstrap dở.
     */
    private fun startAutoOffWatchdog() {
        Thread({
            Thread.sleep(MAX_ON_WINDOW_MS)
            if (pendingConnection != null && !sessionKeepsAdb) {
                Log.w(BG_TAG, "cửa sổ Gỡ lỗi Wi-Fi quá hạn, tự đóng kênh + tắt")
                runCatching { finishBootstrap() }
            }
        }, "motcham-bg-wifi-autooff").apply { isDaemon = true; start() }
    }

    private fun connectAdb(timer: StageTimer): BgAdbConnection {
        if (!isPaired) {
            state = BgWirelessState.NEEDS_USER
            throw BgException(
                "NOT_PAIRED",
                "Chưa ghép Gỡ lỗi Wi-Fi lần nào nên adbd sẽ không nhận khóa của Một Chạm",
                "Ghép một lần bằng mã 6 số khi anh rảnh (pairOnce), sau đó tự nối lại không cần mã"
            )
        }
        // Mở lại ngay sau release: cổng cũ có thể vừa chết khi gỡ lỗi
        // tắt/bật lại. Nối hụt thì chờ một nhịp, dò cổng mDNS mới,
        // thử lại tối đa 3 lượt — anh không phải bấm gì.
        var attemptError: Exception? = null
        for (attempt in 1..3) {
            try {
                return connectAdbOnce(timer)
            } catch (e: Exception) {
                attemptError = e
                if (attempt < 3) Thread.sleep(2_000)
            }
        }
        throw attemptError
            ?: BgException("ADB_CONNECT_FAILED", "Nối ADB thất bại mọi ứng viên")
    }

    private fun connectAdbOnce(timer: StageTimer): BgAdbConnection {
        val endpoint = ensureEnabledForBootstrap(timer)
        // 6.9: thử loopback trước (adbd nghe mọi interface; tự nối qua
        // IP Wi-Fi trên HyperOS nhận CNXN nhưng không mở stream exec),
        // rồi mới IP mDNS. Mỗi ứng viên kiểm chứng uid shell thật và
        // cấp WRITE_SECURE_SETTINGS ngay trên cùng kênh nếu còn thiếu,
        // để finishBootstrap tắt gỡ lỗi kiểm chứng được.
        prefs.edit().putString(KEY_LAST_ENDPOINT, "${endpoint.host}:${endpoint.port}").apply()
        val candidates = listOf("127.0.0.1", endpoint.host).distinct()
        var lastError: Exception? = null
        for (host in candidates) {
            var connection: BgAdbConnection? = null
            try {
                connection = BgAdbConnection.connect(host, endpoint.port, 6_000)
                timer.mark("adb_connect_$host")
                val uidOut = connection.execOnce("id -u", 3_000).trim()
                timer.mark("verify_shell_uid")
                if (uidOut != "2000") {
                    throw BgException(
                        "ADB_NOT_SHELL",
                        "Kênh ADB $host trả uid=$uidOut, không phải shell 2000",
                        "Endpoint có thể không phải adbd của máy này; quét mDNS lại"
                    )
                }
                if (!debugging.hasWriteSecureSettings()) {
                    connection.execOnce(
                        "pm grant ${appContext.packageName} " +
                            "android.permission.WRITE_SECURE_SETTINGS", 10_000)
                    timer.mark("pm_grant_inline")
                    Log.i(BG_TAG, "cấp WRITE_SECURE_SETTINGS qua ADB: " +
                        debugging.hasWriteSecureSettings())
                }
                prefs.edit()
                    .putString(KEY_LAST_ENDPOINT, "$host:${endpoint.port}")
                    .putLong(KEY_LAST_CONNECT_AT, System.currentTimeMillis())
                    .apply()
                return connection
            } catch (e: Exception) {
                lastError = e
                Log.w(BG_TAG, "nối ADB $host:${endpoint.port} chưa được: ${e.message}")
                runCatching { connection?.close() }
            }
        }
        throw lastError ?: BgException("ADB_CONNECT_FAILED", "Nối ADB thất bại mọi ứng viên")
    }

    /**
     * Bảo đảm gỡ lỗi bật + có endpoint nối. Tôn trọng cổng anh đang dùng,
     * trần lần bật trong cửa sổ, và fallback rõ ràng khi ROM chặn.
     */
    private fun ensureEnabledForBootstrap(timer: StageTimer): BgAdbEndpoint {
        if (debugging.isEnabled() == true) {
            debugging.discoverEndpoint(
                BgWirelessDebugging.SERVICE_CONNECT, 6_000, pairedGuid
            )?.let {
                timer.mark("discover_connect")
                return it
            }
            // Setting bật mà không thấy mDNS: có thể vừa đổi Wi-Fi/cổng chưa
            // quảng bá. Chờ thêm một nhịp trước khi kết luận ROM chặn.
            debugging.awaitEnabled(6_000, pairedGuid)?.let {
                timer.mark("discover_connect_retry")
                return it
            }
            state = BgWirelessState.BLOCKED_BY_ROM
            throw BgException(
                "MDNS_NOT_FOUND",
                "Gỡ lỗi Wi-Fi đang bật nhưng không thấy cổng nối mDNS của máy",
                "Đổi Wi-Fi/reboot làm cổng đổi; chờ vài giây quét lại, hoặc tắt/bật lại " +
                    "Gỡ lỗi Wi-Fi trong Cài đặt. HyperOS có thể chặn quảng bá mDNS khi màn hình tắt"
            )
        }

        if (!policy.autoToggle) {
            state = BgWirelessState.NEEDS_USER
            throw BgException(
                "WIFI_DEBUGGING_OFF",
                "Gỡ lỗi Wi-Fi đang tắt và chính sách không cho tự bật",
                "Anh bật Gỡ lỗi Wi-Fi trong Tùy chọn nhà phát triển, hoặc bật autoToggle"
            )
        }
        if (!debugging.hasWriteSecureSettings()) {
            state = BgWirelessState.NEEDS_USER
            throw BgException(
                "WRITE_SECURE_SETTINGS_MISSING",
                "Chưa được cấp WRITE_SECURE_SETTINGS nên chưa tự bật Gỡ lỗi Wi-Fi được",
                "Cấp một lần qua ADB khi cổng nối bền còn sống và anh rảnh/khóa máy: " +
                    "adb shell pm grant ${appContext.packageName} " +
                    "android.permission.WRITE_SECURE_SETTINGS"
            )
        }
        if (!policy.forceToggle && !policy.userIdle()) {
            state = BgWirelessState.NEEDS_USER
            throw BgException(
                "USER_ACTIVE",
                "Anh đang dùng máy — không tự bật Gỡ lỗi Wi-Fi giành màn hình/mạng",
                "Chờ máy khóa/rảnh rồi bootstrap lại; helper đang chạy (nếu có) không bị ảnh hưởng"
            )
        }
        checkToggleBudget()
        state = BgWirelessState.ENABLING
        val wrote = debugging.setEnabled(true)
        timer.mark("wifi_on_write")
        if (!wrote) {
            state = BgWirelessState.BLOCKED_BY_ROM
            throw BgException(
                "SETTING_WRITE_BLOCKED",
                "Ghi adb_wifi_enabled bị từ chối dù đã có WRITE_SECURE_SETTINGS",
                "HyperOS có thể chặn ghi setting gỡ lỗi; fallback: anh bật tay một lần " +
                    "trong Tùy chọn nhà phát triển, hoặc bootstrap qua relay TCP (tuyến D)"
            )
        }
        weTurnedOnAtMs = System.currentTimeMillis()
        val endpoint = debugging.awaitEnabled(ENABLE_TIMEOUT_MS, pairedGuid)
        timer.mark("wifi_on_verify")
        if (endpoint == null) {
            // Bật không thành thì tắt lại ngay, không để trạng thái nửa vời.
            turnOffAndVerify()
            state = BgWirelessState.BLOCKED_BY_ROM
            throw BgException(
                "WIFI_DEBUGGING_ENABLE_UNVERIFIED",
                "Đã ghi bật Gỡ lỗi Wi-Fi nhưng ${ENABLE_TIMEOUT_MS}ms không kiểm chứng được " +
                    "(setting/mDNS không lên) — đã ghi tắt lại",
                "HyperOS có thể đòi xác nhận mạng/bật tay lần đầu trên Wi-Fi này; " +
                    "anh bật tay + chọn luôn cho phép mạng này, sau đó tự bật lại được"
            )
        }
        // Bat thanh cong thi xoa dem: tran chi chan vong lap HONG
        // (ROM chan), khong phat phien chay an binh thuong kieu Mika.
        toggleAttemptsInWindow = 0
        return endpoint
    }

    /** Trần bật/tắt trong cửa sổ để không spam setting khi ROM chặn. */
    private fun checkToggleBudget() {
        val now = System.currentTimeMillis()
        if (now - toggleWindowStartedMs > TOGGLE_WINDOW_MS) {
            toggleWindowStartedMs = now
            toggleAttemptsInWindow = 0
        }
        toggleAttemptsInWindow++
        if (toggleAttemptsInWindow > MAX_TOGGLES_PER_WINDOW) {
            state = BgWirelessState.BLOCKED_BY_ROM
            throw BgException(
                "TOGGLE_BUDGET_EXCEEDED",
                "Đã thử bật Gỡ lỗi Wi-Fi $MAX_TOGGLES_PER_WINDOW lần trong " +
                    "${TOGGLE_WINDOW_MS / 60_000} phút, dừng để không spam setting",
                "Chờ hết cửa sổ, kiểm tra tay trạng thái Gỡ lỗi Wi-Fi trong Cài đặt"
            )
        }
    }

    fun statusJson(): JSONObject = JSONObject().apply {
        put("state", state.name)
        put("paired", isPaired)
        put("paired_at_ms", prefs.getLong(KEY_PAIRED_AT, 0))
        put("last_endpoint", prefs.getString(KEY_LAST_ENDPOINT, null) ?: JSONObject.NULL)
        put("last_connect_at_ms", prefs.getLong(KEY_LAST_CONNECT_AT, 0))
        put("we_turned_on_at_ms", weTurnedOnAtMs)
        put("on_window_remaining_ms",
            if (weTurnedOnAtMs > 0) {
                (MAX_ON_WINDOW_MS - (System.currentTimeMillis() - weTurnedOnAtMs))
                    .coerceAtLeast(0)
            } else JSONObject.NULL)
        put("debugging", debugging.statusJson(pairedGuid))
        put("last_error", lastError ?: JSONObject.NULL)
    }

    companion object {
        private const val PREFS = "motcham_bg_wireless"
        private const val KEY_GUID = "paired_guid"
        private const val KEY_PAIRED_AT = "paired_at_ms"
        private const val KEY_LAST_ENDPOINT = "last_endpoint"
        private const val KEY_LAST_CONNECT_AT = "last_connect_at_ms"
        const val ENABLE_TIMEOUT_MS = 20_000L
        const val MAX_ON_WINDOW_MS = 120_000L
        private const val TOGGLE_WINDOW_MS = 10 * 60_000L
        private const val MAX_TOGGLES_PER_WINDOW = 12
    }
}

/**
 * Watchdog sau reboot/đổi Wi-Fi/helper chết. Coordinator gọi [checkOnce]
 * từ BootReceiver, NetworkCallback và lịch canh sẵn có; watchdog tự
 * quyết theo trạng thái, backoff và cổng anh đang dùng.
 *
 * Nguyên tắc: helper còn sống thì không đụng gì (kể cả Wi-Fi đổi);
 * helper chết + đã ghép + anh rảnh thì bootstrap lại; gỡ lỗi đang bật
 * mà không có bootstrap dở thì tắt kiểm chứng.
 */
class BgWirelessWatchdog(
    private val bootstrap: BgWirelessBootstrap,
    private val isHelperAlive: () -> Boolean,
    private val restartHelper: () -> Unit,
    private val userIdle: () -> Boolean
) {
    @Volatile private var consecutiveFailures = 0
    @Volatile private var nextAttemptAtMs = 0L
    @Volatile private var lastReason: String? = null

    /** Trả hành động đã làm để coordinator ghi log/báo mốc. */
    fun checkOnce(reason: String): String {
        lastReason = reason
        val now = System.currentTimeMillis()
        if (isHelperAlive()) {
            consecutiveFailures = 0
            return "helper_alive_noop"
        }
        if (!bootstrap.isPaired) return "unpaired_needs_user"
        // Gỡ lỗi bật thừa sau reboot/lỗi dở: tắt cho an toàn trước.
        if (bootstrap.debugging.isEnabled() == true &&
            bootstrap.state != BgWirelessState.BOOTSTRAPPING &&
            bootstrap.state != BgWirelessState.ENABLING
        ) {
            val off = bootstrap.turnOffAndVerify()
            return if (off) "wifi_off_verified" else "wifi_off_unverified"
        }
        if (!userIdle()) return "waiting_user_idle"
        if (now < nextAttemptAtMs) return "backoff_until_$nextAttemptAtMs"
        return try {
            restartHelper()
            consecutiveFailures = 0
            "restarted_helper"
        } catch (e: Exception) {
            consecutiveFailures++
            // Backoff 30s, 1m, 2m, 5m trần; không quay vòng đốt pin/mạng.
            val backoff = when (consecutiveFailures) {
                1 -> 30_000L
                2 -> 60_000L
                3 -> 120_000L
                else -> 300_000L
            }
            nextAttemptAtMs = now + backoff
            Log.w(BG_TAG, "watchdog bootstrap lại lỗi lần $consecutiveFailures ($reason)", e)
            "restart_failed_backoff_${backoff}ms"
        }
    }

    fun statusJson(): JSONObject = JSONObject().apply {
        put("consecutive_failures", consecutiveFailures)
        put("next_attempt_at_ms", nextAttemptAtMs)
        put("last_reason", lastReason ?: JSONObject.NULL)
        put("bootstrap", bootstrap.statusJson())
    }
}
