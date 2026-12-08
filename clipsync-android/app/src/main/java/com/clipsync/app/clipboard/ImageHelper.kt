package com.clipsync.app.clipboard

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

data class LoadedImage(
    val bytes: ByteArray,
    val mimeType: String,
    val ext: String,
    val width: Int,
    val height: Int,
)

/**
 * Manages ClipSync's private image storage, FileProvider URIs (for Gboard/Samsung Keyboard
 * clipboard paste & Share sheet), safe downsampled thumbnail decoding, and Gallery export.
 */
object ImageHelper {
    const val MAX_IMAGE_BYTES: Int = 25 * 1024 * 1024 // 25 MB max per image
    const val MAX_HISTORY_IMAGE_BYTES: Long = 250L * 1024L * 1024L // 250 MB max total image cache

    fun imagesDir(context: Context): File {
        return File(context.applicationContext.filesDir, "images").apply {
            if (!exists()) mkdirs()
        }
    }

    fun getContentUri(context: Context, file: File): Uri {
        return FileProvider.getUriForFile(
            context.applicationContext,
            "${context.applicationContext.packageName}.fileprovider",
            file,
        )
    }

    fun extForMime(mimeType: String?): String = when (mimeType?.lowercase()) {
        "image/jpeg", "image/jpg" -> "jpg"
        "image/webp" -> "webp"
        else -> "png"
    }

    fun mimeForExt(ext: String?): String = when (ext?.lowercase()?.trimStart('.')) {
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        else -> "image/png"
    }

    fun saveBytesToInternalFile(
        context: Context,
        bytes: ByteArray,
        ext: String,
        imageId: String? = null,
    ): Pair<String, File> {
        val safeExt = when (ext.lowercase().trimStart('.')) {
            "jpg", "jpeg" -> "jpg"
            "webp" -> "webp"
            else -> "png"
        }
        val id = imageId?.takeIf { it.isNotBlank() && it.all(Char::isLetterOrDigit) }
            ?: UUID.randomUUID().toString().replace("-", "").take(14)
        val file = File(imagesDir(context), "$id.$safeExt")
        file.writeBytes(bytes)
        return id to file
    }

    fun readDimensions(bytes: ByteArray): Pair<Int, Int> {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        return opts.outWidth.coerceAtLeast(0) to opts.outHeight.coerceAtLeast(0)
    }

    /**
     * Decodes a memory-safe downsampled thumbnail from disk so even 25 MB / 50 MP images
     * never trigger OutOfMemoryError in Compose lists.
     */
    fun decodeThumbnail(path: String, reqWidth: Int = 560, reqHeight: Int = 340): Bitmap? {
        val file = File(path)
        if (!file.exists()) return null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            val w = bounds.outWidth
            val h = bounds.outHeight
            if (w <= 0 || h <= 0) return null

            var sampleSize = 1
            while ((w / (sampleSize * 2)) >= reqWidth && (h / (sampleSize * 2)) >= reqHeight) {
                sampleSize *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeFile(path, decodeOpts)
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Reads up to MAX_IMAGE_BYTES from a content:// URI without exhausting RAM.
     * Returns null if unreadable, not an image, or larger than MAX_IMAGE_BYTES.
     */
    fun readImageFromUri(context: Context, uri: Uri): LoadedImage? {
        val cr = context.applicationContext.contentResolver
        val declaredMime = cr.getType(uri)?.lowercase()
        val raw = try {
            cr.openInputStream(uri)?.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    total += read
                    if (total > MAX_IMAGE_BYTES) return null
                    out.write(buf, 0, read)
                }
                out.toByteArray()
            }
        } catch (_: Exception) {
            null
        } ?: return null

        if (raw.isEmpty()) return null
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null

        val mime = when {
            !opts.outMimeType.isNullOrBlank() -> opts.outMimeType.lowercase()
            declaredMime?.startsWith("image/") == true -> declaredMime
            else -> "image/png"
        }
        val normalizedMime = when (mime) {
            "image/jpeg", "image/jpg" -> "image/jpeg"
            "image/webp" -> "image/webp"
            else -> "image/png"
        }
        return LoadedImage(
            bytes = raw,
            mimeType = normalizedMime,
            ext = extForMime(normalizedMime),
            width = opts.outWidth,
            height = opts.outHeight,
        )
    }

    fun saveToGallery(context: Context, file: File, mimeType: String): Boolean {
        if (!file.exists()) return false
        val appCtx = context.applicationContext
        val resolver = appCtx.contentResolver
        val ext = extForMime(mimeType)
        val displayName = "ClipSync_${System.currentTimeMillis()}.$ext"

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                    put(MediaStore.Images.Media.MIME_TYPE, mimeType)
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/ClipSync")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
                resolver.openOutputStream(uri)?.use { out ->
                    file.inputStream().use { input -> input.copyTo(out) }
                } ?: return false
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                true
            } else {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                    put(MediaStore.Images.Media.MIME_TYPE, mimeType)
                }
                val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
                resolver.openOutputStream(uri)?.use { out ->
                    file.inputStream().use { input -> input.copyTo(out) }
                } ?: return false
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    fun shareImage(context: Context, file: File, mimeType: String): Boolean {
        if (!file.exists()) return false
        return try {
            val uri = getContentUri(context, file)
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = mimeType
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(sendIntent, "Compartir imagen").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(chooser)
            true
        } catch (_: Exception) {
            false
        }
    }
}
