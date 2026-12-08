package com.clipsync.app.data

import android.content.Context
import com.clipsync.app.network.ClipSyncApi
import com.clipsync.app.network.SendResult
import com.clipsync.app.service.ClipSyncService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

data class QueuedItem(
    val id: String,
    val timestampMs: Long,
    val text: String,
    val byteLen: Int,
    val source: String = "App",
) {
    fun formattedTime(): String {
        val fmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        return fmt.format(Date(timestampMs))
    }
}

data class QueueFlushSummary(
    val sentCount: Int,
    val remainingCount: Int,
    val lastError: String? = null,
)

/**
 * Dedicated persistent store for texts queued when the Windows PC is offline/paused.
 * Completely independent from HistoryStore: never auto-deleted by retention rules or 'Limpiar textos'.
 */
object PendingQueueStore {
    private const val FILE_NAME = "clipsync_pending_queue.json"
    private const val SEND_GAP_MS = 350L

    private val lock = Any()
    private val flushing = AtomicBoolean(false)

    @Volatile
    private var initialized = false
    private var storageFile: File? = null

    private val _items = MutableStateFlow<List<QueuedItem>>(emptyList())
    val items: StateFlow<List<QueuedItem>> = _items.asStateFlow()

    private val _isSending = MutableStateFlow(false)
    val isSending: StateFlow<Boolean> = _isSending.asStateFlow()

    fun init(context: Context) {
        synchronized(lock) {
            if (initialized) return
            storageFile = File(context.applicationContext.filesDir, FILE_NAME)
            loadLocked()
            initialized = true
        }
    }

    fun enqueue(context: Context, text: String, source: String): QueuedItem {
        init(context)
        synchronized(lock) {
            // Avoid consecutive duplicate entries if the user taps 'A PC' twice while offline
            val existingTop = _items.value.firstOrNull()
            if (existingTop != null && existingTop.text == text) {
                return existingTop
            }
            val item = QueuedItem(
                id = UUID.randomUUID().toString().take(10),
                timestampMs = System.currentTimeMillis(),
                text = text,
                byteLen = text.toByteArray(Charsets.UTF_8).size,
                source = source,
            )
            val updated = ArrayList<QueuedItem>(_items.value.size + 1)
            updated.add(item)
            updated.addAll(_items.value)
            _items.value = updated
            saveLocked()
            return item
        }
    }

    fun remove(context: Context, id: String) {
        init(context)
        synchronized(lock) {
            val updated = _items.value.filterNot { it.id == id }
            if (updated.size != _items.value.size) {
                _items.value = updated
                saveLocked()
            }
        }
    }

    fun clear(context: Context): Int {
        init(context)
        synchronized(lock) {
            val count = _items.value.size
            if (count > 0) {
                _items.value = emptyList()
                saveLocked()
            }
            return count
        }
    }

    suspend fun sendSingle(context: Context, id: String): SendResult = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        init(appCtx)
        val item = synchronized(lock) { _items.value.firstOrNull { it.id == id } }
            ?: return@withContext SendResult.Error("El elemento ya no está en la cola.", queueable = false)

        if (!flushing.compareAndSet(false, true)) {
            return@withContext SendResult.Error("Ya hay un envío en curso.", queueable = false)
        }
        _isSending.value = true
        try {
            val result = ClipSyncApi(appCtx).sendPlainText(item.text)
            if (result is SendResult.Success) {
                remove(appCtx, item.id)
                HistoryStore.addText(appCtx, LogKind.SENT, item.text, result.pcName)
                ClipSyncService.notifyTextSentIfRunning(
                    appCtx,
                    "Enviado desde cola a ${result.pcName} (${result.byteCount} bytes)",
                )
            }
            result
        } finally {
            _isSending.value = false
            flushing.set(false)
        }
    }

    /**
     * Sends queued texts in chronological order (oldest -> newest) with a short gap
     * so Windows records every entry cleanly and leaves the newest text ready for Ctrl+V.
     */
    suspend fun flushAll(context: Context): QueueFlushSummary = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        init(appCtx)

        val snapshot = synchronized(lock) { _items.value.reversed() }
        if (snapshot.isEmpty()) {
            return@withContext QueueFlushSummary(0, 0, null)
        }
        if (!flushing.compareAndSet(false, true)) {
            return@withContext QueueFlushSummary(0, snapshot.size, "Ya hay un envío en curso.")
        }

        _isSending.value = true
        val api = ClipSyncApi(appCtx)
        var sent = 0
        var lastError: String? = null
        try {
            for ((index, item) in snapshot.withIndex()) {
                when (val result = api.sendPlainText(item.text)) {
                    is SendResult.Success -> {
                        sent++
                        remove(appCtx, item.id)
                        HistoryStore.addText(appCtx, LogKind.SENT, item.text, result.pcName)
                        ClipSyncService.notifyTextSentIfRunning(
                            appCtx,
                            "Cola enviada a ${result.pcName} ($sent/${snapshot.size})",
                        )
                        if (index < snapshot.lastIndex) {
                            delay(SEND_GAP_MS)
                        }
                    }
                    is SendResult.Error -> {
                        lastError = result.userMessage
                        // Stop flushing immediately if PC is unreachable or PIN is invalid; keep remaining items safe
                        break
                    }
                }
            }
            val remaining = synchronized(lock) { _items.value.size }
            QueueFlushSummary(sentCount = sent, remainingCount = remaining, lastError = lastError)
        } finally {
            _isSending.value = false
            flushing.set(false)
        }
    }

    private fun loadLocked() {
        val file = storageFile ?: return
        if (!file.exists()) return
        try {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val arr = root.optJSONArray("items") ?: return
            val loaded = ArrayList<QueuedItem>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val text = obj.optString("text", "")
                if (text.isEmpty()) continue
                loaded.add(
                    QueuedItem(
                        id = obj.optString("id", UUID.randomUUID().toString().take(10)),
                        timestampMs = obj.optLong("timestampMs", System.currentTimeMillis()),
                        text = text,
                        byteLen = obj.optInt("byteLen", text.toByteArray(Charsets.UTF_8).size),
                        source = obj.optString("source", "App"),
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
                        .put("timestampMs", item.timestampMs)
                        .put("text", item.text)
                        .put("byteLen", item.byteLen)
                        .put("source", item.source),
                )
            }
            val root = JSONObject().put("items", arr)
            file.writeText(root.toString(), Charsets.UTF_8)
        } catch (_: Exception) {
        }
    }
}
