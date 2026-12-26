package com.subremover.app

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition as Media3Composition
import androidx.media3.transformer.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.*
import java.io.*
import java.util.*

data class QueueVideoItem(
    val id: String, val uri: Uri, val thumb: Bitmap? = null,
    val status: String = "Waiting...", val progress: Int = 0, val isDone: Boolean = false
)

data class HistoryItem(
    val id: String, val thumbPath: String, val durationText: String,
    val status: String, val isSuccess: Boolean
)

class VideoProcessService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var queueJob: Job? = null; private var activeItemJob: Job? = null; private var updateJob: Job? = null
    private var activeItemId: String? = null; private var lastNotifMs = 0L; private var lastNotifPct = -1

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        loadHistory(applicationContext)
        val mgr = getSystemService(NotificationManager::class.java)
        mgr.createNotificationChannel(NotificationChannel(CH_PROG, "Processing Progress", NotificationManager.IMPORTANCE_LOW))
        mgr.createNotificationChannel(NotificationChannel(CH_DONE, "Task Complete Alerts", NotificationManager.IMPORTANCE_HIGH))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL_ALL -> {
                activeItemJob?.cancel(); queueJob?.cancel(); updateJob?.cancel()
                activeItemId = null; _queue.value = emptyList(); _running.value = false
                AppUpdater.setState(UpdateDownloadState()); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
            }
            ACTION_CANCEL_ITEM -> {
                val id = intent.getStringExtra(EXTRA_ID) ?: return START_NOT_STICKY
                _queue.value = _queue.value.filterNot { it.id == id }
                if (activeItemId == id) activeItemJob?.cancel()
                if (_queue.value.none { !it.isDone } && updateJob?.isActive != true) { _running.value = false; stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
            }
            ACTION_UPDATE -> {
                val verCode = intent.getIntExtra(EXTRA_VER_CODE, 0)
                val url = intent.getStringExtra(EXTRA_URL) ?: return START_NOT_STICKY
                if (AppUpdater.isApkReady(applicationContext, verCode)) {
                    val err = AppUpdater.installSavedApk(applicationContext, verCode)
                    AppUpdater.setState(UpdateDownloadState(false, 100, err))
                    if (!_running.value) stopSelf()
                    return START_NOT_STICKY
                }
                if (updateJob?.isActive == true) return START_NOT_STICKY
                val savedPct = AppUpdater.getSavedProgress(applicationContext, verCode)
                AppUpdater.setState(UpdateDownloadState(true, savedPct, null))
                startFg("Update download ho raha hai... ($savedPct%)", savedPct)
                updateJob = scope.launch { runUpdateDownload(verCode, url) }
            }
            ACTION_START -> {
                val cd = intent.clipData
                val uris = if (cd != null) (0 until cd.itemCount).mapNotNull { cd.getItemAt(it).uri } else listOfNotNull(intent.data)
                if (uris.isEmpty()) { if (!_running.value && updateJob?.isActive != true) stopSelf(); return START_NOT_STICKY }
                val lang = runCatching { SubtitleLanguage.valueOf(intent.getStringExtra(EXTRA_LANG) ?: "") }.getOrDefault(SubtitleLanguage.ENGLISH)
                val area = runCatching { ScanArea.valueOf(intent.getStringExtra(EXTRA_AREA) ?: "") }.getOrDefault(ScanArea.BOTTOM_HALF)
                val speed = runCatching { ScanSpeed.valueOf(intent.getStringExtra(EXTRA_SPEED) ?: "") }.getOrDefault(ScanSpeed.DEEP)
                val seamless = intent.getBooleanExtra(EXTRA_SEAMLESS, true)
                val channel = intent.getStringExtra(EXTRA_CHANNEL) ?: ""
                val baseList = _queue.value.filter { !it.isDone }
                val newItems = uris.take((5 - baseList.size).coerceAtLeast(0)).map { QueueVideoItem(UUID.randomUUID().toString(), it) }
                _queue.value = baseList + newItems
                newItems.forEach { item ->
                    scope.launch(Dispatchers.IO) {
                        val bmp = loadThumb(applicationContext, item.uri)
                        withContext(Dispatchers.Main) { updateItem(item.id) { it.copy(thumb = bmp) } }
                    }
                }
                if (queueJob?.isActive != true) {
                    startFg("SubRemover • Queue shuru ho rahi hai...", 0)
                    queueJob = scope.launch { processQueue(lang, area, speed, seamless, channel) }
                }
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun runUpdateDownload(verCode: Int, url: String) {
        val wl = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SubRemover::UpdLock")
        wl.acquire(15 * 60 * 1000L)
        try {
            lastNotifPct = -1
            val err = AppUpdater.downloadAndInstall(applicationContext, verCode, url) { pct ->
                AppUpdater.setState(UpdateDownloadState(true, pct, null))
                updateNotifThrottled("Update download ho raha hai... ($pct%)", pct)
            }
            AppUpdater.setState(UpdateDownloadState(false, if (err == null) 100 else AppUpdater.getSavedProgress(applicationContext, verCode), err))
            if (err == null) showDoneNotif("SubRemover • Update Ready!", "Update download ho gaya — install karne tap karein.")
        } finally { if (wl.isHeld) runCatching { wl.release() }; if (!_running.value) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() } }
    }

    private suspend fun processQueue(lang: SubtitleLanguage, area: ScanArea, speed: ScanSpeed, seamless: Boolean, channel: String) {
        val wl = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SubRemover::WorkLock")
        wl.acquire(60 * 60 * 1000L)
        _running.value = true; var completedCount = 0
        try {
            while (true) {
                val next = _queue.value.firstOrNull { !it.isDone } ?: break
                activeItemId = next.id; lastNotifPct = -1
                val job = scope.launch { processOne(next.id, next.uri, lang, area, speed, seamless, channel) }
                activeItemJob = job; job.join()
                if (_queue.value.any { it.id == next.id && it.isDone }) completedCount++
                activeItemId = null
            }
            if (completedCount > 0) showDoneNotif("SubRemover • Task Complete!", "Aapke $completedCount video(s) complete ho gaye! Gallery me save ho gaya.")
        } finally {
            _running.value = false; activeItemId = null
            if (wl.isHeld) runCatching { wl.release() }
            if (updateJob?.isActive != true) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
        }
    }

    private suspend fun processOne(id: String, uri: Uri, lang: SubtitleLanguage, area: ScanArea, speed: ScanSpeed, seamless: Boolean, channel: String) {
        var tempOut: File? = null
        val (_, durMs) = withContext(Dispatchers.IO) { readMeta(applicationContext, uri) }
        val durStr = formatDur(durMs)
        try {
            val total = _queue.value.size; val idx = (_queue.value.indexOfFirst { it.id == id } + 1).coerceAtLeast(1)
            updateItem(id) { it.copy(status = "1/2 Scanning...", progress = 0) }
            val timeline = SubtitleDetector.detectSubtitles(applicationContext, uri, lang, area, speed) { pct ->
                updateItem(id) { it.copy(status = "1/2 Scanning $pct%", progress = pct) }
                updateNotifThrottled("Video $idx/$total • Scanning $pct%", pct)
            }
            if (timeline.isEmpty() && channel.isBlank()) {
                updateItem(id) { it.copy(status = "Failed (No sub)", progress = 100, isDone = true) }
                recordHistory(id, uri, durStr, "Failed", false); return
            }
            lastNotifPct = -1; updateItem(id) { it.copy(status = "2/2 HD Export 0%", progress = 0) }
            tempOut = File(cacheDir, "subremoved_${System.currentTimeMillis()}.mp4")
            exportHighQuality(applicationContext, uri, tempOut, timeline, seamless, channel, durMs / 1000f) { pct ->
                updateItem(id) { it.copy(status = "2/2 HD Export $pct%", progress = pct) }
                updateNotifThrottled("Video $idx/$total • HD Export $pct%", pct)
            }
            val saved = saveToGallery(applicationContext, tempOut)
            val ok = saved != null
            updateItem(id) { it.copy(status = if (ok) "Complete ✓" else "Failed", progress = 100, isDone = true) }
            recordHistory(id, uri, durStr, if (ok) "Complete ✓" else "Failed", ok)
        } catch (_: CancellationException) {
        } catch (e: Exception) {
            updateItem(id) { it.copy(status = "Failed", progress = 0, isDone = true) }
            recordHistory(id, uri, durStr, "Failed", false)
        } finally { tempOut?.delete() }
    }

    private suspend fun recordHistory(id: String, uri: Uri, durStr: String, status: String, ok: Boolean) {
        val thumbPath = withContext(Dispatchers.IO) {
            val existing = _queue.value.firstOrNull { it.id == id }?.thumb ?: loadThumb(applicationContext, uri)
            if (existing != null) {
                val dir = File(filesDir, "thumbs").apply { mkdirs() }
                val f = File(dir, "$id.jpg")
                FileOutputStream(f).use { existing.compress(Bitmap.CompressFormat.JPEG, 82, it) }
                f.absolutePath
            } else ""
        }
        val item = HistoryItem(id, thumbPath, durStr, status, ok)
        val updated = (listOf(item) + _history.value).take(30)
        _history.value = updated; saveHistoryList(applicationContext, updated)
    }

    private fun updateItem(id: String, transform: (QueueVideoItem) -> QueueVideoItem) { _queue.value = _queue.value.map { if (it.id == id) transform(it) else it } }

    private fun startFg(text: String, progress: Int) {
        val n = buildProgNotif(text, progress)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) startForeground(ID_PROG, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else startForeground(ID_PROG, n)
    }

    private fun updateNotifThrottled(text: String, progress: Int) {
        val now = System.currentTimeMillis()
        if (progress != lastNotifPct && (now - lastNotifMs >= 1000L || progress == 0 || progress == 100)) {
            lastNotifMs = now; lastNotifPct = progress
            getSystemService(NotificationManager::class.java).notify(ID_PROG, buildProgNotif(text, progress))
        }
    }

    private fun buildProgNotif(text: String, progress: Int): Notification {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val openPi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), flags)
        val cancelPi = PendingIntent.getService(this, 1, Intent(this, VideoProcessService::class.java).apply { action = ACTION_CANCEL_ALL }, flags)
        return NotificationCompat.Builder(this, CH_PROG)
            .setSmallIcon(android.R.drawable.ic_media_play).setContentTitle("SubRemover • Background me chal raha hai")
            .setContentText(text).setProgress(100, progress, false).setOngoing(true).setOnlyAlertOnce(true)
            .setContentIntent(openPi).addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel All", cancelPi).build()
    }

    private fun showDoneNotif(title: String, msg: String) {
        val pi = PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(this, CH_DONE).setSmallIcon(android.R.drawable.stat_sys_download_done).setContentTitle(title).setContentText(msg)
            .setStyle(NotificationCompat.BigTextStyle().bigText(msg)).setAutoCancel(true).setPriority(NotificationCompat.PRIORITY_HIGH).setContentIntent(pi).build()
        getSystemService(NotificationManager::class.java).notify(ID_DONE, n)
    }

    override fun onDestroy() { activeItemJob?.cancel(); queueJob?.cancel(); updateJob?.cancel(); scope.cancel(); super.onDestroy() }

    @androidx.annotation.OptIn(UnstableApi::class)
    private suspend fun exportHighQuality(ctx: Context, inputUri: Uri, outFile: File, timeline: List<TimedBoxes>, seamless: Boolean, channel: String, totalSec: Float, onProgress: (Int) -> Unit) = withContext(Dispatchers.Main) {
        val (bitrate, _) = withContext(Dispatchers.IO) { readMeta(ctx, inputUri) }
        val encFactory = DefaultEncoderFactory.Builder(ctx)
            .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate((bitrate * 1.15f).toInt().coerceIn(3_500_000, 16_000_000)).build())
            .setEnableFallback(true).build()
        val item = EditedMediaItem.Builder(MediaItem.fromUri(inputUri))
            .setEffects(Effects(emptyList(), listOf(SubtitleRemovalEffect(timeline, seamless, channel, totalSec)))).build()
        suspendCancellableCoroutine<Unit> { cont ->
            var poll: Job? = null
            val transformer = Transformer.Builder(ctx).setEncoderFactory(encFactory).addListener(object : Transformer.Listener {
                override fun onCompleted(c: Media3Composition, r: ExportResult) { poll?.cancel(); if (cont.isActive) cont.resumeWith(Result.success(Unit)) }
                override fun onError(c: Media3Composition, r: ExportResult, e: ExportException) { poll?.cancel(); if (cont.isActive) cont.resumeWith(Result.failure(e)) }
            }).build()
            transformer.start(item, outFile.absolutePath)
            val ph = ProgressHolder()
            poll = CoroutineScope(Dispatchers.Main).launch {
                while (isActive) { if (transformer.getProgress(ph) == Transformer.PROGRESS_STATE_AVAILABLE) onProgress(ph.progress); delay(400L) }
            }
            cont.invokeOnCancellation { poll?.cancel(); transformer.cancel() }
        }
    }

    private fun loadThumb(ctx: Context, uri: Uri): Bitmap? {
        val r = MediaMetadataRetriever()
        return try { r.setDataSource(ctx, uri); if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) r.getScaledFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 160, 160) else r.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) } catch (_: Exception) { null } finally { runCatching { r.release() } }
    }

    private fun readMeta(ctx: Context, uri: Uri): Pair<Int, Long> {
        val r = MediaMetadataRetriever()
        return try { r.setDataSource(ctx, uri); (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toIntOrNull() ?: 8_000_000) to (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) } catch (_: Exception) { 8_000_000 to 0L } finally { runCatching { r.release() } }
    }

    private fun formatDur(ms: Long): String = "%02d:%02d.%03d".format(Locale.US, ms / 60_000L, (ms % 60_000L) / 1_000L, ms % 1_000L)

    private suspend fun saveToGallery(ctx: Context, src: File): Uri? = withContext(Dispatchers.IO) {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "SubRemoved_${System.currentTimeMillis()}.mp4"); put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) { put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/SubRemover"); put(MediaStore.Video.Media.IS_PENDING, 1) }
        }
        val uri = ctx.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return@withContext null
        try {
            ctx.contentResolver.openOutputStream(uri)?.use { out -> src.inputStream().use { it.copyTo(out) } }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) { values.clear(); values.put(MediaStore.Video.Media.IS_PENDING, 0); ctx.contentResolver.update(uri, values, null, null) }
            uri
        } catch (_: Exception) { null }
    }

    companion object {
        const val ACTION_START = "com.subremover.app.START"; const val ACTION_UPDATE = "com.subremover.app.UPDATE"
        const val ACTION_CANCEL_ALL = "com.subremover.app.CANCEL_ALL"; const val ACTION_CANCEL_ITEM = "com.subremover.app.CANCEL_ITEM"
        const val EXTRA_LANG = "extra_lang"; const val EXTRA_AREA = "extra_area"; const val EXTRA_SPEED = "extra_speed"
        const val EXTRA_SEAMLESS = "extra_seamless"; const val EXTRA_CHANNEL = "extra_channel"; const val EXTRA_ID = "extra_id"
        const val EXTRA_VER_CODE = "extra_ver_code"; const val EXTRA_URL = "extra_url"
        private const val CH_PROG = "subremover_progress"; private const val CH_DONE = "subremover_done"
        private const val ID_PROG = 1001; private const val ID_DONE = 1002
        private val _queue = MutableStateFlow<List<QueueVideoItem>>(emptyList()); val queue: StateFlow<List<QueueVideoItem>> = _queue.asStateFlow()
        private val _running = MutableStateFlow(false); val running: StateFlow<Boolean> = _running.asStateFlow()
        private val _history = MutableStateFlow<List<HistoryItem>>(emptyList()); val history: StateFlow<List<HistoryItem>> = _history.asStateFlow()

        fun startVideos(ctx: Context, uris: List<Uri>, lang: SubtitleLanguage, area: ScanArea, speed: ScanSpeed, seamless: Boolean, channel: String) {
            if (uris.isEmpty()) return
            val clip = ClipData.newRawUri("videos", uris.first()); for (i in 1 until uris.size) clip.addItem(ClipData.Item(uris[i]))
            val intent = Intent(ctx, VideoProcessService::class.java).apply {
                action = ACTION_START; clipData = clip; addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                putExtra(EXTRA_LANG, lang.name); putExtra(EXTRA_AREA, area.name); putExtra(EXTRA_SPEED, speed.name)
                putExtra(EXTRA_SEAMLESS, seamless); putExtra(EXTRA_CHANNEL, channel)
            }
            ContextCompat.startForegroundService(ctx, intent)
        }

        fun startUpdate(ctx: Context, verCode: Int, url: String) {
            ContextCompat.startForegroundService(ctx, Intent(ctx, VideoProcessService::class.java).apply { action = ACTION_UPDATE; putExtra(EXTRA_VER_CODE, verCode); putExtra(EXTRA_URL, url) })
        }

        fun cancelItem(ctx: Context, id: String) { ctx.startService(Intent(ctx, VideoProcessService::class.java).apply { action = ACTION_CANCEL_ITEM; putExtra(EXTRA_ID, id) }) }

        fun loadHistory(ctx: Context) {
            val raw = ctx.getSharedPreferences("subremover_prefs", Context.MODE_PRIVATE).getString("history_json", null) ?: return
            runCatching {
                val arr = JSONArray(raw); val list = mutableListOf<HistoryItem>()
                for (i in 0 until arr.length()) { val o = arr.getJSONObject(i); list.add(HistoryItem(o.getString("id"), o.optString("thumb", ""), o.getString("dur"), o.getString("status"), o.getBoolean("ok"))) }
                _history.value = list
            }
        }

        private fun saveHistoryList(ctx: Context, list: List<HistoryItem>) {
            val arr = JSONArray()
            list.forEach { arr.put(JSONObject().apply { put("id", it.id); put("thumb", it.thumbPath); put("dur", it.durationText); put("status", it.status); put("ok", it.isSuccess) }) }
            ctx.getSharedPreferences("subremover_prefs", Context.MODE_PRIVATE).edit().putString("history_json", arr.toString()).apply()
        }

        private fun dirSize(f: File): Long { if (!f.exists()) return 0L; if (!f.isDirectory) return f.length(); var t = 0L; f.listFiles()?.forEach { t += dirSize(it) }; return t }

        fun getCacheSizeText(ctx: Context): String {
            val total = dirSize(ctx.cacheDir) + dirSize(ctx.codeCacheDir) + dirSize(File(ctx.filesDir, "thumbs"))
            val mb10 = (total * 10L) / (1024L * 1024L)
            return if (mb10 > 0L) "${mb10 / 10}.${mb10 % 10} MB" else "0 MB"
        }

        fun clearDoneAndCache(ctx: Context): String {
            _queue.value = _queue.value.filter { !it.isDone }
            _history.value = emptyList()
            ctx.getSharedPreferences("subremover_prefs", Context.MODE_PRIVATE).edit().remove("history_json").apply()
            var bytes = 0L
            File(ctx.filesDir, "thumbs").let { if (it.exists()) { bytes += dirSize(it); it.deleteRecursively() } }
            ctx.codeCacheDir.listFiles()?.forEach { f -> bytes += dirSize(f); f.deleteRecursively() }
            ctx.cacheDir.listFiles()?.forEach { f ->
                val keepVideo = _running.value && f.name.startsWith("subremoved_")
                val keepUpd = AppUpdater.downloadState.value.isDownloading && f.name.endsWith(".apk.part")
                if (!keepVideo && !keepUpd) { bytes += dirSize(f); f.deleteRecursively() }
            }
            val mb10 = (bytes * 10L) / (1024L * 1024L)
            return if (mb10 > 0L) "Cleared ${mb10 / 10}.${mb10 % 10} MB ✓" else "All Clear ✓"
        }
    }
}