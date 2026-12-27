package com.subremover.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.*
import java.net.HttpURLConnection
import java.net.URL

data class UpdateInfo(val versionCode: Int, val versionName: String, val apkUrl: String)
data class UpdateDownloadState(
    val isDownloading: Boolean = false,
    val progress: Int = 0,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val error: String? = null
)

object AppUpdater {

    private const val LATEST_RELEASE_API = "https://api.github.com/repos/chandukr593-rgb/SubRemover/releases/latest"
    private val _downloadState = MutableStateFlow(UpdateDownloadState())
    val downloadState: StateFlow<UpdateDownloadState> = _downloadState.asStateFlow()

    fun setState(state: UpdateDownloadState) { _downloadState.value = state }

    private fun partFile(ctx: Context, ver: Int) = File(ctx.cacheDir, "SubRemover-v$ver.apk.part")
    private fun finalFile(ctx: Context, ver: Int) = File(ctx.cacheDir, "SubRemover-v$ver.apk")

    fun isApkReady(ctx: Context, ver: Int): Boolean {
        val f = finalFile(ctx, ver)
        return f.exists() && f.length() > 1_000_000L
    }

    fun getSavedProgress(ctx: Context, ver: Int): Int {
        if (isApkReady(ctx, ver)) return 100
        val total = ctx.getSharedPreferences("subremover_prefs", Context.MODE_PRIVATE).getLong("upd_total_$ver", 0L)
        val pf = partFile(ctx, ver)
        if (total <= 0L || !pf.exists()) return 0
        return ((pf.length() * 100L) / total).toInt().coerceIn(0, 99)
    }

    fun installSavedApk(ctx: Context, ver: Int): String? {
        if (!ctx.packageManager.canRequestPackageInstalls()) {
            ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return "Settings me 'Allow from this source' ON karke wapas Install dabayein."
        }
        val f = finalFile(ctx, ver)
        if (!f.exists()) return "APK file nahi mili, dubara download karein."
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", f)
        ctx.startActivity(Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        })
        return null
    }

    suspend fun checkForUpdate(): UpdateInfo? = withContext(Dispatchers.IO) {
        try {
            val conn = (URL(LATEST_RELEASE_API).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000; readTimeout = 10000; useCaches = false
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("Cache-Control", "no-cache")
                setRequestProperty("User-Agent", "SubRemover-Android")
            }
            if (conn.responseCode != 200) { conn.disconnect(); return@withContext null }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            val json = JSONObject(body)
            val tag = json.optString("tag_name", "")
            val clean = tag.removePrefix("v").trim()
            val parts = clean.split(".")
            val remoteCode = when (parts.size) {
                2 -> {
                    val maj = parts[0].toIntOrNull() ?: return@withContext null
                    val min = parts[1].toIntOrNull() ?: return@withContext null
                    maj * 10000 + min
                }
                else -> clean.substringAfterLast(".").toIntOrNull() ?: return@withContext null
            }
            if (remoteCode <= BuildConfig.VERSION_CODE) return@withContext null
            val assets = json.optJSONArray("assets") ?: return@withContext null
            var apkUrl = ""
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                if (a.optString("name", "").endsWith(".apk", ignoreCase = true)) { apkUrl = a.optString("browser_download_url", ""); break }
            }
            if (apkUrl.isBlank()) null else UpdateInfo(remoteCode, clean, apkUrl)
        } catch (_: Exception) { null }
    }

    suspend fun downloadAndInstall(ctx: Context, ver: Int, apkUrl: String, onProgress: (Int) -> Unit): String? = withContext(Dispatchers.IO) {
        if (isApkReady(ctx, ver)) {
            val sz = finalFile(ctx, ver).length()
            _downloadState.value = UpdateDownloadState(false, 100, sz, sz, null)
            onProgress(100)
            return@withContext withContext(Dispatchers.Main) { installSavedApk(ctx, ver) }
        }
        if (!ctx.packageManager.canRequestPackageInstalls()) {
            withContext(Dispatchers.Main) {
                ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            return@withContext "Settings me 'Allow from this source' ON karke wapas Update dabayein."
        }

        val pf = partFile(ctx, ver); val ff = finalFile(ctx, ver)
        ctx.cacheDir.listFiles()?.forEach { f ->
            if ((f.name.endsWith(".apk.part") && f.name != pf.name) || (f.name.startsWith("SubRemover-v") && f.name.endsWith(".apk") && f.name != ff.name)) f.delete()
        }

        try {
            var existing = if (pf.exists()) pf.length() else 0L
            var conn: HttpURLConnection? = null
            for (attempt in 0..1) {
                var cur = apkUrl; var redir = 0
                while (true) {
                    val c = (URL(cur).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 15000; readTimeout = 20000; useCaches = false; instanceFollowRedirects = false
                        setRequestProperty("User-Agent", "SubRemover-Android")
                        if (existing > 0L) setRequestProperty("Range", "bytes=$existing-")
                    }
                    if (c.responseCode in 301..308 && redir < 5) {
                        val loc = c.getHeaderField("Location"); c.disconnect()
                        if (loc.isNullOrBlank()) return@withContext "Download link invalid hai."
                        cur = loc; redir++
                    } else { conn = c; break }
                }
                if (conn?.responseCode == 416) { conn.disconnect(); pf.delete(); existing = 0L } else break
            }

            val c = conn ?: return@withContext "Connection failed."
            val code = c.responseCode
            if (code != 200 && code != 206) { c.disconnect(); return@withContext "Download fail hua (HTTP $code)." }
            val append = (code == 206 && existing > 0L); if (!append) existing = 0L
            val remain = c.contentLengthLong
            val totalBytes = if (remain > 0L) existing + remain else 0L
            if (totalBytes > 0L) ctx.getSharedPreferences("subremover_prefs", Context.MODE_PRIVATE).edit().putLong("upd_total_$ver", totalBytes).apply()

            var downloaded = existing
            var lastPct = if (totalBytes > 0L) ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 99) else 0
            var lastUiBytes = downloaded
            _downloadState.value = UpdateDownloadState(true, lastPct, downloaded, totalBytes, null)
            onProgress(lastPct)

            BufferedInputStream(c.inputStream, 65536).use { inp ->
                BufferedOutputStream(FileOutputStream(pf, append), 65536).use { out ->
                    val buf = ByteArray(65536)
                    while (true) {
                        val read = inp.read(buf); if (read <= 0) break
                        out.write(buf, 0, read); downloaded += read
                        val pct = if (totalBytes > 0L) ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 99) else lastPct
                        if (pct != lastPct || (downloaded - lastUiBytes) >= 200_000L) {
                            lastPct = pct
                            lastUiBytes = downloaded
                            _downloadState.value = UpdateDownloadState(true, pct, downloaded, totalBytes, null)
                            onProgress(pct)
                        }
                    }
                }
            }
            c.disconnect()
            if (ff.exists()) ff.delete()
            if (!pf.renameTo(ff)) pf.copyTo(ff, overwrite = true)
            _downloadState.value = UpdateDownloadState(false, 100, downloaded, if (totalBytes > 0L) totalBytes else downloaded, null)
            onProgress(100)
            withContext(Dispatchers.Main) { installSavedApk(ctx, ver) }
        } catch (e: Exception) {
            val msg = e.localizedMessage ?: "Download ruk gaya, dubara try karein."
            _downloadState.value = _downloadState.value.copy(isDownloading = false, error = msg)
            msg
        }
    }
}