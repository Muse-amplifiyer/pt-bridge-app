package local.ptbridge.app

import java.net.Inet4Address
import java.net.NetworkInterface

/** Finds this phone's private IPv4 address on the home LAN. */
object LanIp {

    fun find(): String? {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList() ?: return null
            var fallback: String? = null
            for (ni in interfaces) {
                if (!ni.isUp || ni.isLoopback) continue
                for (addr in ni.inetAddresses) {
                    if (addr !is Inet4Address || addr.isLoopbackAddress) continue
                    val ip = addr.hostAddress ?: continue
                    if (!isPrivate(ip)) continue
                    if (ni.name.startsWith("wlan")) return ip
                    if (fallback == null) fallback = ip
                }
            }
            fallback
        } catch (e: Exception) {
            null
        }
    }

    private fun isPrivate(ip: String): Boolean {
        if (ip.startsWith("192.168.") || ip.startsWith("10.")) return true
        val parts = ip.split('.')
        if (parts.size != 4 || parts[0] != "172") return false
        val second = parts[1].toIntOrNull() ?: return false
        return second in 16..31
    }
}
