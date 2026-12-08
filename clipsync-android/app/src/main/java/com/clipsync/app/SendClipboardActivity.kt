package com.clipsync.app

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.clipsync.app.clipboard.ClipboardGuard
import com.clipsync.app.clipboard.ClipboardWriteResult
import com.clipsync.app.clipboard.ImageHelper
import com.clipsync.app.clipboard.LoadedImage
import com.clipsync.app.data.HistoryStore
import com.clipsync.app.data.LogKind
import com.clipsync.app.data.PendingQueueStore
import com.clipsync.app.network.ClipSyncApi
import com.clipsync.app.network.SendResult
import com.clipsync.app.service.ClipSyncService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Transparent no-UI Activity invoked via:
 *  1) Intent.ACTION_PROCESS_TEXT ("Copiar a ClipSync" in floating text selection menu)
 *  2) Intent.ACTION_SEND (text/plain in Android Share sheet)
 *  3) ACTION_SEND_CURRENT_CLIPBOARD ("A PC" button directly in the persistent notification)
 *
 * For ACTION_SEND_CURRENT_CLIPBOARD, waits ~40 ms for window focus so Android 10+ allows
 * reading the current clipboard natively without root, then closes immediately with finish().
 */
class SendClipboardActivity : Activity() {
    private var waitingForClipboardFocus = false
    private var handled = false
    private val timeoutHandler = Handler(Looper.getMainLooper())
    private val timeoutRunnable = Runnable {
        if (waitingForClipboardFocus && !handled) {
            handled = true
            readCurrentClipboardAndSend()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (intent?.action == ACTION_SEND_CURRENT_CLIPBOARD) {
            waitingForClipboardFocus = true
            // Safety fallback in case focus callback is delayed
            timeoutHandler.postDelayed(timeoutRunnable, 500L)
            return
        }

        // Check if user shared an image via Android Share sheet (image/*)
        val sharedImageUri = extractSharedImageUri(intent)
        if (sharedImageUri != null) {
            readAndDispatchImageUri(sharedImageUri, source = "Compartir")
            return
        }

        val text = extractPlainText(intent)
        val source = when (intent?.action) {
            Intent.ACTION_PROCESS_TEXT -> "Menú texto"
            Intent.ACTION_SEND -> "Compartir"
            else -> "App"
        }
        // Close the transparent activity immediately so the user stays in their app
        finish()

        if (text.isNullOrBlank()) {
            Toast.makeText(applicationContext, "No se encontró texto para enviar.", Toast.LENGTH_SHORT).show()
            return
        }

        dispatchSend(text, copyLocallyFirst = true, source = source)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && waitingForClipboardFocus && !handled) {
            handled = true
            timeoutHandler.removeCallbacks(timeoutRunnable)
            readCurrentClipboardAndSend()
        }
    }

    override fun onDestroy() {
        timeoutHandler.removeCallbacks(timeoutRunnable)
        super.onDestroy()
    }

    private fun readCurrentClipboardAndSend() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clip = try {
            cm?.primaryClip
        } catch (_: Exception) {
            null
        }
        val firstItem = if (clip != null && clip.itemCount > 0) clip.getItemAt(0) else null
        val clipUri = firstItem?.uri
        val isImageClip = clipUri != null && (
            contentResolver.getType(clipUri)?.startsWith("image/") == true ||
                clip?.description?.hasMimeType("image/*") == true
            )

        val source = intent?.getStringExtra(EXTRA_SOURCE) ?: "Notificación"
        if (isImageClip && clipUri != null) {
            readAndDispatchImageUri(clipUri, source = source)
            return
        }

        val text = firstItem?.coerceToText(this)?.toString()

        finish()
        overridePendingTransition(0, 0)

        if (text.isNullOrBlank()) {
            Toast.makeText(applicationContext, "El portapapeles no tiene texto ni imagen para enviar.", Toast.LENGTH_SHORT).show()
            return
        }

        // Record hash in anti-loop guard and send directly (text is already in local clipboard)
        ClipboardGuard.record(text)
        dispatchSend(text, copyLocallyFirst = false, source = source)
    }

    /**
     * Reads the image bytes while the Activity still holds the temporary URI grant,
     * then closes immediately and uploads in the background.
     */
    private fun readAndDispatchImageUri(uri: Uri, source: String) {
        val appContext = applicationContext
        sendScope.launch {
            val loaded = ImageHelper.readImageFromUri(this@SendClipboardActivity, uri)
            withContext(Dispatchers.Main) {
                if (!isFinishing) {
                    finish()
                    overridePendingTransition(0, 0)
                }
            }
            if (loaded == null) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        appContext,
                        "No se pudo leer la imagen (o supera el límite de 25 MB).",
                        Toast.LENGTH_LONG,
                    ).show()
                }
                return@launch
            }
            dispatchImageSend(appContext, loaded, source)
        }
    }

    private suspend fun dispatchImageSend(appContext: Context, loaded: LoadedImage, source: String) {
        ClipboardGuard.recordBytes(loaded.bytes)
        val result = ClipSyncApi(appContext).sendImageBytes(loaded.bytes, loaded.mimeType)
        withContext(Dispatchers.Main) {
            when (result) {
                is SendResult.Success -> {
                    val (imgId, savedFile) = ImageHelper.saveBytesToInternalFile(
                        appContext,
                        loaded.bytes,
                        loaded.ext,
                    )
                    HistoryStore.addImage(
                        context = appContext,
                        kind = LogKind.SENT,
                        imageId = imgId,
                        imagePath = savedFile.absolutePath,
                        byteLen = loaded.bytes.size,
                        width = loaded.width,
                        height = loaded.height,
                        mimeType = loaded.mimeType,
                        peerName = result.pcName,
                        sourceTag = if (source == "Compartir") "Imagen" else source,
                    )
                    val kb = loaded.bytes.size / 1024
                    ClipSyncService.notifyTextSentIfRunning(
                        appContext,
                        "Imagen enviada a ${result.pcName} (${loaded.width}×${loaded.height} · $kb KB)",
                    )
                    Toast.makeText(
                        appContext,
                        "Imagen enviada a ClipSync (${result.pcName})",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
                is SendResult.Error -> {
                    HistoryStore.addEvent(appContext, result.userMessage, isError = true)
                    Toast.makeText(appContext, result.userMessage, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun extractSharedImageUri(intent: Intent?): Uri? {
        if (intent == null || intent.action != Intent.ACTION_SEND) return null
        val type = intent.type?.lowercase() ?: return null
        if (!type.startsWith("image/")) return null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_STREAM)
        }
    }

    private fun dispatchSend(text: String, copyLocallyFirst: Boolean, source: String) {
        val appContext = applicationContext
        sendScope.launch {
            if (copyLocallyFirst) {
                val localCopy = withContext(Dispatchers.Main) {
                    ClipboardGuard.writePlainTextSafely(appContext, text, checkAntiLoop = false)
                }

                if (localCopy is ClipboardWriteResult.TooLarge) {
                    val kb = localCopy.byteCount / 1024
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            appContext,
                            "Texto de $kb KB supera el límite seguro de 400 KB de Android.",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                    return@launch
                }
            } else {
                val byteCount = ClipboardGuard.utf8ByteLength(text)
                if (byteCount > ClipboardGuard.MAX_CLIPBOARD_BYTES) {
                    val kb = byteCount / 1024
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            appContext,
                            "Texto de $kb KB supera el límite seguro de 400 KB de Android.",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                    return@launch
                }
            }

            // Send over LAN HTTP POST (auto-discovers PC via UDP if saved IP fails)
            val result = ClipSyncApi(appContext).sendPlainText(text)
            withContext(Dispatchers.Main) {
                when (result) {
                    is SendResult.Success -> {
                        HistoryStore.addText(appContext, LogKind.SENT, text, result.pcName)
                        ClipSyncService.notifyTextSentIfRunning(
                            appContext,
                            "Texto enviado a ${result.pcName} (${result.byteCount} bytes)",
                        )
                        Toast.makeText(
                            appContext,
                            "Enviado a ClipSync (${result.pcName})",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                    is SendResult.Error -> {
                        if (result.queueable) {
                            PendingQueueStore.enqueue(appContext, text, source)
                            HistoryStore.addEvent(
                                appContext,
                                "PC no disponible · Texto guardado en cola ($source).",
                                isError = false,
                            )
                            Toast.makeText(
                                appContext,
                                "PC no disponible · Guardado en cola",
                                Toast.LENGTH_SHORT,
                            ).show()
                        } else {
                            HistoryStore.addEvent(appContext, result.userMessage, isError = true)
                            Toast.makeText(appContext, result.userMessage, Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        }
    }

    private fun extractPlainText(intent: Intent?): String? {
        if (intent == null) return null
        return when (intent.action) {
            Intent.ACTION_PROCESS_TEXT -> intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
                ?: intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
            else -> null
        }
    }

    companion object {
        const val ACTION_SEND_CURRENT_CLIPBOARD = "com.clipsync.app.action.SEND_CURRENT_CLIPBOARD"
        const val EXTRA_SOURCE = "extra_source"
        private val sendScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
