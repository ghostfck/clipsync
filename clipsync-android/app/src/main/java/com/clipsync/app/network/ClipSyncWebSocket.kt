package com.clipsync.app.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import com.clipsync.app.crypto.ClipSyncCrypto
import com.clipsync.app.data.PcEndpoint
import com.clipsync.app.data.PrefsStore
import com.clipsync.app.data.WifiWhitelistStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

enum class IdleReason {
    NONE,
    NO_WIFI,
    FOREIGN_WIFI,
    WAITING_FOR_PC,
}

data class IncomingImageMeta(
    val id: String,
    val mimeType: String,
    val ext: String,
    val width: Int,
    val height: Int,
    val byteLen: Int,
    val hash: String,
)

interface WebSocketCallbacks {
    fun onSearching(message: String)
    fun onConnected(endpoint: PcEndpoint)
    fun onIdleWaiting(reason: IdleReason, message: String)
    fun onClipboardReceived(text: String)
    fun onClipboardMultipartReceived(parts: List<String>)
    fun onImageAvailable(meta: IncomingImageMeta)
    fun onPinsSyncReceived(items: JSONArray)
    fun onDisconnected(reason: String, isError: Boolean)
    fun onPinRejected()
}

/**
 * Resilient WebSocket client: tries saved PC IP first; on failure triggers silent UDP discovery
 * and retries with progressive backoff so battery usage stays minimal.
 */
class ClipSyncWebSocket(
    private val context: Context,
    private val scope: CoroutineScope,
    private val callbacks: WebSocketCallbacks,
) {
    private val prefs = PrefsStore(context)
    private val appContext = context.applicationContext
    private val shouldRun = AtomicBoolean(false)
    private val waitingForWifi = AtomicBoolean(false)
    private val isConnected = AtomicBoolean(false)
    private var activeSocket: WebSocket? = null
    private var reconnectJob: Job? = null
    private var helloListenerJob: Job? = null
    private var helloSocket: DatagramSocket? = null
    private var backoffMs: Long = 2_000L
    private var allowAnyPcOnNextDiscovery: Boolean = false
    private var bypassWhitelistOnce: Boolean = false
    private var networkCallbackRegistered: Boolean = false
    private var lastNetworkFingerprintId: String? = null
    private var lastUnlockNudgeMs: Long = 0L
    @Volatile
    private var currentIdleReason: IdleReason = IdleReason.NONE
    @Volatile
    private var sessionEncrypted: Boolean = false

    private val wifiNetworkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (!shouldRun.get()) return
            handleNetworkChanged()
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: android.net.LinkProperties) {
            if (!shouldRun.get()) return
            val fpId = WifiWhitelistStore.detectCurrentWifi(appContext)?.id
            if (fpId != null && fpId != lastNetworkFingerprintId) {
                handleNetworkChanged()
            }
        }

        override fun onLost(network: Network) {
            if (!shouldRun.get()) return
            if (!DiscoveryClient.isWifiOrLocalNetworkAvailable(appContext)) {
                isConnected.set(false)
                lastNetworkFingerprintId = null
                closeSocketOnly()
                stopHelloListener()
                reconnectJob?.cancel()
                waitingForWifi.set(true)
                currentIdleReason = IdleReason.NO_WIFI
                callbacks.onIdleWaiting(
                    IdleReason.NO_WIFI,
                    "En reposo (0 % datos móviles). Se activará al volver a tu Wi-Fi.",
                )
            }
        }
    }

    private fun handleNetworkChanged() {
        if (isConnected.get()) return
        waitingForWifi.set(false)
        backoffMs = 2_000L
        reconnectJob?.cancel()
        reconnectJob = scope.launch(Dispatchers.IO) {
            delay(900L) // Brief settle time for LinkProperties + DHCP
            if (shouldRun.get() && !isConnected.get()) {
                connectFlow(forceDiscovery = false)
            }
        }
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // Required for persistent WebSockets
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    fun start(
        forceDiscovery: Boolean = false,
        allowDifferentPc: Boolean = false,
        bypassWhitelist: Boolean = false,
    ) {
        shouldRun.set(true)
        waitingForWifi.set(false)
        isConnected.set(false)
        allowAnyPcOnNextDiscovery = allowDifferentPc
        bypassWhitelistOnce = bypassWhitelist
        currentIdleReason = IdleReason.NONE
        backoffMs = 2_000L
        registerWifiCallbackIfNeeded()
        stopHelloListener()
        closeSocketOnly()
        reconnectJob?.cancel()
        reconnectJob = scope.launch(Dispatchers.IO) {
            connectFlow(forceDiscovery = forceDiscovery)
        }
    }

    fun stop() {
        shouldRun.set(false)
        waitingForWifi.set(false)
        isConnected.set(false)
        currentIdleReason = IdleReason.NONE
        unregisterWifiCallback()
        stopHelloListener()
        reconnectJob?.cancel()
        reconnectJob = null
        closeSocketOnly()
    }

    /**
     * Called when the user unlocks the phone while waiting silently for their PC on a whitelisted Wi-Fi.
     * Performs one quick discovery check (throttled to at most once every 30 s) in case MIUI Doze
     * filtered a UDP pc_hello packet while the screen was off.
     */
    fun nudgeOnScreenUnlock() {
        if (!shouldRun.get() || isConnected.get()) return
        if (currentIdleReason != IdleReason.WAITING_FOR_PC) return
        val now = System.currentTimeMillis()
        if ((now - lastUnlockNudgeMs) < 30_000L) return
        lastUnlockNudgeMs = now

        reconnectJob?.cancel()
        reconnectJob = scope.launch(Dispatchers.IO) {
            if (shouldRun.get() && !isConnected.get()) {
                connectFlow(forceDiscovery = false)
            }
        }
    }

    fun reevaluateWifiPolicy() {
        if (!shouldRun.get() || isConnected.get()) return
        reconnectJob?.cancel()
        reconnectJob = scope.launch(Dispatchers.IO) {
            if (shouldRun.get() && !isConnected.get()) {
                connectFlow(forceDiscovery = false)
            }
        }
    }

    private fun registerWifiCallbackIfNeeded() {
        if (networkCallbackRegistered) return
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .build()
        try {
            cm.registerNetworkCallback(request, wifiNetworkCallback)
            networkCallbackRegistered = true
        } catch (_: Exception) {
            networkCallbackRegistered = false
        }
    }

    private fun unregisterWifiCallback() {
        if (!networkCallbackRegistered) return
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        try {
            cm?.unregisterNetworkCallback(wifiNetworkCallback)
        } catch (_: Exception) {
        }
        networkCallbackRegistered = false
    }

    fun sendJson(rawJson: String): Boolean {
        return try {
            val pin = prefs.optionalPin
            val wire = if (sessionEncrypted && pin.isNotEmpty()) {
                ClipSyncCrypto.encryptJsonEnvelope(JSONObject(rawJson), pin).toString()
            } else {
                rawJson
            }
            activeSocket?.send(wire) ?: false
        } catch (_: Exception) {
            false
        }
    }

    private fun closeSocketOnly() {
        try {
            activeSocket?.close(1000, "Client stopped")
        } catch (_: Exception) {
        }
        activeSocket = null
    }

    private suspend fun connectFlow(forceDiscovery: Boolean) {
        if (!shouldRun.get()) return

        if (!DiscoveryClient.isWifiOrLocalNetworkAvailable(appContext)) {
            stopHelloListener()
            waitingForWifi.set(true)
            currentIdleReason = IdleReason.NO_WIFI
            callbacks.onIdleWaiting(
                IdleReason.NO_WIFI,
                "En reposo (0 % datos móviles). Se activará al volver a tu Wi-Fi.",
            )
            return
        }

        waitingForWifi.set(false)
        val currentFp = WifiWhitelistStore.detectCurrentWifi(appContext)
        lastNetworkFingerprintId = currentFp?.id

        // Enforce GPS-free Wi-Fi whitelist unless user explicitly tapped "Buscar en este Wi-Fi"
        val bypass = bypassWhitelistOnce
        if (!bypass && !WifiWhitelistStore.isCurrentWifiAllowed(appContext)) {
            stopHelloListener()
            currentIdleReason = IdleReason.FOREIGN_WIFI
            val netHint = currentFp?.gateway?.let { " ($it)" }.orEmpty()
            callbacks.onIdleWaiting(
                IdleReason.FOREIGN_WIFI,
                "Wi-Fi externo$netHint fuera de tu whitelist. En reposo sin buscar.",
            )
            return
        }
        bypassWhitelistOnce = false

        val endpoint: PcEndpoint? = if (!forceDiscovery) {
            prefs.getSavedEndpoint()
        } else {
            null
        }

        if (endpoint != null) {
            currentIdleReason = IdleReason.NONE
            callbacks.onSearching("Conectando a ${endpoint.hostname} (${endpoint.ip})...")
            openWebSocket(endpoint, wasFromCache = true)
            return
        }

        currentIdleReason = IdleReason.NONE
        callbacks.onSearching("Buscando tu PC en el Wi-Fi...")
        val discovered = DiscoveryClient.discoverPc()
        if (discovered != null && shouldRun.get()) {
            val trusted = prefs.trustedPcName
            val discoveredHost = discovered.endpoint.hostname
            if (!allowAnyPcOnNextDiscovery && trusted != null && !trusted.equals(discoveredHost, ignoreCase = true)) {
                enterWaitingForPc("Se ignoró PC ajena ($discoveredHost). Esperando tu PC ($trusted)...")
                return
            }
            val trustNow = allowAnyPcOnNextDiscovery || trusted == null
            allowAnyPcOnNextDiscovery = false
            prefs.saveEndpoint(
                ip = discovered.endpoint.ip,
                port = discovered.endpoint.port,
                hostname = discoveredHost,
                trustHostname = trustNow,
            )
            openWebSocket(discovered.endpoint, wasFromCache = false)
        } else if (shouldRun.get()) {
            // PC is off right now -> stop active scanning and listen passively for Windows pc_hello!
            enterWaitingForPc("PC apagada o no encontrada. Esperando aviso al encender tu PC...")
        }
    }

    private fun enterWaitingForPc(message: String) {
        isConnected.set(false)
        currentIdleReason = IdleReason.WAITING_FOR_PC
        callbacks.onIdleWaiting(IdleReason.WAITING_FOR_PC, message)
        startHelloListener()
    }

    private fun startHelloListener() {
        if (helloListenerJob?.isActive == true) return
        helloListenerJob = scope.launch(Dispatchers.IO) {
            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(InetSocketAddress(HELLO_UDP_PORT))
                }
                helloSocket = socket
                val buf = ByteArray(2048)
                while (isActive && shouldRun.get() && !isConnected.get()) {
                    val packet = DatagramPacket(buf, buf.size)
                    socket.receive(packet)
                    val raw = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    val json = runCatching { JSONObject(raw) }.getOrNull() ?: continue
                    if (json.optString("service") != "clipsync" || json.optString("type") != "pc_hello") {
                        continue
                    }
                    val ip = json.optString("ip").ifBlank { packet.address?.hostAddress.orEmpty() }
                    val port = json.optInt("port", PrefsStore.DEFAULT_HTTP_PORT)
                    val host = json.optString("hostname", "PC Windows")
                    if (ip.isBlank()) continue

                    val trusted = prefs.trustedPcName
                    if (!allowAnyPcOnNextDiscovery && trusted != null && !trusted.equals(host, ignoreCase = true)) {
                        continue
                    }
                    prefs.saveEndpoint(ip = ip, port = port, hostname = host, trustHostname = trusted == null)
                    stopHelloListener()
                    currentIdleReason = IdleReason.NONE
                    openWebSocket(PcEndpoint(ip = ip, port = port, hostname = host), wasFromCache = false)
                    break
                }
            } catch (_: Exception) {
                // Socket closed cleanly on stop or connect
            } finally {
                runCatching { socket?.close() }
                if (helloSocket === socket) {
                    helloSocket = null
                }
            }
        }
    }

    private fun stopHelloListener() {
        helloListenerJob?.cancel()
        helloListenerJob = null
        runCatching { helloSocket?.close() }
        helloSocket = null
    }

    private fun openWebSocket(endpoint: PcEndpoint, wasFromCache: Boolean) {
        val deviceParam = URLEncoder.encode(Build.MODEL ?: "Android", "UTF-8")
        val url = "ws://${endpoint.ip}:${endpoint.port}/ws?device=$deviceParam&proto=${ClipSyncCrypto.PROTOCOL_VERSION}"
        sessionEncrypted = false

        val request = Request.Builder()
            .url(url)
            .header("X-ClipSync-Proto", ClipSyncCrypto.PROTOCOL_VERSION.toString())
            .build()
        activeSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                isConnected.set(true)
                currentIdleReason = IdleReason.NONE
                stopHelloListener()
                backoffMs = 2_000L
                if (prefs.optionalPin.isEmpty()) {
                    callbacks.onConnected(endpoint)
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleIncomingJson(webSocket, text, endpoint)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                isConnected.set(false)
                sessionEncrypted = false
                if (!shouldRun.get()) return
                if (code == 4001) {
                    shouldRun.set(false)
                    callbacks.onPinRejected()
                    return
                }
                if (code == 4002) {
                    shouldRun.set(false)
                    callbacks.onDisconnected(
                        "Versión incompatible: actualiza ClipSync en tu PC y teléfono a v2.2.",
                        isError = true,
                    )
                    return
                }
                callbacks.onDisconnected("Conexión cerrada por la PC.", isError = false)
                scheduleReconnect(forceDiscovery = true)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                isConnected.set(false)
                sessionEncrypted = false
                if (!shouldRun.get()) return
                if (response?.code == 401 || response?.code == 403) {
                    shouldRun.set(false)
                    callbacks.onPinRejected()
                    return
                }
                if (wasFromCache) {
                    // Cached IP failed -> do one immediate UDP discovery before entering passive wait
                    callbacks.onSearching("IP anterior no responde. Buscando tu PC...")
                    reconnectJob?.cancel()
                    reconnectJob = scope.launch(Dispatchers.IO) {
                        connectFlow(forceDiscovery = true)
                    }
                } else {
                    enterWaitingForPc("PC desconectada. Esperando aviso automático al encenderla...")
                }
            }
        })
    }

    private fun handleIncomingJson(webSocket: WebSocket, raw: String, endpoint: PcEndpoint) {
        try {
            var json = JSONObject(raw)
            if (json.optInt("v", -1) == ClipSyncCrypto.PROTOCOL_VERSION && json.has("enc")) {
                val pin = prefs.optionalPin
                if (pin.isEmpty()) {
                    shouldRun.set(false)
                    webSocket.close(4001, "PIN requerido")
                    callbacks.onPinRejected()
                    return
                }
                json = try {
                    ClipSyncCrypto.decryptJsonEnvelope(json, pin)
                } catch (_: Exception) {
                    shouldRun.set(false)
                    webSocket.close(4001, "PIN incorrecto")
                    callbacks.onPinRejected()
                    return
                }
            }
            when (json.optString("type")) {
                "auth_challenge" -> {
                    val nonce = json.optString("nonce", "")
                    val pin = prefs.optionalPin
                    if (pin.isEmpty() || nonce.isEmpty()) {
                        shouldRun.set(false)
                        webSocket.close(4001, "PIN requerido")
                        callbacks.onPinRejected()
                        return
                    }
                    sessionEncrypted = json.optBoolean("enc", true)
                    val proof = ClipSyncCrypto.computeWsAuthProof(pin, nonce)
                    val reply = JSONObject()
                        .put("type", "auth_response")
                        .put("proof", proof)
                        .toString()
                    webSocket.send(reply)
                }
                "welcome" -> {
                    sessionEncrypted = json.optBoolean("enc", sessionEncrypted)
                    val host = json.optString("hostname").ifBlank { endpoint.hostname }
                    prefs.saveEndpoint(endpoint.ip, endpoint.port, host)
                    callbacks.onConnected(endpoint.copy(hostname = host))
                }
                "ping" -> webSocket.send("""{"type":"pong"}""")
                "clipboard" -> {
                    val clipText = json.optString("text", "")
                    if (clipText.isNotEmpty()) {
                        callbacks.onClipboardReceived(clipText)
                    }
                }
                "clipboard_multipart" -> {
                    val arr = json.optJSONArray("parts")
                    if (arr != null && arr.length() > 0) {
                        val parts = ArrayList<String>(arr.length())
                        for (i in 0 until arr.length()) {
                            val chunk = arr.optString(i, "")
                            if (chunk.isNotEmpty()) {
                                parts.add(chunk)
                            }
                        }
                        if (parts.isNotEmpty()) {
                            callbacks.onClipboardMultipartReceived(parts)
                        }
                    }
                }
                "pins_sync" -> {
                    val arr = json.optJSONArray("items")
                    if (arr != null) {
                        callbacks.onPinsSyncReceived(arr)
                    }
                }
                "image_available" -> {
                    val id = json.optString("id", "")
                    if (id.isNotBlank()) {
                        callbacks.onImageAvailable(
                            IncomingImageMeta(
                                id = id,
                                mimeType = json.optString("mime", "image/png"),
                                ext = json.optString("ext", "png"),
                                width = json.optInt("width", 0),
                                height = json.optInt("height", 0),
                                byteLen = json.optInt("bytes", 0),
                                hash = json.optString("hash", ""),
                            ),
                        )
                    }
                }
            }
        } catch (_: Exception) {
            // Ignore malformed packets
        }
    }

    private fun scheduleReconnect(forceDiscovery: Boolean) {
        if (!shouldRun.get()) return
        val waitMs = backoffMs
        backoffMs = (backoffMs * 2).coerceAtMost(15_000L)
        reconnectJob?.cancel()
        reconnectJob = scope.launch(Dispatchers.IO) {
            delay(waitMs)
            if (isActive && shouldRun.get()) {
                connectFlow(forceDiscovery = forceDiscovery)
            }
        }
    }

    companion object {
        const val HELLO_UDP_PORT = 45456
    }
}
