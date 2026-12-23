package com.subremover.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class UpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val apkUrl: String
)

data class UpdateDownloadState(
    val isDownloading: Boolean = false,
    val progress: Int = 0,
    val error: String? = null
)

object AppUpdater {

    private const val LATEST_RELEASE_API =
        "https://api.github.com/repos/chandukr593-rgb/SubRemover/releases/latest"

    private val _downloadState = MutableStateFlow(UpdateDownloadState())
    val downloadState: StateFlow<UpdateDownloadState> = _downloadState.asStateFlow()

    fun setState(state: UpdateDownloadState) {
        _downloadState.value = state
    }

    fun getSavedProgress(context: Context, versionCode: Int): Int {
        val prefs = context.getSharedPreferences("subremover_prefs", Context.MODE_PRIVATE)
        val total = prefs.getLong("upd_total_$versionCode", 0L)
        if (total <= 0L) return 0
        val partFile = File(context.cacheDir, "SubRemover-v$versionCode.apk.part")
        if (!partFile.exists()) return 0
        return ((partFile.length() * 100L) / total).toInt().coerceIn(0, 99)
    }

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
            if (conn.responseCode != 200) { conn.disconnect(); return@withContext null }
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
        versionCode: Int,
        apkUrl: String,
        onProgress: (Int) -> Unit
    ): String? = withContext(Dispatchers.IO) {
        if (!context.packageManager.canRequestPackageInstalls()) {
            withContext(Dispatchers.Main) {
                context.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
            return@withContext "Settings me 'Allow from this source' ON karke wapas Update dabayein."
        }

        val partFile = File(context.cacheDir, "SubRemover-v$versionCode.apk.part")
        val finalFile = File(context.cacheDir, "SubRemover-update.apk")
        context.cacheDir.listFiles()?.forEach { f ->
            if (f.name.endsWith(".apk.part") && f.name != partFile.name) f.delete()
        }

        try {
            var existing = if (partFile.exists()) partFile.length() else 0L
            var conn: HttpURLConnection? = null
            for (attempt in 0..1) {
                var currentUrl = apkUrl
                var redirects = 0
                while (true) {
                    val c = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 15000
                        readTimeout = 20000
                        useCaches = false
                        instanceFollowRedirects = false
                        setRequestProperty("User-Agent", "SubRemover-Android")
                        if (existing > 0L) setRequestProperty("Range", "bytes=$existing-")
                    }
                    val code = c.responseCode
                    if (code in 301..308 && redirects < 5) {
                        val loc = c.getHeaderField("Location")
                        c.disconnect()
                        if (loc.isNullOrBlank()) return@withContext "Download link invalid hai."
                        currentUrl = loc
                        redirects++
                    } else {
                        conn = c
                        break
                    }
                }
                if (conn?.responseCode == 416) {
                    conn.disconnect()
                    partFile.delete()
                    existing = 0L
                } else {
                    break
                }
            }

            val c = conn ?: return@withContext "Connection failed."
            val code = c.responseCode
            if (code != 200 && code != 206) {
                c.disconnect()
                return@withContext "Download fail hua (HTTP $code)."
            }

            val append = (code == 206 && existing > 0L)
            if (!append) existing = 0L
            val remain = c.contentLengthLong
            val totalBytes = if (remain > 0L) existing + remain else 0L
            if (totalBytes > 0L) {
                context.getSharedPreferences("subremover_prefs", Context.MODE_PRIVATE)
                    .edit().putLong("upd_total_$versionCode", totalBytes).apply()
            }

            var downloaded = existing
            var lastPct = if (totalBytes > 0L) ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100) else 0
            onProgress(lastPct)

            BufferedInputStream(c.inputStream, 65536).use { input ->
                BufferedOutputStream(FileOutputStream(partFile, append), 65536).use { output ->
                    val buf = ByteArray(65536)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                        downloaded += read
                        if (totalBytes > 0L) {
                            val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                }
            }
            c.disconnect()

            if (finalFile.exists()) finalFile.delete()
            if (!partFile.renameTo(finalFile)) partFile.copyTo(finalFile, overwrite = true)

            withContext(Dispatchers.Main) {
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", finalFile)
                context.startActivity(
                    Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, "application/vnd.android.package-archive")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                )
            }
            null
        } catch (e: Exception) {
            e.localizedMessage ?: "Update download ruk gaya, dubara dabayein (resume hoga)."
        }
    }
}