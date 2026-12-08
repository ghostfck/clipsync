package com.clipsync.app.crypto

import android.util.Base64
import org.json.JSONObject
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * End-to-end LAN encryption (AES-256-GCM, Protocol v2) matching clipsync-windows/clipsync/crypto.py.
 */
object ClipSyncCrypto {
    const val PROTOCOL_VERSION = 2
    private val KDF_SALT = "ClipSync-LAN-E2E-v2-Salt".toByteArray(Charsets.UTF_8)
    private const val KDF_ITERATIONS = 100_000
    private val AAD_BYTES = "clipsync-v2".toByteArray(Charsets.UTF_8)
    private val BINARY_MAGIC = byteArrayOf('C'.code.toByte(), 'S'.code.toByte(), '2'.code.toByte(), 0)
    private const val NONCE_SIZE = 12
    private const val GCM_TAG_BITS = 128

    private val secureRandom = SecureRandom()
    @Volatile
    private var cachedPin: String? = null
    @Volatile
    private var cachedKey: ByteArray? = null

    @Synchronized
    fun deriveKey(pin: String): ByteArray {
        val normalized = pin.trim()
        require(normalized.isNotEmpty()) { "PIN vacío: no se puede derivar clave." }
        if (normalized == cachedPin && cachedKey != null) {
            return cachedKey!!
        }
        val spec = PBEKeySpec(normalized.toCharArray(), KDF_SALT, KDF_ITERATIONS, 256)
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val derived = factory.generateSecret(spec).encoded
        spec.clearPassword()
        cachedPin = normalized
        cachedKey = derived
        return derived
    }

    fun encryptBytes(plaintext: ByteArray, pin: String): ByteArray {
        val key = SecretKeySpec(deriveKey(pin), "AES")
        val nonce = ByteArray(NONCE_SIZE).also { secureRandom.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, nonce))
        cipher.updateAAD(AAD_BYTES)
        val ct = cipher.doFinal(plaintext)

        val out = ByteArray(BINARY_MAGIC.size + NONCE_SIZE + ct.size)
        System.arraycopy(BINARY_MAGIC, 0, out, 0, BINARY_MAGIC.size)
        System.arraycopy(nonce, 0, out, BINARY_MAGIC.size, NONCE_SIZE)
        System.arraycopy(ct, 0, out, BINARY_MAGIC.size + NONCE_SIZE, ct.size)
        return out
    }

    fun decryptBytes(blob: ByteArray, pin: String): ByteArray {
        val headerLen = BINARY_MAGIC.size
        if (blob.size < headerLen + NONCE_SIZE + 16) {
            throw IllegalArgumentException("Formato binario cifrado inválido.")
        }
        for (i in BINARY_MAGIC.indices) {
            if (blob[i] != BINARY_MAGIC[i]) {
                throw IllegalArgumentException("Encabezado binario cifrado inválido.")
            }
        }
        val key = SecretKeySpec(deriveKey(pin), "AES")
        val nonce = blob.copyOfRange(headerLen, headerLen + NONCE_SIZE)
        val ct = blob.copyOfRange(headerLen + NONCE_SIZE, blob.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, nonce))
        cipher.updateAAD(AAD_BYTES)
        return cipher.doFinal(ct)
    }

    fun encryptJsonEnvelope(payload: JSONObject, pin: String): JSONObject {
        val raw = payload.toString().toByteArray(Charsets.UTF_8)
        val key = SecretKeySpec(deriveKey(pin), "AES")
        val nonce = ByteArray(NONCE_SIZE).also { secureRandom.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, nonce))
        cipher.updateAAD(AAD_BYTES)
        val ct = cipher.doFinal(raw)

        val combined = ByteArray(NONCE_SIZE + ct.size)
        System.arraycopy(nonce, 0, combined, 0, NONCE_SIZE)
        System.arraycopy(ct, 0, combined, NONCE_SIZE, ct.size)
        val token = Base64.encodeToString(combined, Base64.NO_WRAP)
        return JSONObject()
            .put("v", PROTOCOL_VERSION)
            .put("enc", token)
    }

    fun decryptJsonEnvelope(envelope: JSONObject, pin: String): JSONObject {
        if (envelope.optInt("v", -1) != PROTOCOL_VERSION) {
            throw IllegalArgumentException("Versión de sobre cifrado no soportada.")
        }
        val token = envelope.optString("enc", "")
        if (token.isEmpty()) {
            throw IllegalArgumentException("Sobre cifrado vacío.")
        }
        val combined = Base64.decode(token, Base64.DEFAULT)
        if (combined.size < NONCE_SIZE + 16) {
            throw IllegalArgumentException("Sobre cifrado truncado.")
        }
        val key = SecretKeySpec(deriveKey(pin), "AES")
        val nonce = combined.copyOfRange(0, NONCE_SIZE)
        val ct = combined.copyOfRange(NONCE_SIZE, combined.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, nonce))
        cipher.updateAAD(AAD_BYTES)
        val plain = cipher.doFinal(ct)
        return JSONObject(String(plain, Charsets.UTF_8))
    }

    fun makeHttpAuthHeader(pin: String, method: String, path: String): String {
        val ts = System.currentTimeMillis() / 1000L
        val msg = "$ts:${method.uppercase()}:$path"
        val sig = hmacSha256Hex(deriveKey(pin), msg.toByteArray(Charsets.UTF_8))
        return "$ts.$sig"
    }

    fun computeWsAuthProof(pin: String, nonceHex: String): String {
        return hmacSha256Hex(deriveKey(pin), nonceHex.toByteArray(Charsets.UTF_8))
    }

    private fun hmacSha256Hex(keyBytes: ByteArray, message: ByteArray): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(keyBytes, "HmacSHA256"))
        val digest = mac.doFinal(message)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(String.format("%02x", b))
        }
        return sb.toString()
    }
}
