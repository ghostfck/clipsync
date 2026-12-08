package com.clipsync.app.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.Inet4Address
import java.security.MessageDigest

data class WifiFingerprint(
    val id: String,
    val gateway: String,
    val subnet: String,
    val primaryDns: String,
) {
    val summary: String
        get() = buildString {
            append(gateway)
            if (subnet.isNotBlank()) append(" · $subnet")
            if (primaryDns.isNotBlank() && primaryDns != gateway) append(" · DNS $primaryDns")
        }
}

data class WhitelistedWifi(
    val id: String,
    val label: String,
    val gateway: String,
    val subnet: String,
    val primaryDns: String,
    val addedAtMs: Long,
) {
    val detail: String
        get() = if (subnet.isNotBlank()) "$gateway · $subnet" else gateway
}

/**
 * GPS-free Wi-Fi whitelist powered strictly by Android's LinkProperties
 * (gateway + IPv4 subnet + DNS) with ZERO Location permission or GPS requirement.
 */
object WifiWhitelistStore {
    private const val FILE_NAME = "clipsync_wifi_whitelist.json"

    private val lock = Any()
    @Volatile
    private var initialized = false
    private var storageFile: File? = null

    private val _items = MutableStateFlow<List<WhitelistedWifi>>(emptyList())
    val items: StateFlow<List<WhitelistedWifi>> = _items.asStateFlow()

    fun init(context: Context) {
        synchronized(lock) {
            if (initialized) return
            storageFile = File(context.applicationContext.filesDir, FILE_NAME)
            loadLocked()
            initialized = true
        }
    }

    /**
     * Reads the active Wi-Fi/Ethernet router fingerprint using LinkProperties (no GPS, no location permission).
     */
    fun detectCurrentWifi(context: Context): WifiFingerprint? {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return null
        val network = cm.activeNetwork ?: return null
        val caps = cm.getNetworkCapabilities(network) ?: return null
        val isLocal = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        if (!isLocal) return null

        val linkProps = cm.getLinkProperties(network) ?: return null

        // 1. Default IPv4 gateway
        val gateway = linkProps.routes
            .firstOrNull { route ->
                route.isDefaultRoute && route.gateway is Inet4Address && !route.gateway!!.isAnyLocalAddress
            }?.gateway?.hostAddress
            ?: linkProps.routes.firstOrNull { it.gateway is Inet4Address }?.gateway?.hostAddress
            ?: ""

        // 2. IPv4 subnet (e.g. 192.168.1.0/24)
        val ipv4Link = linkProps.linkAddresses.firstOrNull { it.address is Inet4Address }
        val subnet = if (ipv4Link != null) {
            computeIpv4Subnet(ipv4Link.address.address, ipv4Link.prefixLength)
        } else {
            ""
        }

        // 3. Sorted IPv4 DNS servers (primary DNS)
        val primaryDns = linkProps.dnsServers
            .filterIsInstance<Inet4Address>()
            .mapNotNull { it.hostAddress }
            .sorted()
            .firstOrNull()
            .orEmpty()

        if (gateway.isBlank() && subnet.isBlank()) return null

        val rawSig = "$gateway|$subnet|$primaryDns"
        val id = sha256Short(rawSig)
        return WifiFingerprint(
            id = id,
            gateway = gateway.ifBlank { subnet.substringBefore("/") },
            subnet = subnet,
            primaryDns = primaryDns,
        )
    }

    fun isWhitelistEnabled(context: Context): Boolean {
        init(context)
        return _items.value.isNotEmpty()
    }

    fun matchingEntryForCurrentWifi(context: Context): WhitelistedWifi? {
        init(context)
        val current = detectCurrentWifi(context) ?: return null
        return _items.value.firstOrNull { saved ->
            saved.id == current.id ||
                (saved.gateway == current.gateway &&
                    saved.subnet == current.subnet &&
                    (saved.primaryDns.isBlank() || current.primaryDns.isBlank() || saved.primaryDns == current.primaryDns))
        }
    }

    /**
     * Returns true when the whitelist is empty (default open behavior) OR when the current Wi-Fi
     * matches one of the user's saved networks.
     */
    fun isCurrentWifiAllowed(context: Context): Boolean {
        init(context)
        if (_items.value.isEmpty()) return true
        return matchingEntryForCurrentWifi(context) != null
    }

    fun addCurrentWifi(context: Context, customLabel: String? = null): WhitelistedWifi? {
        init(context)
        val fp = detectCurrentWifi(context) ?: return null
        val cleanLabel = customLabel?.trim().orEmpty().ifBlank { "Mi Wi-Fi (${fp.gateway})" }
        val entry = WhitelistedWifi(
            id = fp.id,
            label = cleanLabel,
            gateway = fp.gateway,
            subnet = fp.subnet,
            primaryDns = fp.primaryDns,
            addedAtMs = System.currentTimeMillis(),
        )
        synchronized(lock) {
            val filtered = _items.value.filterNot { it.id == fp.id }
            _items.value = listOf(entry) + filtered
            saveLocked()
        }
        return entry
    }

    fun removeById(context: Context, id: String) {
        init(context)
        synchronized(lock) {
            val next = _items.value.filterNot { it.id == id }
            if (next.size != _items.value.size) {
                _items.value = next
                saveLocked()
            }
        }
    }

    private fun computeIpv4Subnet(bytes: ByteArray, prefixLen: Int): String {
        if (bytes.size != 4) return ""
        val clamped = prefixLen.coerceIn(0, 32)
        val mask = if (clamped == 0) 0 else (-1 shl (32 - clamped))
        val ipInt = ((bytes[0].toInt() and 0xFF) shl 24) or
            ((bytes[1].toInt() and 0xFF) shl 16) or
            ((bytes[2].toInt() and 0xFF) shl 8) or
            (bytes[3].toInt() and 0xFF)
        val net = ipInt and mask
        val a = (net ushr 24) and 0xFF
        val b = (net ushr 16) and 0xFF
        val c = (net ushr 8) and 0xFF
        val d = net and 0xFF
        return "$a.$b.$c.$d/$clamped"
    }

    private fun sha256Short(raw: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(16)
        for (i in 0 until 8) {
            sb.append(String.format("%02x", digest[i]))
        }
        return sb.toString()
    }

    private fun loadLocked() {
        val file = storageFile ?: return
        if (!file.exists()) return
        try {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val arr = root.optJSONArray("items") ?: return
            val loaded = ArrayList<WhitelistedWifi>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id", "")
                if (id.isBlank()) continue
                loaded.add(
                    WhitelistedWifi(
                        id = id,
                        label = o.optString("label", "Mi Wi-Fi"),
                        gateway = o.optString("gateway", ""),
                        subnet = o.optString("subnet", ""),
                        primaryDns = o.optString("primaryDns", ""),
                        addedAtMs = o.optLong("addedAtMs", System.currentTimeMillis()),
                    ),
                )
            }
            _items.value = loaded
        } catch (_: Exception) {
            _items.value = emptyList()
        }
    }

    private fun saveLocked() {
        val file = storageFile ?: return
        try {
            val arr = JSONArray()
            for (item in _items.value) {
                arr.put(
                    JSONObject()
                        .put("id", item.id)
                        .put("label", item.label)
                        .put("gateway", item.gateway)
                        .put("subnet", item.subnet)
                        .put("primaryDns", item.primaryDns)
                        .put("addedAtMs", item.addedAtMs),
                )
            }
            val root = JSONObject().put("items", arr)
            file.writeText(root.toString(), Charsets.UTF_8)
        } catch (_: Exception) {
        }
    }
}
