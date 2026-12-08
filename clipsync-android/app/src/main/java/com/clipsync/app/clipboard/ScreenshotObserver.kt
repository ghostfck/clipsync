package com.clipsync.app.clipboard

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Watches MediaStore for newly captured screenshots inside the Screenshots folder.
 * Strictly ignores older images, non-screenshot photos, pending writes, and duplicate events.
 */
class ScreenshotObserver(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onScreenshotCaptured: (Uri) -> Unit,
) {
    private val appContext = context.applicationContext
    private var registered = false
    private var startedAtSec: Long = 0L
    private var debounceJob: Job? = null
    private val seenIds = LinkedHashSet<Long>()

    private val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            scheduleScan(delayMs = 380L, allowPendingRetry = true)
        }
    }

    fun start() {
        if (registered) return
        if (!hasPermission(appContext)) return
        startedAtSec = System.currentTimeMillis() / 1000L
        try {
            appContext.contentResolver.registerContentObserver(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                true,
                observer,
            )
            registered = true
        } catch (_: Exception) {
            registered = false
        }
    }

    fun stop() {
        debounceJob?.cancel()
        debounceJob = null
        if (!registered) return
        try {
            appContext.contentResolver.unregisterContentObserver(observer)
        } catch (_: Exception) {
        }
        registered = false
    }

    fun isActive(): Boolean = registered

    private fun scheduleScan(delayMs: Long, allowPendingRetry: Boolean) {
        debounceJob?.cancel()
        debounceJob = scope.launch(Dispatchers.IO) {
            delay(delayMs)
            if (!registered || !hasPermission(appContext)) return@launch
            val sawPending = scanLatestScreenshot()
            if (sawPending && allowPendingRetry && registered) {
                delay(700L)
                if (registered && hasPermission(appContext)) {
                    scanLatestScreenshot()
                }
            }
        }
    }

    private fun scanLatestScreenshot(): Boolean {
        val resolver = appContext.contentResolver
        val projection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            arrayOf(
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.DISPLAY_NAME,
                MediaStore.Images.Media.DATE_ADDED,
                MediaStore.Images.Media.DATE_MODIFIED,
                MediaStore.Images.Media.RELATIVE_PATH,
                MediaStore.Images.Media.IS_PENDING,
            )
        } else {
            @Suppress("DEPRECATION")
            arrayOf(
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.DISPLAY_NAME,
                MediaStore.Images.Media.DATE_ADDED,
                MediaStore.Images.Media.DATE_MODIFIED,
                MediaStore.Images.Media.DATA,
            )
        }

        val nowSec = System.currentTimeMillis() / 1000L
        var sawPendingScreenshot = false

        try {
            resolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                null,
                null,
                "${MediaStore.Images.Media.DATE_ADDED} DESC",
            )?.use { cursor ->
                val idCol = cursor.getColumnIndex(MediaStore.Images.Media._ID)
                val nameCol = cursor.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME)
                val addedCol = cursor.getColumnIndex(MediaStore.Images.Media.DATE_ADDED)
                val modCol = cursor.getColumnIndex(MediaStore.Images.Media.DATE_MODIFIED)
                val relCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.Images.Media.RELATIVE_PATH)
                } else {
                    -1
                }
                val pendingCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.Images.Media.IS_PENDING)
                } else {
                    -1
                }
                @Suppress("DEPRECATION")
                val dataCol = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.Images.Media.DATA)
                } else {
                    -1
                }

                var checked = 0
                while (cursor.moveToNext() && checked < 6) {
                    checked++
                    if (idCol < 0) continue
                    val id = cursor.getLong(idCol)
                    val name = if (nameCol >= 0) cursor.getString(nameCol).orEmpty() else ""
                    val added = if (addedCol >= 0) cursor.getLong(addedCol) else 0L
                    val modified = if (modCol >= 0) cursor.getLong(modCol) else 0L
                    val relPath = if (relCol >= 0) cursor.getString(relCol).orEmpty() else ""
                    val dataPath = if (dataCol >= 0) cursor.getString(dataCol).orEmpty() else ""
                    val isPending = if (pendingCol >= 0) cursor.getInt(pendingCol) == 1 else false

                    if (!isScreenshotLocation(relPath, dataPath, name)) continue

                    val effectiveTs = maxOf(added, modified)
                    // Only freshly taken screenshots after observer started
                    if (effectiveTs < (startedAtSec - 2L) || (nowSec - effectiveTs) > 20L) {
                        continue
                    }

                    if (isPending) {
                        sawPendingScreenshot = true
                        continue
                    }

                    val isNew = synchronized(seenIds) {
                        if (seenIds.contains(id)) {
                            false
                        } else {
                            seenIds.add(id)
                            while (seenIds.size > 60) {
                                val first = seenIds.firstOrNull() ?: break
                                seenIds.remove(first)
                            }
                            true
                        }
                    }

                    if (isNew) {
                        val contentUri = ContentUris.withAppendedId(
                            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                            id,
                        )
                        onScreenshotCaptured(contentUri)
                        return false
                    }
                }
            }
        } catch (_: SecurityException) {
            return false
        } catch (_: Exception) {
            return false
        }

        return sawPendingScreenshot
    }

    private fun isScreenshotLocation(relPath: String, dataPath: String, displayName: String): Boolean {
        val rel = relPath.lowercase()
        val data = dataPath.lowercase()
        val name = displayName.lowercase()
        return rel.contains("screenshot") ||
            data.contains("/screenshot") ||
            name.startsWith("screenshot") ||
            name.startsWith("captura")
    }

    companion object {
        fun requiredPermission(): String {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Manifest.permission.READ_MEDIA_IMAGES
            } else {
                Manifest.permission.READ_EXTERNAL_STORAGE
            }
        }

        fun hasPermission(context: Context): Boolean {
            return ContextCompat.checkSelfPermission(
                context.applicationContext,
                requiredPermission(),
            ) == PackageManager.PERMISSION_GRANTED
        }
    }
}
