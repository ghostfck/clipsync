package com.clipsync.app.data

import android.content.Context
import com.clipsync.app.clipboard.ImageHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

enum class LogKind {
    SENT,
    RECEIVED,
    SYSTEM,
    ERROR,
}

enum class RetentionPolicy(
    val key: String,
    val label: String,
    val maxAgeMs: Long?,
) {
    DAILY("daily", "Diario (24 h)", 86_400_000L),
    WEEKLY("weekly", "Semanal (7 días)", 7L * 86_400_000L),
    MONTHLY("monthly", "Mensual (30 días)", 30L * 86_400_000L),
    ON_CLOSE("on_close", "Al detener", null),
    NEVER("never", "Nunca", null);

    companion object {
        fun fromKey(key: String?): RetentionPolicy =
            entries.firstOrNull { it.key == key } ?: DAILY
    }
}

data class HistoryEntry(
    val id: String,
    val timestampMs: Long,
    val kind: LogKind,
    val summary: String,
    val text: String? = null,
    val byteLen: Int = 0,
    val imageId: String? = null,
    val imagePath: String? = null,
    val imageWidth: Int = 0,
    val imageHeight: Int = 0,
    val mimeType: String? = null,
) {
    val isTextEntry: Boolean
        get() = (kind == LogKind.SENT || kind == LogKind.RECEIVED) && !text.isNullOrEmpty()

    val isImageEntry: Boolean
        get() = (kind == LogKind.SENT || kind == LogKind.RECEIVED) && !imagePath.isNullOrEmpty()

    val isMediaEntry: Boolean
        get() = isTextEntry || isImageEntry

    fun formattedTime(): String {
        val fmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        return fmt.format(Date(timestampMs))
    }
}

/**
 * Private on-device activity & clipboard history store with configurable retention.
 * Manual clear and automatic retention remove texts, images, and connection/system events
 * while keeping Pinned items and PendingQueue completely untouched.
 */
object HistoryStore {
    private const val FILE_NAME = "clipsync_history.json"
    private const val MAX_ENTRIES = 100
    private const val MAX_SYSTEM_EVENTS = 15
    private const val MAX_TOTAL_TEXT_BYTES = 16 * 1024 * 1024 // 16 MB cap to prevent OOM on large batches
    private const val MAX_TOTAL_IMAGE_BYTES = ImageHelper.MAX_HISTORY_IMAGE_BYTES // 250 MB cap for image files

    private val lock = Any()
    @Volatile
    private var initialized = false
    private var storageFile: File? = null
    private var imagesDirFile: File? = null
    private var prefsStore: PrefsStore? = null

    private val _entries = MutableStateFlow<List<HistoryEntry>>(emptyList())
    val entries: StateFlow<List<HistoryEntry>> = _entries.asStateFlow()

    private val _retention = MutableStateFlow(RetentionPolicy.DAILY)
    val retention: StateFlow<RetentionPolicy> = _retention.asStateFlow()

    fun init(context: Context) {
        synchronized(lock) {
            if (initialized) {
                pruneExpiredLocked()
                return
            }
            val appCtx = context.applicationContext
            storageFile = File(appCtx.filesDir, FILE_NAME)
            imagesDirFile = ImageHelper.imagesDir(appCtx)
            prefsStore = PrefsStore(appCtx)
            _retention.value = RetentionPolicy.fromKey(prefsStore?.historyRetention)
            loadLocked()
            pruneExpiredLocked()
            sweepOrphanImagesLocked()
            initialized = true
        }
    }

    fun addEvent(context: Context, summary: String, isError: Boolean = false) {
        init(context)
        val kind = if (isError) LogKind.ERROR else LogKind.SYSTEM
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val current = _entries.value
            val head = current.firstOrNull()
            if (head != null && !head.isMediaEntry && head.kind == kind && head.summary == summary) {
                val updated = ArrayList<HistoryEntry>(current.size)
                updated.add(head.copy(timestampMs = now))
                for (i in 1 until current.size) {
                    updated.add(current[i])
                }
                _entries.value = updated
                pruneExpiredLocked()
                saveLocked()
                return
            }
        }
        val entry = HistoryEntry(
            id = UUID.randomUUID().toString().take(10),
            timestampMs = now,
            kind = kind,
            summary = summary,
            text = null,
            byteLen = 0,
        )
        insert(entry)
    }

    fun addText(context: Context, kind: LogKind, text: String, peerName: String) {
        init(context)
        val bytes = text.toByteArray(Charsets.UTF_8).size
        val summary = if (kind == LogKind.SENT) {
            "Enviado a $peerName"
        } else {
            "Recibido desde $peerName"
        }
        val entry = HistoryEntry(
            id = UUID.randomUUID().toString().take(10),
            timestampMs = System.currentTimeMillis(),
            kind = kind,
            summary = summary,
            text = text,
            byteLen = bytes,
        )
        insert(entry)
    }

    /**
     * Stores all parts of an auto-split message in reading order (Parte 1/N on top, then 2/N...)
     * while keeping every entry's text 100% pure with zero prefix.
     */
    fun addMultipartReceived(context: Context, parts: List<String>, peerName: String) {
        if (parts.isEmpty()) return
        init(context)
        val now = System.currentTimeMillis()
        val total = parts.size
        val batch = parts.mapIndexed { index, partText ->
            HistoryEntry(
                id = UUID.randomUUID().toString().take(10),
                timestampMs = now,
                kind = LogKind.RECEIVED,
                summary = "Parte ${index + 1}/$total · $peerName",
                text = partText,
                byteLen = partText.toByteArray(Charsets.UTF_8).size,
            )
        }
        insertBatch(batch)
    }

    fun addImage(
        context: Context,
        kind: LogKind,
        imageId: String,
        imagePath: String,
        byteLen: Int,
        width: Int,
        height: Int,
        mimeType: String,
        peerName: String,
        sourceTag: String? = null,
    ) {
        init(context)
        val summary = if (kind == LogKind.SENT) {
            if (!sourceTag.isNullOrBlank()) "$sourceTag → $peerName" else "Imagen enviada a $peerName"
        } else {
            "Imagen desde $peerName"
        }
        val entry = HistoryEntry(
            id = UUID.randomUUID().toString().take(10),
            timestampMs = System.currentTimeMillis(),
            kind = kind,
            summary = summary,
            text = null,
            byteLen = byteLen,
            imageId = imageId,
            imagePath = imagePath,
            imageWidth = width,
            imageHeight = height,
            mimeType = mimeType,
        )
        insert(entry)
    }

    fun clearAll(context: Context): Int {
        init(context)
        synchronized(lock) {
            val removedEntries = _entries.value
            if (removedEntries.isEmpty()) return 0
            _entries.value = emptyList()
            deleteImageFiles(removedEntries)
            saveLocked()
            return removedEntries.size
        }
    }

    fun clearTexts(context: Context): Int = clearAll(context)

    fun setRetention(context: Context, policy: RetentionPolicy) {
        init(context)
        synchronized(lock) {
            _retention.value = policy
            prefsStore?.historyRetention = policy.key
            pruneExpiredLocked()
            saveLocked()
        }
    }

    fun pruneExpired(context: Context) {
        init(context)
        synchronized(lock) {
            pruneExpiredLocked()
        }
    }

    fun onServiceStopped(context: Context) {
        init(context)
        synchronized(lock) {
            if (_retention.value == RetentionPolicy.ON_CLOSE) {
                val removed = _entries.value
                _entries.value = emptyList()
                deleteImageFiles(removed)
            }
            saveLocked()
        }
    }

    private fun deleteImageFiles(entries: List<HistoryEntry>) {
        for (item in entries) {
            val path = item.imagePath ?: continue
            try {
                val f = File(path)
                if (f.exists()) f.delete()
            } catch (_: Exception) {
            }
        }
    }

    private fun sweepOrphanImagesLocked() {
        val dir = imagesDirFile ?: return
        if (!dir.exists()) return
        try {
            val referenced = _entries.value.mapNotNull { it.imagePath?.let { p -> File(p).canonicalPath } }.toSet()
            dir.listFiles()?.forEach { file ->
                if (file.isFile && file.canonicalPath !in referenced) {
                    runCatching { file.delete() }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun insert(entry: HistoryEntry) {
        insertBatch(listOf(entry))
    }

    private fun insertBatch(newEntries: List<HistoryEntry>) {
        if (newEntries.isEmpty()) return
        synchronized(lock) {
            val combined = ArrayList<HistoryEntry>(_entries.value.size + newEntries.size)
            combined.addAll(newEntries)
            combined.addAll(_entries.value)

            var sysCount = 0
            var totalTextBytes = 0L
            var totalImageBytes = 0L
            val protectedCount = newEntries.size
            val trimmed = ArrayList<HistoryEntry>(MAX_ENTRIES)
            val evicted = ArrayList<HistoryEntry>()
            for ((idx, item) in combined.withIndex()) {
                if (trimmed.size >= MAX_ENTRIES) {
                    evicted.add(item)
                    continue
                }
                if (!item.isMediaEntry) {
                    sysCount++
                    if (sysCount > MAX_SYSTEM_EVENTS) {
                        evicted.add(item)
                        continue
                    }
                } else if (item.isTextEntry) {
                    if (idx >= protectedCount && (totalTextBytes + item.byteLen) > MAX_TOTAL_TEXT_BYTES) {
                        evicted.add(item)
                        continue
                    }
                    totalTextBytes += item.byteLen
                } else if (item.isImageEntry) {
                    if (idx >= protectedCount && (totalImageBytes + item.byteLen) > MAX_TOTAL_IMAGE_BYTES) {
                        evicted.add(item)
                        continue
                    }
                    totalImageBytes += item.byteLen
                }
                trimmed.add(item)
            }
            _entries.value = trimmed
            if (evicted.isNotEmpty()) {
                deleteImageFiles(evicted)
            }
            pruneExpiredLocked()
            saveLocked()
        }
    }

    private fun pruneExpiredLocked() {
        val maxAge = _retention.value.maxAgeMs ?: return
        val now = System.currentTimeMillis()
        val current = _entries.value
        val kept = ArrayList<HistoryEntry>(current.size)
        val expired = ArrayList<HistoryEntry>()
        for (item in current) {
            if ((now - item.timestampMs) <= maxAge) {
                kept.add(item)
            } else {
                expired.add(item)
            }
        }
        if (expired.isNotEmpty()) {
            _entries.value = kept
            deleteImageFiles(expired)
            saveLocked()
        }
    }

    private fun loadLocked() {
        val file = storageFile ?: return
        if (!file.exists()) return
        try {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val arr = root.optJSONArray("entries") ?: return
            val list = ArrayList<HistoryEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val kind = runCatching { LogKind.valueOf(obj.optString("kind", "SYSTEM")) }
                    .getOrDefault(LogKind.SYSTEM)
                val textVal = if (obj.isNull("text")) null else obj.optString("text")
                val imgPath = if (obj.isNull("imagePath")) null else obj.optString("imagePath")
                if (!imgPath.isNullOrEmpty() && !File(imgPath).exists()) {
                    continue
                }
                list.add(
                    HistoryEntry(
                        id = obj.optString("id", UUID.randomUUID().toString().take(10)),
                        timestampMs = obj.optLong("timestampMs", System.currentTimeMillis()),
                        kind = kind,
                        summary = obj.optString("summary", ""),
                        text = textVal,
                        byteLen = obj.optInt("byteLen", 0),
                        imageId = if (obj.isNull("imageId")) null else obj.optString("imageId"),
                        imagePath = imgPath,
                        imageWidth = obj.optInt("imageWidth", 0),
                        imageHeight = obj.optInt("imageHeight", 0),
                        mimeType = if (obj.isNull("mimeType")) null else obj.optString("mimeType"),
                    ),
                )
            }
            _entries.value = list.take(MAX_ENTRIES)
        } catch (_: Exception) {
            _entries.value = emptyList()
        }
    }

    private fun saveLocked() {
        val file = storageFile ?: return
        try {
            val toSave = if (_retention.value == RetentionPolicy.ON_CLOSE) {
                emptyList()
            } else {
                _entries.value
            }
            val arr = JSONArray()
            for (item in toSave) {
                val obj = JSONObject()
                    .put("id", item.id)
                    .put("timestampMs", item.timestampMs)
                    .put("kind", item.kind.name)
                    .put("summary", item.summary)
                    .put("byteLen", item.byteLen)
                if (item.text != null) obj.put("text", item.text)
                if (item.imageId != null) obj.put("imageId", item.imageId)
                if (item.imagePath != null) obj.put("imagePath", item.imagePath)
                if (item.imageWidth > 0) obj.put("imageWidth", item.imageWidth)
                if (item.imageHeight > 0) obj.put("imageHeight", item.imageHeight)
                if (item.mimeType != null) obj.put("mimeType", item.mimeType)
                arr.put(obj)
            }
            val root = JSONObject()
                .put("retention", _retention.value.key)
                .put("entries", arr)
            file.writeText(root.toString(), Charsets.UTF_8)
        } catch (_: Exception) {
        }
    }
}
