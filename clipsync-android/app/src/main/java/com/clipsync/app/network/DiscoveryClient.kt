package com.clipsync.app.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.clipsync.app.data.PcEndpoint
import com.clipsync.app.data.PrefsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException

data class DiscoveredPc(
    val endpoint: PcEndpoint,
    val pinRequired: Boolean,
)

object DiscoveryClient {
    private val MAGIC_BYTES = "CLIPSYNC_DISCOVER".toByteArray(Charsets.UTF_8)

    fun isWifiOrLocalNetworkAvailable(context: Context): Boolean {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    /**
     * Broadcasts CLIPSYNC_DISCOVER on UDP 45454 and waits for the Windows server JSON reply.
     */
    suspend fun discoverPc(
        udpPort: Int = PrefsStore.DEFAULT_UDP_PORT,
        timeoutMs: Int = 2500,
    ): DiscoveredPc? = withContext(Dispatchers.IO) {
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket().apply {
                broadcast = true
                soTimeout = timeoutMs
            }

            val targets = collectBroadcastAddresses()
            for (addr in targets) {
                try {
                    val packet = DatagramPacket(MAGIC_BYTES, MAGIC_BYTES.size, addr, udpPort)
                    socket.send(packet)
                } catch (_: Exception) {
                    // Continue trying remaining broadcast targets
                }
            }

            val buffer = ByteArray(2048)
            val reply = DatagramPacket(buffer, buffer.size)
            val deadline = System.currentTimeMillis() + timeoutMs

            while (System.currentTimeMillis() < deadline) {
                val remaining = (deadline - System.currentTimeMillis()).toInt().coerceAtLeast(100)
                socket.soTimeout = remaining
                try {
                    socket.receive(reply)
                } catch (_: SocketTimeoutException) {
                    return@withContext null
                }

                val text = String(reply.data, 0, reply.length, Charsets.UTF_8).trim()
                val parsed = parseResponse(text, reply.address?.hostAddress)
                if (parsed != null) {
                    return@withContext parsed
                }
            }
            null
        } catch (_: Exception) {
            null
        } finally {
            try {
                socket?.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun parseResponse(raw: String, fallbackSenderIp: String?): DiscoveredPc? {
        return try {
            val json = JSONObject(raw)
            if (json.optString("service") != "clipsync") return null
            val reportedIp = json.optString("ip").trim()
            val ip = when {
                reportedIp.isNotEmpty() && reportedIp != "127.0.0.1" -> reportedIp
                !fallbackSenderIp.isNullOrBlank() -> fallbackSenderIp
                else -> return null
            }
            val port = json.optInt("port", PrefsStore.DEFAULT_HTTP_PORT)
            val hostname = json.optString("hostname", "PC Windows").ifBlank { "PC Windows" }
            val pinRequired = json.optBoolean("pin_required", false)
            DiscoveredPc(
                endpoint = PcEndpoint(ip = ip, port = port, hostname = hostname),
                pinRequired = pinRequired,
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun collectBroadcastAddresses(): List<InetAddress> {
        val result = LinkedHashSet<InetAddress>()
        try {
            result.add(InetAddress.getByName("255.255.255.255"))
        } catch (_: Exception) {
        }
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                for (ifAddr in iface.interfaceAddresses) {
                    val broadcast = ifAddr.broadcast
                    if (broadcast is Inet4Address) {
                        result.add(broadcast)
                    }
                }
            }
        } catch (_: Exception) {
        }
        return result.toList()
    }
}
