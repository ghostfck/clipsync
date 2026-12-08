package com.clipsync.app.clipboard

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.SystemClock
import android.os.TransactionTooLargeException
import java.io.File
import java.security.MessageDigest

sealed class ClipboardWriteResult {
    data class Success(val byteCount: Int) : ClipboardWriteResult()
    data object IgnoredDuplicate : ClipboardWriteResult()
    data class TooLarge(val byteCount: Int) : ClipboardWriteResult()
    data class Error(val message: String) : ClipboardWriteResult()
}

/**
 * Shared anti-loop guard (SHA-256 + 2-second window) and safe clipboard writer
 * enforcing the 400 KB UTF-8 limit before calling Android's ClipboardManager.
 */
object ClipboardGuard {
    const val MAX_CLIPBOARD_BYTES: Int = 409_600 // 400 KB strict Android Binder safety limit (UTF-8)
    const val MAX_CLIPBOARD_UTF16_UNITS: Int = 409_600 // ~800 KB in Android Binder UTF-16
    private const val ANTI_LOOP_WINDOW_MS: Long = 2_000L

    private val lock = Any()
    private val recentHashes = HashMap<String, Long>()

    fun sha256(text: String): String = sha256Bytes(text.toByteArray(Charsets.UTF_8))

    fun sha256Bytes(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(String.format("%02x", b))
        }
        return sb.toString()
    }

    fun utf8ByteLength(text: String): Int = text.toByteArray(Charsets.UTF_8).size

    fun recordHash(hash: String): String {
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            pruneLocked(now)
            recentHashes[hash] = now
        }
        return hash
    }

    fun shouldIgnoreHash(hash: String): Boolean {
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            pruneLocked(now)
            val ts = recentHashes[hash] ?: return false
            return (now - ts) <= ANTI_LOOP_WINDOW_MS
        }
    }

    fun record(text: String): String = recordHash(sha256(text))

    fun shouldIgnore(text: String): Boolean = shouldIgnoreHash(sha256(text))

    fun recordBytes(bytes: ByteArray): String = recordHash(sha256Bytes(bytes))

    fun shouldIgnoreBytes(bytes: ByteArray): Boolean = shouldIgnoreHash(sha256Bytes(bytes))

    private fun pruneLocked(now: Long) {
        val iterator = recentHashes.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if ((now - entry.value) > ANTI_LOOP_WINDOW_MS) {
                iterator.remove()
            }
        }
    }

    /**
     * Writes plain UTF-8 text into Android's ClipboardManager safely.
     * Aborts before writing (without creating temp files) if UTF-8 size exceeds 400 KB,
     * and catches TransactionTooLargeException so the app never crashes.
     */
    fun writePlainTextSafely(
        context: Context,
        text: String,
        checkAntiLoop: Boolean = true,
    ): ClipboardWriteResult {
        val byteCount = utf8ByteLength(text)
        if (byteCount > MAX_CLIPBOARD_BYTES || text.length > MAX_CLIPBOARD_UTF16_UNITS) {
            return ClipboardWriteResult.TooLarge(byteCount)
        }

        if (checkAntiLoop && shouldIgnore(text)) {
            return ClipboardWriteResult.IgnoredDuplicate
        }

        val cm = context.applicationContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return ClipboardWriteResult.Error("No se pudo acceder al portapapeles de Android.")

        record(text)
        return try {
            val clip = ClipData.newPlainText("ClipSync", text)
            cm.setPrimaryClip(clip)
            ClipboardWriteResult.Success(byteCount)
        } catch (_: TransactionTooLargeException) {
            ClipboardWriteResult.TooLarge(byteCount)
        } catch (e: Exception) {
            ClipboardWriteResult.Error("No se pudo copiar al portapapeles: ${e.localizedMessage ?: "error desconocido"}")
        }
    }

    /**
     * Writes an image FileProvider URI into Android's ClipboardManager with an explicit image
     * MIME ClipDescription so Gboard and Samsung Keyboard display the image chip ready to paste.
     */
    fun writeImageUriSafely(
        context: Context,
        file: File,
        mimeType: String,
        imageBytesForGuard: ByteArray? = null,
        checkAntiLoop: Boolean = true,
    ): ClipboardWriteResult {
        if (!file.exists()) {
            return ClipboardWriteResult.Error("El archivo de imagen ya no existe.")
        }
        val byteCount = imageBytesForGuard?.size ?: file.length().toInt()
        if (imageBytesForGuard != null) {
            if (checkAntiLoop && shouldIgnoreBytes(imageBytesForGuard)) {
                return ClipboardWriteResult.IgnoredDuplicate
            }
            recordBytes(imageBytesForGuard)
        }

        val cm = context.applicationContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return ClipboardWriteResult.Error("No se pudo acceder al portapapeles de Android.")

        return try {
            val uri = ImageHelper.getContentUri(context, file)
            val safeMime = if (mimeType.startsWith("image/")) mimeType else "image/png"
            val clip = ClipData(
                ClipDescription("ClipSync", arrayOf(safeMime)),
                ClipData.Item(uri),
            )
            cm.setPrimaryClip(clip)
            ClipboardWriteResult.Success(byteCount)
        } catch (e: Exception) {
            ClipboardWriteResult.Error("No se pudo copiar la imagen: ${e.localizedMessage ?: "error desconocido"}")
        }
    }
}
