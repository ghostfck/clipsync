package com.clipsync.app.data

import android.content.Context
import com.clipsync.app.crypto.PinKeystore

data class PcEndpoint(
    val ip: String,
    val port: Int = PrefsStore.DEFAULT_HTTP_PORT,
    val hostname: String = "PC Windows",
)

class PrefsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var lastPcIp: String?
        get() = prefs.getString(KEY_LAST_IP, null)?.trim()?.takeIf { it.isNotEmpty() }
        set(value) = prefs.edit().putString(KEY_LAST_IP, value?.trim().orEmpty()).apply()

    var lastPcPort: Int
        get() = prefs.getInt(KEY_LAST_PORT, DEFAULT_HTTP_PORT)
        set(value) = prefs.edit().putInt(KEY_LAST_PORT, value).apply()

    var lastPcName: String
        get() = prefs.getString(KEY_LAST_NAME, "PC Windows") ?: "PC Windows"
        set(value) = prefs.edit().putString(KEY_LAST_NAME, value).apply()

    var trustedPcName: String?
        get() = prefs.getString(KEY_TRUSTED_PC_NAME, null)?.trim()?.takeIf { it.isNotEmpty() }
        set(value) = prefs.edit().putString(KEY_TRUSTED_PC_NAME, value?.trim().orEmpty()).apply()

    var optionalPin: String
        get() {
            val enc = prefs.getString(KEY_PIN_ENC, null)
            if (enc != null) {
                if (enc.isEmpty()) return ""
                return PinKeystore.decrypt(enc)?.trim().orEmpty()
            }
            // One-time transparent migration from legacy plaintext SharedPreferences key
            val legacy = prefs.getString(KEY_PIN, null)?.trim().orEmpty()
            if (legacy.isNotEmpty()) {
                val protected = PinKeystore.encrypt(legacy)
                if (protected != null) {
                    prefs.edit()
                        .putString(KEY_PIN_ENC, protected)
                        .remove(KEY_PIN)
                        .apply()
                }
            }
            return legacy
        }
        set(value) {
            val clean = value.trim()
            if (clean.isEmpty()) {
                prefs.edit()
                    .putString(KEY_PIN_ENC, "")
                    .remove(KEY_PIN)
                    .apply()
                return
            }
            val protected = PinKeystore.encrypt(clean)
            if (protected != null) {
                prefs.edit()
                    .putString(KEY_PIN_ENC, protected)
                    .remove(KEY_PIN)
                    .apply()
            } else {
                prefs.edit().putString(KEY_PIN, clean).apply()
            }
        }

    var shizukuEnabled: Boolean
        get() = prefs.getBoolean(KEY_SHIZUKU_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_SHIZUKU_ENABLED, value).apply()

    var historyRetention: String
        get() = prefs.getString(KEY_HISTORY_RETENTION, "daily") ?: "daily"
        set(value) = prefs.edit().putString(KEY_HISTORY_RETENTION, value).apply()

    var queueAutoSend: Boolean
        get() = prefs.getBoolean(KEY_QUEUE_AUTO_SEND, false)
        set(value) = prefs.edit().putBoolean(KEY_QUEUE_AUTO_SEND, value).apply()

    var autoSaveImagesToGallery: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SAVE_GALLERY, false)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_SAVE_GALLERY, value).apply()

    var autoSendScreenshots: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SEND_SCREENSHOTS, false)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_SEND_SCREENSHOTS, value).apply()

    var lastUpdateCheckMs: Long
        get() = prefs.getLong(KEY_LAST_UPDATE_CHECK_MS, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_UPDATE_CHECK_MS, value).apply()

    fun getSavedEndpoint(): PcEndpoint? {
        val ip = lastPcIp ?: return null
        return PcEndpoint(ip = ip, port = lastPcPort, hostname = lastPcName)
    }

    fun saveEndpoint(ip: String, port: Int, hostname: String? = null, trustHostname: Boolean = false) {
        prefs.edit()
            .putString(KEY_LAST_IP, ip.trim())
            .putInt(KEY_LAST_PORT, port)
            .apply {
                if (!hostname.isNullOrBlank()) {
                    val cleanHost = hostname.trim()
                    putString(KEY_LAST_NAME, cleanHost)
                    if (trustHostname || trustedPcName == null) {
                        putString(KEY_TRUSTED_PC_NAME, cleanHost)
                    }
                }
            }
            .apply()
    }

    companion object {
        const val DEFAULT_HTTP_PORT = 45455
        const val DEFAULT_UDP_PORT = 45454
        private const val PREFS_NAME = "clipsync_prefs"
        private const val KEY_LAST_IP = "last_pc_ip"
        private const val KEY_LAST_PORT = "last_pc_port"
        private const val KEY_LAST_NAME = "last_pc_name"
        private const val KEY_TRUSTED_PC_NAME = "trusted_pc_name"
        private const val KEY_PIN = "optional_pin"
        private const val KEY_PIN_ENC = "pin_keystore_enc"
        private const val KEY_SHIZUKU_ENABLED = "shizuku_enabled"
        private const val KEY_HISTORY_RETENTION = "history_retention"
        private const val KEY_QUEUE_AUTO_SEND = "queue_auto_send"
        private const val KEY_AUTO_SAVE_GALLERY = "auto_save_gallery"
        private const val KEY_AUTO_SEND_SCREENSHOTS = "auto_send_screenshots"
        private const val KEY_LAST_UPDATE_CHECK_MS = "last_update_check_ms"
    }
}
