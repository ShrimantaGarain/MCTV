package com.mctv.cctv

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

data class DiscoveredServer(
    val host: String,
    val port: Int,
    val hostname: String
)

object LanDiscovery {
    private const val DISCOVERY_PORT = 8081
    private val MAGIC = "MCTV_DISCOVER_V1".toByteArray(Charsets.UTF_8)

    suspend fun discover(timeoutMs: Int = 2500): DiscoveredServer? = withContext(Dispatchers.IO) {
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket()
            socket.broadcast = true
            socket.soTimeout = timeoutMs

            val packet = DatagramPacket(
                MAGIC,
                MAGIC.size,
                InetAddress.getByName("255.255.255.255"),
                DISCOVERY_PORT
            )
            socket.send(packet)

            val buf = ByteArray(2048)
            val resp = DatagramPacket(buf, buf.size)
            socket.receive(resp)

            val json = JSONObject(String(resp.data, 0, resp.length, Charsets.UTF_8))
            if (json.optString("service") == "MCTV") {
                val ips = json.optJSONArray("ips")
                val host = if (ips != null && ips.length() > 0) ips.getString(0) else resp.address.hostAddress ?: return@withContext null
                val port = json.optInt("port", 8080)
                val hostname = json.optString("hostname", "MCTV Server")
                return@withContext DiscoveredServer(host, port, hostname)
            }
            null
        } catch (_: Exception) {
            null
        } finally {
            socket?.close()
        }
    }
}
