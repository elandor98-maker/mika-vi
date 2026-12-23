package vn.motcham.dieukhien.tcpforward

import android.content.Context
import android.content.pm.PackageManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.provider.Settings
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Vòng đời Gỡ lỗi Wi-Fi tự động (anh chốt 21:57 17/12/2026):
 * bootstrap cấp WRITE_SECURE_SETTINGS MỘT LẦN qua ADB khi cổng còn sống;
 * sau đó Một Chạm tự bật Gỡ lỗi Wi-Fi khi cần, tự tìm cổng mới, mở phiên
 * forward đúng cổng đó, xong việc đóng forward + tự tắt + kiểm chứng.
 * Anh không phải bật tay nữa.
 *
 * Cơ chế (chưa chứng minh trên máy thật — xem báo cáo D):
 *  - Bật/tắt: Settings.Global "adb_wifi_enabled" (1/0). Ghi cần
 *    WRITE_SECURE_SETTINGS (protectionLevel development -> cấp được bằng
 *    `adb shell pm grant <pkg> android.permission.WRITE_SECURE_SETTINGS`
 *    lúc bootstrap; coordinator thêm <uses-permission> vào Manifest).
 *  - Tìm cổng: adbd quảng bá mDNS "_adb-tls-connect._tcp"; app tự
 *    discovery trên chính máy qua NsdManager và lấy cổng. Cần quyền
 *    CHANGE_WIFI_MULTICAST_STATE + ACCESS_WIFI_STATE (coordinator thêm
 *    Manifest) và Wi-Fi đang bật. KHÔNG quét cổng.
 *  - Kiểm chứng tắt: đọc lại setting == 0 VÀ nối thử 127.0.0.1:cổng-phiên
 *    bị từ chối. Cả hai đạt mới là "off_verified"; setting 0 nhưng chưa
 *    chứng minh cổng đóng là "off_unverified"; setting vẫn 1 là
 *    "still_on" (báo anh đúng một bước bấm tay, không tự nhận đã tắt).
 *
 * Fallback khi HyperOS chặn (setting ghi không ăn / bị hệ thống đặt lại /
 * mDNS không thấy dịch vụ): trả mã lỗi rõ ràng để VM/coordinator chuyển
 * đường dự phòng — coordinator cấp cổng explicit (anh đọc cổng trên màn
 * hình Gỡ lỗi Wi-Fi một lần) hoặc đường Tailscale. Không lặp vô hạn:
 * mỗi bước có timeout cứng dưới đây.
 *
 * Mọi hàm ở đây CHẠY TRÊN LUỒNG NỀN (discovery + socket chặn) — caller
 * (CommandExecutor qua coordinator) không gọi trên main thread, và lệnh
 * start/stop không đi fast lane.
 */
class WirelessDebugLifecycle(private val context: Context) {

    enum class State {
        IDLE, ENABLING, DISCOVERING_PORT, ON, DISABLING, VERIFYING_OFF,
        OFF_VERIFIED, OFF_UNVERIFIED, STILL_ON, FAILED
    }

    data class EnableResult(
        val ok: Boolean,
        val port: Int = 0,
        val error: String? = null,
        val state: State
    )

    data class DisableResult(
        /** off_verified | off_unverified | still_on | unknown */
        val wifiDebug: String,
        val settingValue: Int?,
        val portClosed: Boolean?,
        val state: State
    )

    @Volatile var state: State = State.IDLE
        private set

    /** Cổng phiên gần nhất, để kiểm chứng đóng cổng sau khi tắt. */
    @Volatile var lastPort: Int = 0
        private set

    fun hasSecureSettingsPermission(): Boolean =
        context.checkSelfPermission(
            "android.permission.WRITE_SECURE_SETTINGS"
        ) == PackageManager.PERMISSION_GRANTED

    /** null nếu chưa từng đặt/không đọc được. */
    fun readSetting(): Int? = try {
        Settings.Global.getInt(context.contentResolver, SETTING_KEY)
    } catch (e: Settings.SettingNotFoundException) {
        null
    } catch (e: SecurityException) {
        null
    }

    private fun writeSetting(value: Int): Boolean = try {
        Settings.Global.putInt(context.contentResolver, SETTING_KEY, value)
    } catch (e: SecurityException) {
        false
    }

    /**
     * Bật Gỡ lỗi Wi-Fi + tìm cổng. Timeout tổng bị chặn bởi
     * ENABLE_TIMEOUT_MS + DISCOVER_TIMEOUT_MS. Lỗi nào cũng thử tắt lại
     * trước khi trả (không để cổng debug mở treo sau một lần start hỏng),
     * trừ khi chính bước tắt cũng hỏng — lúc đó state = STILL_ON để phía
     * VM báo cảnh báo thật.
     */
    fun enableAndFindPort(): EnableResult {
        if (!hasSecureSettingsPermission()) {
            state = State.FAILED
            return EnableResult(false, error = "no_write_secure_settings",
                state = state)
        }
        state = State.ENABLING
        if (readSetting() != 1 && !writeSetting(1)) {
            state = State.FAILED
            return EnableResult(false, error = "setting_write_denied",
                state = state)
        }
        // HyperOS có thể ghi nhận nhưng đặt lại 0: đọc lại để biết thật.
        val deadline = System.currentTimeMillis() + ENABLE_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (readSetting() == 1) break
            Thread.sleep(200)
        }
        if (readSetting() != 1) {
            state = State.FAILED
            return EnableResult(false, error = "hyperos_blocked_setting",
                state = state)
        }
        state = State.DISCOVERING_PORT
        val port = discoverPort(DISCOVER_TIMEOUT_MS)
        if (port == null || !TcpForwardProtocol.isValidTargetPort(port)) {
            val off = disableAndVerify()
            state = if (off.wifiDebug == "still_on") State.STILL_ON
                    else State.FAILED
            return EnableResult(false, error = "mdns_port_not_found",
                state = state)
        }
        lastPort = port
        state = State.ON
        return EnableResult(true, port = port, state = state)
    }

    /**
     * Tắt Gỡ lỗi Wi-Fi + kiểm chứng. Gọi được cả khi chưa từng bật
     * (idempotent) và khi mất relay/TTL hết — phiên forward tự đóng thì
     * phải gọi hàm này, không để debug mở quên.
     */
    fun disableAndVerify(): DisableResult {
        state = State.DISABLING
        if (hasSecureSettingsPermission() && readSetting() != 0) {
            writeSetting(0)
        }
        state = State.VERIFYING_OFF
        val deadline = System.currentTimeMillis() + VERIFY_TIMEOUT_MS
        var setting = readSetting()
        while (setting != 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(200)
            setting = readSetting()
        }
        val portClosed = if (lastPort in 1024..65535) {
            !probePortOpen(lastPort)
        } else null
        val (label, finalState) = when {
            setting == 0 && portClosed == true ->
                "off_verified" to State.OFF_VERIFIED
            setting == 0 ->
                "off_unverified" to State.OFF_UNVERIFIED
            setting == 1 ->
                "still_on" to State.STILL_ON
            else ->
                "unknown" to State.FAILED
        }
        state = finalState
        return DisableResult(label, setting, portClosed, finalState)
    }

    /** Nối thử chính cổng phiên trên loopback — chỉ để kiểm chứng tắt,
     *  không phải quét cổng (đúng 1 cổng đã biết của phiên). */
    private fun probePortOpen(port: Int): Boolean = try {
        Socket().use { s ->
            s.connect(InetSocketAddress("127.0.0.1", port), 700)
            true
        }
    } catch (e: Exception) {
        false
    }

    /**
     * Discovery mDNS _adb-tls-connect._tcp trên chính máy. Trả cổng đầu
     * tiên resolve được trong timeout, null nếu không thấy. Chỉ nhận
     * dịch vụ resolve ra địa chỉ của chính máy này khi caller kiểm tra
     * thêm lúc nối loopback — cổng lấy từ đây chỉ dùng để nối
     * 127.0.0.1, nên dịch vụ giả trên LAN cũng không dẫn tới nối LAN.
     */
    private fun discoverPort(timeoutMs: Long): Int? {
        val nsd = context.getSystemService(Context.NSD_SERVICE)
                as? NsdManager ?: return null
        val latch = CountDownLatch(1)
        val foundPort = java.util.concurrent.atomic.AtomicReference<Int?>(null)
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String,
                                                errorCode: Int) {
                latch.countDown()
            }
            override fun onStopDiscoveryFailed(serviceType: String,
                                               errorCode: Int) {}
            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                nsd.resolveService(serviceInfo,
                    object : NsdManager.ResolveListener {
                        override fun onResolveFailed(
                            info: NsdServiceInfo, errorCode: Int) {}
                        override fun onServiceResolved(info: NsdServiceInfo) {
                            if (foundPort.get() == null && info.port in 1024..65535) {
                                foundPort.set(info.port)
                                latch.countDown()
                            }
                        }
                    })
            }
        }
        return try {
            nsd.discoverServices(SERVICE_TYPE,
                NsdManager.PROTOCOL_DNS_SD, listener)
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            foundPort.get()
        } catch (e: Exception) {
            null
        } finally {
            try {
                nsd.stopServiceDiscovery(listener)
            } catch (e: Exception) {
                // discovery chưa kịp start: bỏ qua
            }
        }
    }

    companion object {
        const val SETTING_KEY = "adb_wifi_enabled"
        const val SERVICE_TYPE = "_adb-tls-connect._tcp"
        const val ENABLE_TIMEOUT_MS = 5_000L
        const val DISCOVER_TIMEOUT_MS = 15_000L
        const val VERIFY_TIMEOUT_MS = 5_000L
    }
}
