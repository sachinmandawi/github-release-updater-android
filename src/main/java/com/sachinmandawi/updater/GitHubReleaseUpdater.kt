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
 *   result.onSuccess { info -> if (info.hasUpdate) /* show UI */ }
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
        val htmlUrl: String = ""
    )

    private val apiUrl get() = "https://api.github.com/repos/$owner/$repo/releases/latest"
    private fun tagUrl(version: String) = "https://api.github.com/repos/$owner/$repo/releases/tags/v${version.removePrefix("v").removePrefix("V")}"

    suspend fun checkForUpdate(currentVersion: String): Result<UpdateInfo> = withContext(Dispatchers.IO) {
        try {
            val connection = URL(apiUrl).openConnection() as HttpURLConnection
            connection.requestMethod = "GET"
            connection.setRequestProperty("Accept", "application/vnd.github.v3+json")
            connection.setRequestProperty("User-Agent", userAgent)
            connection.connectTimeout = 10000
            connection.readTimeout = 10000

            val responseCode = connection.responseCode
            if (responseCode == 200) {
                val response = connection.inputStream.bufferedReader().use { it.readText() }
                val json = JSONObject(response)
                val tagName = json.optString("tag_name", "").removePrefix("v")
                val body = json.optString("body", "")
                val htmlUrl = json.optString("html_url", "")

                val assets = json.optJSONArray("assets")
                var apkUrl = ""
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val asset = assets.getJSONObject(i)
                        val name = asset.optString("name", "")
                        if (name.endsWith(".apk")) {
                            apkUrl = asset.optString("browser_download_url", "")
                            break
                        }
                    }
                }

                val hasUpdate = isNewerVersion(tagName, currentVersion)
                Result.success(UpdateInfo(hasUpdate, tagName, apkUrl, body, htmlUrl))
            } else {
                Result.failure(Exception("Server returned HTTP $responseCode"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** Fetch release notes for a specific version tag (e.g. "1.2.3" or "v1.2.3"). */
    suspend fun getReleaseNotes(version: String): Result<UpdateInfo> = withContext(Dispatchers.IO) {
        try {
            val connection = URL(tagUrl(version)).openConnection() as HttpURLConnection
            connection.requestMethod = "GET"
            connection.setRequestProperty("Accept", "application/vnd.github.v3+json")
            connection.setRequestProperty("User-Agent", userAgent)
            connection.connectTimeout = 10000
            connection.readTimeout = 10000
            val code = connection.responseCode
            if (code == 200) {
                val response = connection.inputStream.bufferedReader().use { it.readText() }
                val json = JSONObject(response)
                val tagName = json.optString("tag_name", "").removePrefix("v")
                val body = json.optString("body", "")
                val htmlUrl = json.optString("html_url", "")
                Result.success(UpdateInfo(hasUpdate = false, latestVersion = tagName, downloadUrl = "", releaseNotes = body, htmlUrl = htmlUrl))
            } else {
                Result.failure(Exception("Server returned HTTP $code"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Download APK to cacheDir/updates/update.apk. Reports progress 0f..1f when content-length is known.
     */
    suspend fun downloadApk(
        context: Context,
        downloadUrl: String,
        fileName: String = "update.apk",
        onProgress: (Float) -> Unit = {}
    ): Result<File> = withContext(Dispatchers.IO) {
        var connection: HttpURLConnection? = null
        try {
            val dir = File(context.cacheDir, "updates").apply { mkdirs() }
            val outFile = File(dir, fileName)
            connection = (URL(downloadUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Accept", "application/vnd.android.package-archive")
                setRequestProperty("User-Agent", userAgent)
                connectTimeout = 15000
                readTimeout = 30000
                instanceFollowRedirects = true
            }

            val code = connection.responseCode
            if (code !in 200..299) return@withContext Result.failure(Exception("Server returned HTTP $code"))

            val total = connection.contentLength.toLong()
            var downloaded = 0L
            connection.inputStream.use { input ->
                outFile.outputStream().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        if (!isActive) throw CancellationException("Download cancelled")
                        out.write(buffer, 0, read)
                        downloaded += read
                        if (total > 0L) onProgress(downloaded.toFloat() / total.toFloat())
                    }
                }
            }
            onProgress(1f)
            Result.success(outFile)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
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
        fun isNewerVersion(latest: String, current: String): Boolean {
            if (latest.isEmpty()) return false
            val lParts = latest.removePrefix("v").split(".").mapNotNull { it.toIntOrNull() }
            val cParts = current.removePrefix("v").split(".").mapNotNull { it.toIntOrNull() }
            val maxLen = maxOf(lParts.size, cParts.size)
            for (i in 0 until maxLen) {
                val l = lParts.getOrElse(i) { 0 }
                val c = cParts.getOrElse(i) { 0 }
                if (l > c) return true
                if (l < c) return false
            }
            return false
        }
    }
}
