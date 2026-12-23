package vn.motcham.dieukhien.livestream

import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * Chọn địa chỉ để bind server xem trực tiếp: CHỈ địa chỉ riêng
 * (LAN 10/8, 172.16/12, 192.168/16) và dải CGNAT 100.64/10 của
 * Tailscale. Tuyệt đối không bind 0.0.0.0 hay IP công cộng — server
 * không bao giờ lộ ra internet kể cả khi điện thoại có IP public
 * qua 4G/5G. Không có địa chỉ riêng nào thì phiên live báo lỗi rõ
 * thay vì mở bừa.
 */
object NetAddrs {

    class Candidate(val address: InetAddress, val kind: String) // "lan" | "tailscale"

    fun isPrivateOrTailscale(addr: InetAddress): Boolean {
        if (addr !is Inet4Address) return false
        val b = addr.address
        val o1 = b[0].toInt() and 0xFF
        val o2 = b[1].toInt() and 0xFF
        return when {
            o1 == 10 -> true
            o1 == 172 && o2 in 16..31 -> true
            o1 == 192 && o2 == 168 -> true
            o1 == 100 && o2 in 64..127 -> true // CGNAT: Tailscale dùng dải này
            else -> false
        }
    }

    fun isTailscale(addr: InetAddress): Boolean {
        if (addr !is Inet4Address) return false
        val b = addr.address
        val o1 = b[0].toInt() and 0xFF
        val o2 = b[1].toInt() and 0xFF
        return o1 == 100 && o2 in 64..127
    }

    /**
     * Danh sách địa chỉ bind được, LAN trước (trễ thấp nhất trong nhà),
     * Tailscale sau. Tối đa 4 địa chỉ để không mở quá nhiều socket.
     */
    fun candidates(): List<Candidate> {
        val found = mutableListOf<Candidate>()
        val interfaces = try {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        } catch (e: Exception) {
            emptyList()
        }
        for (iface in interfaces) {
            val up = try { iface.isUp && !iface.isLoopback } catch (e: Exception) { false }
            if (!up) continue
            for (addr in iface.inetAddresses.toList()) {
                if (!isPrivateOrTailscale(addr)) continue
                val kind = if (isTailscale(addr)) "tailscale" else "lan"
                if (found.none { it.address == addr }) found += Candidate(addr, kind)
            }
        }
        return found.sortedBy { if (it.kind == "lan") 0 else 1 }.take(4)
    }
}
