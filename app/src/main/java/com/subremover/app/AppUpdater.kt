package com.subremover.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

data class UpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val apkUrl: String
)

object AppUpdater {

    private const val LATEST_RELEASE_API =
        "https://api.github.com/repos/chandukr593-rgb/SubRemover/releases/latest"

    suspend fun checkForUpdate(): UpdateInfo? = withContext(Dispatchers.IO) {
        try {
            val conn = (URL(LATEST_RELEASE_API).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000
                readTimeout = 10000
                useCaches = false
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("Cache-Control", "no-cache")
                setRequestProperty("User-Agent", "SubRemover-Android")
            }
            if (conn.responseCode != 200) {
                conn.disconnect()
                return@withContext null
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()

            val json = JSONObject(body)
            val tag = json.optString("tag_name", "")
            val remoteCode = tag.substringAfterLast(".").toIntOrNull() ?: return@withContext null
            if (remoteCode <= BuildConfig.VERSION_CODE) return@withContext null

            val assets = json.optJSONArray("assets") ?: return@withContext null
            var apkUrl = ""
            for (i in 0 until assets.length()) {
                val asset = assets.getJSONObject(i)
                if (asset.optString("name", "").endsWith(".apk", ignoreCase = true)) {
                    apkUrl = asset.optString("browser_download_url", "")
                    break
                }
            }
            if (apkUrl.isBlank()) return@withContext null

            UpdateInfo(remoteCode, tag.removePrefix("v"), apkUrl)
        } catch (_: Exception) {
            null
        }
    }

    suspend fun downloadAndInstall(
        context: Context,
        apkUrl: String,
        onProgress: (Int) -> Unit
    ): String? = withContext(Dispatchers.IO) {
        if (!context.packageManager.canRequestPackageInstalls()) {
            withContext(Dispatchers.Main) {
                val intent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
            }
            return@withContext "Settings me 'Allow from this source' ON karke wapas Update dabayein."
        }

        try {
            var currentUrl = apkUrl
            var conn: HttpURLConnection
            var redirects = 0
            while (true) {
                conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15000
                    readTimeout = 15000
                    useCaches = false
                    instanceFollowRedirects = false
                    setRequestProperty("User-Agent", "SubRemover-Android")
                }
                val code = conn.responseCode
                if (code in 301..308 && redirects < 5) {
                    val loc = conn.getHeaderField("Location")
                    conn.disconnect()
                    if (loc.isNullOrBlank()) return@withContext "Download link invalid hai."
                    currentUrl = loc
                    redirects++
                } else {
                    break
                }
            }

            if (conn.responseCode != 200) {
                conn.disconnect()
                return@withContext "Download fail hua (HTTP ${conn.responseCode})."
            }

            val totalBytes = conn.contentLength.toLong()
            val outFile = File(context.cacheDir, "SubRemover-update.apk")
            conn.inputStream.use { input ->
                outFile.outputStream().use { output ->
                    val buf = ByteArray(8192)
                    var downloaded = 0L
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                        downloaded += read
                        if (totalBytes > 0) {
                            onProgress(((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100))
                        }
                    }
                }
            }
            conn.disconnect()

            withContext(Dispatchers.Main) {
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
                val installIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(installIntent)
            }
            null
        } catch (e: Exception) {
            e.localizedMessage ?: "Update download error"
        }
    }
}