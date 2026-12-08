package com.clipsync.app.data

import android.content.Context
import com.clipsync.app.clipboard.ClipboardGuard
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class PinnedItem(
    val id: String,
    val text: String,
    val createdAt: Long,
    val updatedAt: Long,
    val deleted: Boolean = false,
) {
    val byteLen: Int
        get() = text.toByteArray(Charsets.UTF_8).size

    fun formattedTime(): String {
        val fmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        return fmt.format(Date(updatedAt))
    }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("text", if (deleted) "" else text)
        .put("created_at", createdAt)
        .put("updated_at", updatedAt)
        .put("deleted", deleted)
}

/**
 * Persistent bidirectional synced Pinned messages store.
 * Uses SHA-256 text IDs + epoch-ms updatedAt + deletion tombstones so offline pins/unpins
 * merge cleanly between Android and Windows without data loss or resurrection.
 */
object PinnedStore {
    private const val FILE_NAME = "clipsync_pins.json"
    private const val TOMBSTONE_TTL_MS = 90L * 24L * 3600L * 1000L

    private val lock = Any()
    @Volatile
    private var initialized = false
    private var storageFile: File? = null
    private val records = LinkedHashMap<String, PinnedItem>()

    private val _items = MutableStateFlow<List<PinnedItem>>(emptyList())
    val items: StateFlow<List<PinnedItem>> = _items.asStateFlow()

    private val _activeIds = MutableStateFlow<Set<String>>(emptySet())
    val activeIds: StateFlow<Set<String>> = _activeIds.asStateFlow()

    fun idForText(text: String): String = ClipboardGuard.sha256(text).take(16)

    fun init(context: Context) {
        synchronized(lock) {
            if (initialized) return
            storageFile = File(context.applicationContext.filesDir, FILE_NAME)
            loadLocked()
            pruneTombstonesLocked()
            publishLocked()
            initialized = true
        }
    }

    fun toggle(context: Context, text: String): Boolean {
        init(context)
        val pid = idForText(text)
        val nowPinned = synchronized(lock) {
            val existing = records[pid]
            val currentlyPinned = existing != null && !existing.deleted
            val nowMs = System.currentTimeMillis()
            if (currentlyPinned) {
                records[pid] = PinnedItem(
                    id = pid,
                    text = "",
                    createdAt = existing!!.createdAt,
                    updatedAt = maxOf(nowMs, existing.updatedAt + 1),
                    deleted = true,
                )
                saveLocked()
                publishLocked()
                false
            } else {
                val created = existing?.createdAt ?: nowMs
                records[pid] = PinnedItem(
                    id = pid,
                    text = text,
                    createdAt = created,
                    updatedAt = maxOf(nowMs, (existing?.updatedAt ?: 0L) + 1),
                    deleted = false,
                )
                saveLocked()
                publishLocked()
                true
            }
        }
        return nowPinned
    }

    fun unpinById(context: Context, pinId: String): Boolean {
        init(context)
        return synchronized(lock) {
            val existing = records[pinId] ?: return@synchronized false
            if (existing.deleted) return@synchronized false
            val nowMs = System.currentTimeMillis()
            records[pinId] = PinnedItem(
                id = pinId,
                text = "",
                createdAt = existing.createdAt,
                updatedAt = maxOf(nowMs, existing.updatedAt + 1),
                deleted = true,
            )
            saveLocked()
            publishLocked()
            true
        }
    }

    fun hasAnyRecords(context: Context): Boolean {
        init(context)
        return synchronized(lock) { records.isNotEmpty() }
    }

    fun toWireJsonString(context: Context): String {
        init(context)
        val arr = JSONArray()
        synchronized(lock) {
            pruneTombstonesLocked()
            for (item in records.values) {
                arr.put(item.toJson())
            }
        }
        return JSONObject()
            .put("type", "pins_sync")
            .put("items", arr)
            .toString()
    }

    /**
     * Merges incoming pins_sync JSON array from Windows.
     * Returns Pair(localChanged, remoteNeedsUpdate).
     */
    fun mergeRemoteJsonArray(context: Context, arr: JSONArray): Pair<Boolean, Boolean> {
        init(context)
        var localChanged = false
        var remoteNeedsUpdate = false
        val seenRemote = HashSet<String>(arr.length())

        synchronized(lock) {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val pid = obj.optString("id", "").trim()
                if (pid.isEmpty()) continue
                seenRemote.add(pid)

                val deleted = obj.optBoolean("deleted", false)
                val text = obj.optString("text", "")
                if (!deleted && text.isEmpty()) continue
                val updatedAt = obj.optLong("updated_at", 0L)
                val createdAt = obj.optLong("created_at", updatedAt)

                val local = records[pid]
                if (local == null || updatedAt > local.updatedAt) {
                    records[pid] = PinnedItem(
                        id = pid,
                        text = if (deleted) "" else text,
                        createdAt = createdAt,
                        updatedAt = updatedAt,
                        deleted = deleted,
                    )
                    localChanged = true
                } else if (local.updatedAt > updatedAt) {
                    remoteNeedsUpdate = true
                }
            }

            for (pid in records.keys) {
                if (pid !in seenRemote) {
                    remoteNeedsUpdate = true
                    break
                }
            }

            if (localChanged) {
                pruneTombstonesLocked()
                saveLocked()
                publishLocked()
            }
        }

        return Pair(localChanged, remoteNeedsUpdate)
    }

    private fun pruneTombstonesLocked() {
        val cutoff = System.currentTimeMillis() - TOMBSTONE_TTL_MS
        val it = records.entries.iterator()
        while (it.hasNext()) {
            val item = it.next().value
            if (item.deleted && item.updatedAt < cutoff) {
                it.remove()
            }
        }
    }

    private fun publishLocked() {
        val active = records.values
            .filterNot { it.deleted }
            .sortedByDescending { it.updatedAt }
        _items.value = active
        _activeIds.value = active.mapTo(HashSet()) { it.id }
    }

    private fun loadLocked() {
        val file = storageFile ?: return
        if (!file.exists()) return
        try {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val arr = root.optJSONArray("items") ?: return
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val pid = obj.optString("id", "").trim()
                if (pid.isEmpty()) continue
                val deleted = obj.optBoolean("deleted", false)
                val text = obj.optString("text", "")
                if (!deleted && text.isEmpty()) continue
                records[pid] = PinnedItem(
                    id = pid,
                    text = if (deleted) "" else text,
                    createdAt = obj.optLong("created_at", 0L),
                    updatedAt = obj.optLong("updated_at", 0L),
                    deleted = deleted,
                )
            }
        } catch (_: Exception) {
            records.clear()
        }
    }

    private fun saveLocked() {
        val file = storageFile ?: return
        try {
            val arr = JSONArray()
            for (item in records.values) {
                arr.put(item.toJson())
            }
            val root = JSONObject().put("items", arr)
            file.writeText(root.toString(), Charsets.UTF_8)
        } catch (_: Exception) {
        }
    }
}
