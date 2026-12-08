package com.clipsync.app.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

data class UpdateInfo(
    val tag: String,
    val version: String,
    val assetName: String,
    val downloadUrl: String,
    val checksumsUrl: String?,
    val releaseUrl: String,
    val expectedSha256: String? = null,
)

object AppUpdater {
    const val GITHUB_REPO = "ghostfck/clipsync"
    const val LATEST_RELEASE_URL = "https://api.github.com/repos/$GITHUB_REPO/releases/latest"
    const val ALLOWED_DOWNLOAD_PREFIX = "https://github.com/$GITHUB_REPO/releases/download/"
    const val APK_ASSET_NAME = "ClipSync.apk"
    const val CHECKSUMS_ASSET_NAME = "SHA256SUMS.txt"
    const val CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L

    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    fun currentVersionName(context: Context): String {
        return try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    android.content.pm.PackageManager.PackageInfoFlags.of(0),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            info.versionName ?: "2.0.0"
        } catch (_: Exception) {
            "2.0.0"
        }
    }

    fun parseVersion(raw: String): List<Int> {
        val clean = raw.trim().trimStart('v', 'V').substringBefore('-')
        val nums = Regex("\\d+").findAll(clean).map { it.value.toIntOrNull() ?: 0 }.toMutableList()
        if (nums.isEmpty()) return listOf(0)
        while (nums.size > 1 && nums.last() == 0) {
            nums.removeAt(nums.lastIndex)
        }
        return nums
    }

    fun isNewerVersion(remote: String, current: String): Boolean {
        val r = parseVersion(remote)
        val c = parseVersion(current)
        val maxLen = maxOf(r.size, c.size)
        for (i in 0 until maxLen) {
            val rv = r.getOrElse(i) { 0 }
            val cv = c.getOrElse(i) { 0 }
            if (rv != cv) return rv > cv
        }
        return false
    }

    private fun parseSha256Sums(content: String): Map<String, String> {
        val map = mutableMapOf<String, String>()
        for (rawLine in content.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val parts = line.split(Regex("\\s+"), limit = 2)
            if (parts.size != 2) continue
            val digest = parts[0].trim().lowercase()
            val name = parts[1].trim().trimStart('*').trim().substringAfterLast('/')
            if (digest.length == 64 && digest.all { it in "0123456789abcdef" }) {
                map[name] = digest
            }
        }
        return map
    }

    private fun computeSha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(65536)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                md.update(buf, 0, read)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    suspend fun checkForUpdate(context: Context): UpdateInfo? = withContext(Dispatchers.IO) {
        val current = currentVersionName(context)
        val req = Request.Builder()
            .url(LATEST_RELEASE_URL)
            .header("User-Agent", "ClipSync-Android/$current")
            .header("Accept", "application/vnd.github+json")
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("GitHub respondió HTTP ${resp.code}.")
            }
            val body = resp.body?.string() ?: throw IllegalStateException("Respuesta vacía de GitHub.")
            val json = JSONObject(body)
            val tag = json.optString("tag_name", "").trim()
            if (tag.isEmpty()) return@withContext null
            val version = tag.trimStart('v', 'V')
            if (!isNewerVersion(version, current)) return@withContext null

            val assets = json.optJSONArray("assets") ?: return@withContext null
            var apkUrl = ""
            var sumsUrl: String? = null
            var expectedSha: String? = null
            for (i in 0 until assets.length()) {
                val item = assets.optJSONObject(i) ?: continue
                val name = item.optString("name", "")
                val url = item.optString("browser_download_url", "")
                if (name == APK_ASSET_NAME && url.isNotEmpty()) {
                    apkUrl = url
                    val rawDigest = item.optString("digest", "").trim().lowercase()
                    if (rawDigest.startsWith("sha256:")) {
                        val hex = rawDigest.substringAfter("sha256:").trim()
                        if (hex.length == 64 && hex.all { it in "0123456789abcdef" }) {
                            expectedSha = hex
                        }
                    }
                } else if (name == CHECKSUMS_ASSET_NAME && url.isNotEmpty()) {
                    sumsUrl = url
                }
            }
            if (apkUrl.isEmpty()) return@withContext null

            val releaseNotes = json.optString("body", "")
            if (expectedSha == null && releaseNotes.isNotBlank()) {
                expectedSha = parseSha256Sums(releaseNotes)[APK_ASSET_NAME]
            }

            UpdateInfo(
                tag = tag,
                version = version,
                assetName = APK_ASSET_NAME,
                downloadUrl = apkUrl,
                checksumsUrl = sumsUrl,
                releaseUrl = json.optString("html_url", "https://github.com/$GITHUB_REPO/releases"),
                expectedSha256 = expectedSha,
            )
        }
    }

    suspend fun downloadAndVerifyApk(
        context: Context,
        info: UpdateInfo,
        onProgress: (downloaded: Long, total: Long) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        if (!info.downloadUrl.startsWith(ALLOWED_DOWNLOAD_PREFIX)) {
            throw IllegalStateException("URL de descarga no autorizada.")
        }
        var expected = info.expectedSha256?.trim()?.lowercase()?.takeIf { it.length == 64 }
        val checksumsUrl = info.checksumsUrl
        if (expected == null && (checksumsUrl.isNullOrBlank() || !checksumsUrl.startsWith(ALLOWED_DOWNLOAD_PREFIX))) {
            throw IllegalStateException("El release no incluye firma SHA-256 para verificar integridad.")
        }

        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        // Clean previous APKs
        updatesDir.listFiles()?.forEach { old ->
            if (old.isFile) runCatching { old.delete() }
        }
        val safeTag = info.tag.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val targetFile = File(updatesDir, "ClipSync-$safeTag.apk")
        val partFile = File(updatesDir, "ClipSync-$safeTag.apk.part")

        val req = Request.Builder()
            .url(info.downloadUrl)
            .header("User-Agent", "ClipSync-Android/${currentVersionName(context)}")
            .build()

        try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalStateException("Error descargando APK (HTTP ${resp.code}).")
                }
                val body = resp.body ?: throw IllegalStateException("APK vacío.")
                val total = body.contentLength()
                var downloaded = 0L
                body.byteStream().use { input ->
                    partFile.outputStream().use { output ->
                        val buf = ByteArray(65536)
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            output.write(buf, 0, read)
                            downloaded += read
                            onProgress(downloaded, total)
                        }
                    }
                }
            }

            if (expected == null) {
                val sumReq = Request.Builder()
                    .url(checksumsUrl!!)
                    .header("User-Agent", "ClipSync-Android/${currentVersionName(context)}")
                    .build()
                val sumText = client.newCall(sumReq).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("No se pudo verificar SHA256SUMS.txt (HTTP ${resp.code}).")
                    }
                    resp.body?.string().orEmpty()
                }
                expected = parseSha256Sums(sumText)[info.assetName]
            }
            val finalExpected = expected
                ?: throw IllegalStateException("No se encontró la firma SHA-256 del APK.")
            val actual = computeSha256(partFile)
            if (actual != finalExpected) {
                throw IllegalStateException("El APK descargado está dañado (SHA-256 no coincide).")
            }

            if (targetFile.exists()) targetFile.delete()
            if (!partFile.renameTo(targetFile)) {
                partFile.copyTo(targetFile, overwrite = true)
                partFile.delete()
            }
            targetFile
        } catch (e: Exception) {
            runCatching { partFile.delete() }
            throw e
        }
    }

    fun canRequestPackageInstalls(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun openInstallPermissionSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
    }

    fun launchApkInstaller(context: Context, apkFile: File) {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile,
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}
