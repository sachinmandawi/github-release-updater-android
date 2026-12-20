package com.sachinmandawi.updater

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Lightweight GitHub Releases update checker + APK downloader/installer.
 *
 * Usage:
 *   val updater = GitHubReleaseUpdater(owner = "sachinmandawi", repo = "CleanBar")
 *   val result = updater.checkForUpdate(currentVersion = BuildConfig.VERSION_NAME)
 *   result.onSuccess { info -> if (info.hasUpdate) /* show UpdateAvailableDialog */ }
 */
class GitHubReleaseUpdater(
    private val owner: String,
    private val repo: String,
    private val userAgent: String = "$repo-Android-Updater"
) {
    data class UpdateInfo(
        val hasUpdate: Boolean,
        val latestVersion: String,
        val downloadUrl: String,
        val releaseNotes: String = "",
        val htmlUrl: String = "",
        val apkSizeBytes: Long = -1L
    )

    private val apiUrl get() = "https://api.github.com/repos/$owner/$repo/releases/latest"
    private fun tagUrl(version: String) =
        "https://api.github.com/repos/$owner/$repo/releases/tags/v${stripVersionPrefix(version)}"

    suspend fun checkForUpdate(currentVersion: String): Result<UpdateInfo> = withContext(Dispatchers.IO) {
        var connection: HttpURLConnection? = null
        try {
            connection = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Accept", "application/vnd.github.v3+json")
                setRequestProperty("User-Agent", userAgent)
                connectTimeout = 10000
                readTimeout = 10000
            }

            val responseCode = connection.responseCode
            if (responseCode == 200) {
                val response = connection.inputStream.bufferedReader().use { it.readText() }
                val json = JSONObject(response)
                val tagName = stripVersionPrefix(json.optString("tag_name", ""))
                val body = json.optString("body", "")
                val htmlUrl = json.optString("html_url", "")

                val assets = json.optJSONArray("assets")
                var apkUrl = ""
                var apkSize = -1L
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val asset = assets.getJSONObject(i)
                        val name = asset.optString("name", "")
                        if (name.endsWith(".apk", ignoreCase = true)) {
                            apkUrl = asset.optString("browser_download_url", "")
                            apkSize = asset.optLong("size", -1L)
                            break
                        }
                    }
                }

                val hasUpdate = isNewerVersion(tagName, currentVersion)
                Result.success(UpdateInfo(hasUpdate, tagName, apkUrl, body, htmlUrl, apkSize))
            } else {
                Result.failure(Exception("Server returned HTTP $responseCode"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            connection?.disconnect()
        }
    }

    /** Fetch release notes for a specific version tag (e.g. "1.2.3" or "v1.2.3"). */
    suspend fun getReleaseNotes(version: String): Result<UpdateInfo> = withContext(Dispatchers.IO) {
        var connection: HttpURLConnection? = null
        try {
            connection = (URL(tagUrl(version)).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Accept", "application/vnd.github.v3+json")
                setRequestProperty("User-Agent", userAgent)
                connectTimeout = 10000
                readTimeout = 10000
            }
            val code = connection.responseCode
            if (code == 200) {
                val response = connection.inputStream.bufferedReader().use { it.readText() }
                val json = JSONObject(response)
                val tagName = stripVersionPrefix(json.optString("tag_name", ""))
                val body = json.optString("body", "")
                val htmlUrl = json.optString("html_url", "")
                Result.success(
                    UpdateInfo(
                        hasUpdate = false,
                        latestVersion = tagName,
                        downloadUrl = "",
                        releaseNotes = body,
                        htmlUrl = htmlUrl
                    )
                )
            } else {
                Result.failure(Exception("Server returned HTTP $code"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            connection?.disconnect()
        }
    }

    /**
     * Download APK to cacheDir/updates/[fileName]. Reports progress 0f..1f when content-length is known.
     */
    suspend fun downloadApk(
        context: Context,
        downloadUrl: String,
        fileName: String = "update.apk",
        onProgress: (Float) -> Unit = {}
    ): Result<File> = downloadApkWithProgress(
        context = context,
        downloadUrl = downloadUrl,
        fileName = fileName
    ) { downloaded, total ->
        if (total > 0L) {
            onProgress((downloaded.toFloat() / total.toFloat()).coerceIn(0f, 1f))
        }
    }

    /**
     * Download APK to cacheDir/updates/[fileName] and report throttled byte progress on the main thread.
     * Deletes partial files on error or cancellation.
     */
    suspend fun downloadApkWithProgress(
        context: Context,
        downloadUrl: String,
        fileName: String = "update.apk",
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): Result<File> = withContext(Dispatchers.IO) {
        var connection: HttpURLConnection? = null
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val outFile = File(dir, fileName)
        try {
            connection = (URL(downloadUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Accept", "application/vnd.android.package-archive")
                setRequestProperty("User-Agent", userAgent)
                connectTimeout = 15000
                readTimeout = 30000
                instanceFollowRedirects = true
            }

            val code = connection.responseCode
            if (code !in 200..299) {
                return@withContext Result.failure(Exception("Server returned HTTP $code"))
            }

            val total = connection.contentLength.toLong()
            var downloaded = 0L
            var lastReportAt = 0L
            connection.inputStream.use { input ->
                outFile.outputStream().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        if (!isActive) throw CancellationException("Download cancelled")
                        out.write(buffer, 0, read)
                        downloaded += read
                        val now = System.currentTimeMillis()
                        if (now - lastReportAt >= 80L) {
                            lastReportAt = now
                            val currentBytes = downloaded
                            withContext(Dispatchers.Main) {
                                onProgress(currentBytes, total)
                            }
                        }
                    }
                }
            }
            val finalTotal = if (total > 0L) total else downloaded
            withContext(Dispatchers.Main) {
                onProgress(downloaded, finalTotal)
            }
            Result.success(outFile)
        } catch (e: CancellationException) {
            outFile.delete()
            throw e
        } catch (e: Exception) {
            outFile.delete()
            Result.failure(e)
        } finally {
            connection?.disconnect()
        }
    }

    /**
     * Install a downloaded APK via FileProvider + ACTION_VIEW.
     * Manifest needs REQUEST_INSTALL_PACKAGES and a FileProvider exposing cache/updates.
     */
    fun installApk(context: Context, apkFile: File, fileProviderAuthority: String): Result<Unit> {
        return try {
            val uri = FileProvider.getUriForFile(context, fileProviderAuthority, apkFile)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            Result.success(Unit)
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    companion object {
        private fun stripVersionPrefix(version: String): String =
            version.trim().removePrefix("v").removePrefix("V")

        fun isNewerVersion(latest: String, current: String): Boolean {
            val cleanLatest = stripVersionPrefix(latest)
            if (cleanLatest.isEmpty()) return false
            val lParts = cleanLatest.split(".").mapNotNull { it.toIntOrNull() }
            val cParts = stripVersionPrefix(current).split(".").mapNotNull { it.toIntOrNull() }
            val maxLen = maxOf(lParts.size, cParts.size)
            for (i in 0 until maxLen) {
                val l = lParts.getOrElse(i) { 0 }
                val c = cParts.getOrElse(i) { 0 }
                if (l > c) return true
                if (l < c) return false
            }
            return false
        }

        /** Converts Markdown GitHub release notes into clean plain text with bullets. */
        fun formatReleaseNotes(raw: String): String {
            if (raw.isBlank()) return ""
            fun clean(s: String): String = s
                .replace(Regex("\\*\\*(.+?)\\*\\*"), "$1")
                .replace(Regex("__(.+?)__"), "$1")
                .replace(Regex("`(.+?)`"), "$1")
                .replace(Regex("\\[(.+?)\\]\\((.+?)\\)"), "$1")
                .trim()

            val lines = raw.replace("\r\n", "\n").trim().lines()
            val out = mutableListOf<String>()
            var firstHeadingDone = false
            for (line in lines) {
                val t = line.trim()
                when {
                    t.isEmpty() -> if (out.isNotEmpty() && out.last().isNotEmpty()) out.add("")
                    t.startsWith("### ") -> out.add("🔹 " + clean(t.removePrefix("### ")))
                    t.startsWith("## ") -> {
                        val title = clean(t.removePrefix("## "))
                        out.add((if (!firstHeadingDone) "✨ " else "🛠 ") + title)
                        firstHeadingDone = true
                    }
                    t.startsWith("# ") -> out.add("🎉 " + clean(t.removePrefix("# ")))
                    t.startsWith("- ") || t.startsWith("* ") -> out.add("• " + clean(t.drop(2).trimStart()))
                    Regex("^\\d+\\.\\s+").containsMatchIn(t) ->
                        out.add("• " + clean(t.replaceFirst(Regex("^\\d+\\.\\s+"), "")))
                    else -> out.add(clean(t))
                }
            }
            return out.joinToString("\n").trim()
        }

        /** Extracts clean single-line bullets from Markdown release notes for [WhatsNewDialog]. */
        fun extractReleaseBullets(raw: String): List<String> {
            if (raw.isBlank()) return emptyList()
            fun clean(s: String): String = s
                .replace(Regex("\\*\\*(.+?)\\*\\*"), "$1")
                .replace(Regex("__(.+?)__"), "$1")
                .replace(Regex("`(.+?)`"), "$1")
                .replace(Regex("\\[(.+?)\\]\\((.+?)\\)"), "$1")
                .replace(Regex("^[✨🛠🔹🎉•*\\-]+\\s*"), "")
                .replace(Regex("^\\d+\\.\\s+"), "")
                .trim()

            val bullets = mutableListOf<String>()
            val fallback = mutableListOf<String>()
            for (line in raw.replace("\r\n", "\n").lines()) {
                val t = line.trim()
                if (t.isEmpty()) continue
                if (t.startsWith("#")) {
                    val heading = clean(t.trimStart('#').trim())
                    if (heading.isNotEmpty()) fallback.add(heading)
                    continue
                }
                val cleaned = clean(t)
                if (cleaned.isNotEmpty()) bullets.add(cleaned)
            }
            return bullets.ifEmpty { fallback }
        }
    }
}
