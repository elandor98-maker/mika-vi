package vn.motcham.dieukhien.livestream

import org.json.JSONObject

/**
 * Cấu hình một phiên xem trực tiếp. Mọi giá trị từ JSON đều bị kẹp trong
 * khoảng an toàn — lệnh live_start không được phép đặt thông số vô lý
 * (bitrate quá cao làm nghẽn Wi-Fi nhà, timeout vô hạn để server mở mãi).
 */
data class LiveConfig(
    /** Cạnh dài tối đa của khung hình mã hóa (px). 1280 ≈ 720p dọc. */
    val maxDimension: Int = 1280,
    val fps: Int = 30,
    /** Bitrate khởi đầu; bộ thích ứng tự hạ/tăng quanh mức này. */
    val bitrateBps: Int = 4_000_000,
    val maxClients: Int = 2,
    /** Trần cứng tuổi thọ phiên, hết là tự tắt dù đang xem. */
    val sessionMaxMs: Long = 15 * 60_000L,
    /** Không ai vào xem trong khoảng này từ lúc mở -> tự tắt. */
    val firstClientTimeoutMs: Long = 120_000L,
    /** Client cuối rời đi quá lâu -> tự tắt. 0 = không tự tắt theo mục này. */
    val noClientTimeoutMs: Long = 60_000L,
    /** Chờ anh bấm Cho phép (MediaProjection) tối đa bao lâu. */
    val consentTimeoutMs: Long = 120_000L,
    /** Cổng HTTPS mong muốn; bận thì server tự nhảy cổng và báo lại qua status. */
    val httpsPort: Int = 8765,
    /** displayId màn hình ảo (lane A) nếu có; 0 = màn hình chính. Chỉ để báo cáo/đối chiếu. */
    val displayId: Int = 0,
    /** "mirror" = MediaProjection màn hình chính; "external" = lane A cấp Surface màn hình ảo. */
    val mode: String = MODE_MIRROR,
    /**
     * Đường truyền: "relay" (mặc định, đường chính anh chốt 22:00 — điện
     * thoại tự nối ra relay trên mọi Wi-Fi/4G, không mở cổng nghe),
     * "lan" (xem thẳng trong nhà, trễ thấp nhất, mục tiêu <200ms),
     * "both" (cả hai cùng lúc).
     */
    val transport: String = TRANSPORT_RELAY,
) {
    val useRelay: Boolean get() = transport == TRANSPORT_RELAY || transport == TRANSPORT_BOTH
    val useLan: Boolean get() = transport == TRANSPORT_LAN || transport == TRANSPORT_BOTH

    companion object {
        const val MODE_MIRROR = "mirror"
        const val MODE_EXTERNAL = "external"
        const val TRANSPORT_RELAY = "relay"
        const val TRANSPORT_LAN = "lan"
        const val TRANSPORT_BOTH = "both"

        fun fromJson(args: JSONObject?): LiveConfig {
            if (args == null) return LiveConfig()
            val d = LiveConfig()
            val transport = when (args.optString("transport")) {
                TRANSPORT_LAN -> TRANSPORT_LAN
                TRANSPORT_BOTH -> TRANSPORT_BOTH
                else -> TRANSPORT_RELAY
            }
            // Qua relay/4G mặc định nhẹ hơn LAN: 960px + 2,5Mbps, bộ thích
            // ứng tự hạ tiếp nếu mạng yếu. LAN giữ 1280px + 4Mbps.
            val relayDefaults = transport != TRANSPORT_LAN
            val defaultDimension = if (relayDefaults) 960 else d.maxDimension
            val defaultBitrateKbps = if (relayDefaults) 2500 else d.bitrateBps / 1000
            return LiveConfig(
                maxDimension = args.optInt("max_dimension", defaultDimension).coerceIn(480, 1920),
                fps = args.optInt("fps", d.fps).coerceIn(10, 60),
                bitrateBps = (args.optInt("bitrate_kbps", defaultBitrateKbps) * 1000)
                    .coerceIn(400_000, 12_000_000),
                maxClients = args.optInt("max_clients", d.maxClients).coerceIn(1, 4),
                sessionMaxMs = (args.optInt("timeout_min", 15).toLong() * 60_000L)
                    .coerceIn(60_000L, 60 * 60_000L),
                firstClientTimeoutMs = (args.optInt("first_client_timeout_s", 120).toLong() * 1000L)
                    .coerceIn(30_000L, 600_000L),
                noClientTimeoutMs = (args.optInt("no_client_timeout_s", 60).toLong() * 1000L)
                    .let { if (it <= 0L) 0L else it.coerceIn(15_000L, 600_000L) },
                consentTimeoutMs = (args.optInt("consent_timeout_s", 120).toLong() * 1000L)
                    .coerceIn(30_000L, 600_000L),
                httpsPort = args.optInt("port", d.httpsPort).coerceIn(1024, 65534),
                displayId = args.optInt("display_id", 0).coerceAtLeast(0),
                mode = if (args.optString("mode") == MODE_EXTERNAL) MODE_EXTERNAL else MODE_MIRROR,
                transport = transport,
            )
        }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("max_dimension", maxDimension)
        put("fps", fps)
        put("bitrate_kbps", bitrateBps / 1000)
        put("max_clients", maxClients)
        put("timeout_min", sessionMaxMs / 60_000L)
        put("first_client_timeout_s", firstClientTimeoutMs / 1000L)
        put("no_client_timeout_s", noClientTimeoutMs / 1000L)
        put("port", httpsPort)
        put("display_id", displayId)
        put("mode", mode)
        put("transport", transport)
    }
}
