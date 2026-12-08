package com.clipsync.app.network

import android.content.Context
import android.os.Build
import com.clipsync.app.clipboard.ClipboardGuard
import com.clipsync.app.clipboard.ImageHelper
import com.clipsync.app.crypto.ClipSyncCrypto
import com.clipsync.app.data.PcEndpoint
import com.clipsync.app.data.PrefsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

sealed class SendResult {
    data class Success(val pcName: String, val byteCount: Int) : SendResult()
    data class Error(val userMessage: String, val queueable: Boolean = true) : SendResult()
}

class ClipSyncApi(private val context: Context) {
    private val prefs = PrefsStore(context)

    private val client = OkHttpClient.Builder()
        .connectTimeout(2500, TimeUnit.MILLISECONDS)
        .readTimeout(4000, TimeUnit.MILLISECONDS)
        .writeTimeout(4000, TimeUnit.MILLISECONDS)
        .build()

    private val mediaClient = OkHttpClient.Builder()
        .connectTimeout(3500, TimeUnit.MILLISECONDS)
        .readTimeout(25_000, TimeUnit.MILLISECONDS)
        .writeTimeout(25_000, TimeUnit.MILLISECONDS)
        .build()

    /**
     * Tries sending immediately to the cached PC IP; if unreachable or timed out,
     * silently discovers the PC via UDP Broadcast and retries automatically.
     */
    suspend fun sendPlainText(text: String): SendResult = withContext(Dispatchers.IO) {
        if (!DiscoveryClient.isWifiOrLocalNetworkAvailable(context)) {
            return@withContext SendResult.Error("Activa el Wi-Fi para enviar texto a tu PC.")
        }

        val byteCount = ClipboardGuard.utf8ByteLength(text)
        if (byteCount > ClipboardGuard.MAX_CLIPBOARD_BYTES) {
            return@withContext SendResult.Error(
                "El texto supera el límite seguro de 400 KB.",
                queueable = false,
            )
        }

        val saved = prefs.getSavedEndpoint()
        if (saved != null) {
            val firstTry = postToEndpoint(saved, text, byteCount)
            if (firstTry is SendResult.Success || isDefinitiveHttpRejection(firstTry)) {
                return@withContext firstTry
            }
        }

        // Cached IP failed, timed out, or didn't exist -> silent UDP discovery fallback
        val discovered = DiscoveryClient.discoverPc()
            ?: return@withContext SendResult.Error(
                "No se encontró la PC en el Wi-Fi. Verifica que ClipSync esté activo en Windows."
            )

        prefs.saveEndpoint(
            ip = discovered.endpoint.ip,
            port = discovered.endpoint.port,
            hostname = discovered.endpoint.hostname,
        )

        postToEndpoint(discovered.endpoint, text, byteCount)
    }

    /**
     * Uploads binary image bytes to Windows POST /clipboard/image with silent UDP discovery fallback.
     */
    suspend fun sendImageBytes(bytes: ByteArray, mimeType: String): SendResult = withContext(Dispatchers.IO) {
        if (!DiscoveryClient.isWifiOrLocalNetworkAvailable(context)) {
            return@withContext SendResult.Error("Activa el Wi-Fi para enviar la imagen a tu PC.", queueable = false)
        }

        if (bytes.isEmpty()) {
            return@withContext SendResult.Error("La imagen está vacía.", queueable = false)
        }
        if (bytes.size > ImageHelper.MAX_IMAGE_BYTES) {
            val maxMb = ImageHelper.MAX_IMAGE_BYTES / (1024 * 1024)
            return@withContext SendResult.Error(
                "La imagen supera el límite máximo de $maxMb MB.",
                queueable = false,
            )
        }

        val saved = prefs.getSavedEndpoint()
        if (saved != null) {
            val firstTry = postImageToEndpoint(saved, bytes, mimeType)
            if (firstTry is SendResult.Success || isDefinitiveHttpRejection(firstTry)) {
                return@withContext firstTry
            }
        }

        val discovered = DiscoveryClient.discoverPc()
            ?: return@withContext SendResult.Error(
                "No se encontró la PC en el Wi-Fi. Verifica que ClipSync esté activo en Windows.",
                queueable = false,
            )

        prefs.saveEndpoint(
            ip = discovered.endpoint.ip,
            port = discovered.endpoint.port,
            hostname = discovered.endpoint.hostname,
        )

        postImageToEndpoint(discovered.endpoint, bytes, mimeType)
    }

    /**
     * Downloads a binary image from Windows GET /images/{imageId}.
     */
    suspend fun downloadImage(endpoint: PcEndpoint, imageId: String): ByteArray? = withContext(Dispatchers.IO) {
        val path = "/images/$imageId"
        val reqBuilder = Request.Builder()
            .url("http://${endpoint.ip}:${endpoint.port}$path")
            .get()
        val pin = prefs.optionalPin
        if (pin.isNotEmpty()) {
            reqBuilder.header("X-ClipSync-Proto", ClipSyncCrypto.PROTOCOL_VERSION.toString())
            reqBuilder.header("X-ClipSync-Auth", ClipSyncCrypto.makeHttpAuthHeader(pin, "GET", path))
        }
        try {
            mediaClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                val body = resp.body ?: return@withContext null
                val contentLen = body.contentLength()
                if (contentLen > ImageHelper.MAX_IMAGE_BYTES + 64) return@withContext null
                val rawBytes = body.bytes()
                val finalBytes = if (resp.header("X-ClipSync-Enc").equals("v2", ignoreCase = true) && pin.isNotEmpty()) {
                    ClipSyncCrypto.decryptBytes(rawBytes, pin)
                } else {
                    rawBytes
                }
                if (finalBytes.isEmpty() || finalBytes.size > ImageHelper.MAX_IMAGE_BYTES) null else finalBytes
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun postImageToEndpoint(endpoint: PcEndpoint, bytes: ByteArray, mimeType: String): SendResult {
        val pin = prefs.optionalPin
        val path = "/clipboard/image"
        val wireBytes: ByteArray
        val mediaType = if (pin.isNotEmpty()) {
            wireBytes = ClipSyncCrypto.encryptBytes(bytes, pin)
            OCTET_MEDIA_TYPE
        } else {
            wireBytes = bytes
            (if (mimeType.startsWith("image/")) mimeType else "image/png").toMediaType()
        }

        val reqBuilder = Request.Builder()
            .url("http://${endpoint.ip}:${endpoint.port}$path")
            .header("X-ClipSync-Device", Build.MODEL ?: "Android")
            .post(wireBytes.toRequestBody(mediaType))

        if (pin.isNotEmpty()) {
            reqBuilder.header("X-ClipSync-Proto", ClipSyncCrypto.PROTOCOL_VERSION.toString())
            reqBuilder.header("X-ClipSync-Enc", "v2")
            reqBuilder.header("X-ClipSync-Auth", ClipSyncCrypto.makeHttpAuthHeader(pin, "POST", path))
        }

        return try {
            mediaClient.newCall(reqBuilder.build()).execute().use { resp ->
                when (resp.code) {
                    200 -> SendResult.Success(endpoint.hostname, bytes.size)
                    401 -> SendResult.Error(
                        "PIN incorrecto. Revísalo en la pantalla principal de ClipSync.",
                        queueable = false,
                    )
                    426 -> SendResult.Error(
                        "Versión incompatible: actualiza ClipSync en tu PC y teléfono a v2.2.",
                        queueable = false,
                    )
                    413 -> SendResult.Error(
                        "La imagen supera el límite máximo de 25 MB.",
                        queueable = false,
                    )
                    else -> SendResult.Error("La PC rechazó la imagen (código ${resp.code}).", queueable = false)
                }
            }
        } catch (_: SocketTimeoutException) {
            SendResult.Error("Tiempo de espera agotado al enviar la imagen.", queueable = false)
        } catch (_: IOException) {
            SendResult.Error("No se pudo conectar con la PC (${endpoint.ip}).", queueable = false)
        }
    }

    private fun isDefinitiveHttpRejection(result: SendResult): Boolean {
        return result is SendResult.Error &&
            (result.userMessage.contains("PIN", ignoreCase = true) ||
                result.userMessage.contains("incompatible", ignoreCase = true) ||
                result.userMessage.contains("límite", ignoreCase = true))
    }

    private fun postToEndpoint(endpoint: PcEndpoint, text: String, byteCount: Int): SendResult {
        val rawPayload = JSONObject()
            .put("text", text)
            .put("device", Build.MODEL ?: "Android")

        val pin = prefs.optionalPin
        val path = "/clipboard"
        val wireBody = if (pin.isNotEmpty()) {
            ClipSyncCrypto.encryptJsonEnvelope(rawPayload, pin).toString()
        } else {
            rawPayload.toString()
        }

        val reqBuilder = Request.Builder()
            .url("http://${endpoint.ip}:${endpoint.port}$path")
            .post(wireBody.toRequestBody(JSON_MEDIA_TYPE))

        if (pin.isNotEmpty()) {
            reqBuilder.header("X-ClipSync-Proto", ClipSyncCrypto.PROTOCOL_VERSION.toString())
            reqBuilder.header("X-ClipSync-Auth", ClipSyncCrypto.makeHttpAuthHeader(pin, "POST", path))
        }

        return try {
            client.newCall(reqBuilder.build()).execute().use { resp ->
                when (resp.code) {
                    200 -> SendResult.Success(endpoint.hostname, byteCount)
                    401 -> SendResult.Error(
                        "PIN incorrecto. Revísalo en la pantalla principal de ClipSync.",
                        queueable = false,
                    )
                    426 -> SendResult.Error(
                        "Versión incompatible: actualiza ClipSync en tu PC y teléfono a v2.2.",
                        queueable = false,
                    )
                    413 -> SendResult.Error(
                        "El texto supera el límite de 400 KB.",
                        queueable = false,
                    )
                    else -> SendResult.Error("La PC rechazó el envío (código ${resp.code}).")
                }
            }
        } catch (_: SocketTimeoutException) {
            SendResult.Error("Tiempo de espera agotado al conectar con la PC.")
        } catch (_: IOException) {
            SendResult.Error("No se pudo conectar con la PC (${endpoint.ip}).")
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val OCTET_MEDIA_TYPE = "application/octet-stream".toMediaType()
    }
}
