package com.subremover.app

import android.app.*
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition as Media3Composition
import androidx.media3.transformer.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.File

data class ProcessState(
    val isProcessing: Boolean = false,
    val stageText: String = "Video select karein (Bilkul Free & Offline)",
    val progress: Int = 0,
    val statusMessage: String? = null
)

class VideoProcessService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var activeJob: Job? = null
    private var lastNotifMs = 0L
    private var lastNotifPct = -1

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val mgr = getSystemService(NotificationManager::class.java)
        mgr.createNotificationChannel(NotificationChannel(CH_PROG, "Processing Progress", NotificationManager.IMPORTANCE_LOW))
        mgr.createNotificationChannel(NotificationChannel(CH_DONE, "Task Complete Alerts", NotificationManager.IMPORTANCE_HIGH))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                if (activeJob?.isActive == true) {
                    activeJob?.cancel()
                } else {
                    _state.value = ProcessState(false, "Cancelled", 0, "Kaam cancel kar diya gaya.")
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
            ACTION_START -> {
                val uri = intent.data ?: run { stopSelf(); return START_NOT_STICKY }
                val lang = runCatching { SubtitleLanguage.valueOf(intent.getStringExtra(EXTRA_LANG) ?: "") }.getOrDefault(SubtitleLanguage.ALL)
                val area = runCatching { ScanArea.valueOf(intent.getStringExtra(EXTRA_AREA) ?: "") }.getOrDefault(ScanArea.BOTTOM_HALF)
                val seamless = intent.getBooleanExtra(EXTRA_SEAMLESS, true)
                val zeroMiss = intent.getBooleanExtra(EXTRA_ZERO_MISS, true)
                val channelName = intent.getStringExtra(EXTRA_CHANNEL_NAME) ?: ""
                val nameDurationSec = intent.getIntExtra(EXTRA_NAME_DURATION, 5)
                val namePos = runCatching { NamePosition.valueOf(intent.getStringExtra(EXTRA_NAME_POSITION) ?: "") }.getOrDefault(NamePosition.AUTO)
                startFg("1/2 Subtitles scan ho rahe hain...", 0)
                activeJob?.cancel()
                activeJob = serviceScope.launch {
                    runPipeline(uri, lang, area, seamless, zeroMiss, channelName, nameDurationSec, namePos)
                }
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun runPipeline(
        uri: Uri,
        lang: SubtitleLanguage,
        area: ScanArea,
        seamless: Boolean,
        zeroMiss: Boolean,
        channelName: String,
        nameDurationSec: Int,
        namePosition: NamePosition
    ) {
        val pm = getSystemService(PowerManager::class.java)
        val wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SubRemover::WorkLock")
        wakeLock.acquire(90 * 60 * 1000L)
        var tempOut: File? = null
        try {
            cacheDir.listFiles()?.filter { it.name.startsWith("subremoved_") }?.forEach { runCatching { it.delete() } }
            lastNotifPct = -1
            _state.value = ProcessState(true, "1/2 Subtitles scan ho rahe hain...", 0, null)
            val timeline = SubtitleDetector.detectSubtitles(applicationContext, uri, lang, area, zeroMiss) { pct ->
                _state.value = _state.value.copy(progress = pct)
                updateNotifThrottled("1/2 Subtitles scan ho rahe hain... ($pct%)", pct)
            }
            if (timeline.isEmpty() && channelName.isBlank()) {
                _state.value = ProcessState(false, "Koi subtitle nahi mila!", 0, "Language ya Full Screen try karein.")
                showDoneNotif("SubRemover • Koi Subtitle Nahi Mila", "Is video me subtitle detect nahi hua.")
                return
            }
            lastNotifPct = -1
            _state.value = ProcessState(true, "2/2 HD Video export ho raha hai...", 0, null)
            updateNotifThrottled("2/2 HD Video ban raha hai... (0%)", 0)
            tempOut = File(cacheDir, "subremoved_${System.currentTimeMillis()}.mp4")
            exportHighQuality(applicationContext, uri, tempOut, timeline, seamless, channelName, nameDurationSec, namePosition) { pct ->
                _state.value = _state.value.copy(progress = pct)
                updateNotifThrottled("2/2 HD Video ban raha hai... ($pct%)", pct)
            }
            val saved = saveToGallery(applicationContext, tempOut)
            _state.value = ProcessState(false, "Complete!", 100, if (saved != null) "Video Gallery me save ho gaya! (Movies/SubRemover)" else "Gallery save me dikkat aayi.")
            showDoneNotif("SubRemover • Task Complete!", "Aapka task complete ho gaya hai. Video Gallery me save ho gaya (Movies/SubRemover).")
        } catch (_: CancellationException) {
            _state.value = ProcessState(false, "Cancelled", 0, "Kaam cancel kar diya gaya.")
        } catch (e: Exception) {
            val msg = e.localizedMessage ?: "Unknown error"
            _state.value = ProcessState(false, "Error aaya", 0, msg)
            showDoneNotif("SubRemover • Error Aaya", msg)
        } finally {
            tempOut?.delete()
            if (wakeLock.isHeld) runCatching { wakeLock.release() }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun startFg(text: String, progress: Int) {
        val n = buildProgNotif(text, progress)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(ID_PROG, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(ID_PROG, n)
        }
    }

    private fun updateNotifThrottled(text: String, progress: Int) {
        val now = System.currentTimeMillis()
        if (progress != lastNotifPct && (now - lastNotifMs >= 500L || progress == 0 || progress == 100)) {
            lastNotifMs = now
            lastNotifPct = progress
            getSystemService(NotificationManager::class.java).notify(ID_PROG, buildProgNotif(text, progress))
        }
    }

    private fun buildProgNotif(text: String, progress: Int): Notification {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val openPi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), flags)
        val cancelPi = PendingIntent.getService(this, 1, Intent(this, VideoProcessService::class.java).apply { action = ACTION_CANCEL }, flags)
        return NotificationCompat.Builder(this, CH_PROG)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("SubRemover • Background me chal raha hai")
            .setContentText(text)
            .setProgress(100, progress, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPi)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelPi)
            .build()
    }

    private fun showDoneNotif(title: String, msg: String) {
        val pi = PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(this, CH_DONE)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title).setContentText(msg)
            .setStyle(NotificationCompat.BigTextStyle().bigText(msg))
            .setAutoCancel(true).setPriority(NotificationCompat.PRIORITY_HIGH).setContentIntent(pi).build()
        getSystemService(NotificationManager::class.java).notify(ID_DONE, n)
    }

    override fun onDestroy() {
        activeJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private suspend fun exportHighQuality(
        ctx: Context,
        inputUri: Uri,
        outFile: File,
        timeline: List<TimedBoxes>,
        seamless: Boolean,
        channelName: String,
        nameDurationSec: Int,
        namePosition: NamePosition,
        onProgress: (Int) -> Unit
    ) = withContext(Dispatchers.Main) {
        val (bitrate, durationSec) = readVideoInfo(ctx, inputUri)
        val reqBitrate = (bitrate * 1.2f).toInt().coerceIn(4_000_000, 18_000_000)
        val encFactory = DefaultEncoderFactory.Builder(ctx)
            .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(reqBitrate).build())
            .setEnableFallback(true).build()
        val effect = SubtitleRemovalEffect(
            timeline = timeline,
            seamlessMode = seamless,
            channelName = channelName,
            nameDurationSec = nameDurationSec,
            namePosition = namePosition,
            videoDurationSec = durationSec
        )
        val item = EditedMediaItem.Builder(MediaItem.fromUri(inputUri))
            .setEffects(Effects(emptyList(), listOf(effect)))
            .build()
        suspendCancellableCoroutine<Unit> { cont ->
            var poll: Job? = null
            val transformer = Transformer.Builder(ctx).setEncoderFactory(encFactory).addListener(object : Transformer.Listener {
                override fun onCompleted(c: Media3Composition, r: ExportResult) { poll?.cancel(); if (cont.isActive) cont.resumeWith(Result.success(Unit)) }
                override fun onError(c: Media3Composition, r: ExportResult, e: ExportException) { poll?.cancel(); if (cont.isActive) cont.resumeWith(Result.failure(e)) }
            }).build()
            transformer.start(item, outFile.absolutePath)
            val ph = ProgressHolder()
            poll = CoroutineScope(Dispatchers.Main).launch {
                while (isActive) { if (transformer.getProgress(ph) == Transformer.PROGRESS_STATE_AVAILABLE) onProgress(ph.progress); delay(250L) }
            }
            cont.invokeOnCancellation { poll?.cancel(); transformer.cancel() }
        }
    }

    private fun readVideoInfo(ctx: Context, uri: Uri): Pair<Int, Float> {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(ctx, uri)
            val br = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toIntOrNull() ?: 8_000_000
            val durMs = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            br to (durMs / 1000f)
        } catch (_: Exception) {
            8_000_000 to 0f
        } finally {
            runCatching { r.release() }
        }
    }

    private suspend fun saveToGallery(ctx: Context, src: File): Uri? = withContext(Dispatchers.IO) {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "SubRemoved_${System.currentTimeMillis()}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) { put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/SubRemover"); put(MediaStore.Video.Media.IS_PENDING, 1) }
        }
        val uri = ctx.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return@withContext null
        try {
            val outStream = ctx.contentResolver.openOutputStream(uri) ?: run {
                ctx.contentResolver.delete(uri, null, null)
                return@withContext null
            }
            outStream.use { out -> src.inputStream().use { it.copyTo(out) } }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) { values.clear(); values.put(MediaStore.Video.Media.IS_PENDING, 0); ctx.contentResolver.update(uri, values, null, null) }
            uri
        } catch (_: Exception) {
            runCatching { ctx.contentResolver.delete(uri, null, null) }
            null
        }
    }

    companion object {
        const val ACTION_START = "com.subremover.app.START"
        const val ACTION_CANCEL = "com.subremover.app.CANCEL"
        const val EXTRA_LANG = "extra_lang"
        const val EXTRA_AREA = "extra_area"
        const val EXTRA_SEAMLESS = "extra_seamless"
        const val EXTRA_ZERO_MISS = "extra_zero_miss"
        const val EXTRA_CHANNEL_NAME = "extra_channel_name"
        const val EXTRA_NAME_DURATION = "extra_name_duration"
        const val EXTRA_NAME_POSITION = "extra_name_position"
        private const val CH_PROG = "subremover_progress"
        private const val CH_DONE = "subremover_done"
        private const val ID_PROG = 1001
        private const val ID_DONE = 1002
        private val _state = MutableStateFlow(ProcessState())
        val state: StateFlow<ProcessState> = _state.asStateFlow()

        fun startProcessing(
            context: Context,
            videoUri: Uri,
            language: SubtitleLanguage,
            scanArea: ScanArea,
            seamlessMode: Boolean,
            zeroMissMode: Boolean,
            channelName: String,
            nameDurationSec: Int,
            namePosition: NamePosition
        ) {
            val intent = Intent(context, VideoProcessService::class.java).apply {
                action = ACTION_START
                data = videoUri
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                putExtra(EXTRA_LANG, language.name)
                putExtra(EXTRA_AREA, scanArea.name)
                putExtra(EXTRA_SEAMLESS, seamlessMode)
                putExtra(EXTRA_ZERO_MISS, zeroMissMode)
                putExtra(EXTRA_CHANNEL_NAME, channelName)
                putExtra(EXTRA_NAME_DURATION, nameDurationSec)
                putExtra(EXTRA_NAME_POSITION, namePosition.name)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun cancelProcessing(context: Context) {
            context.startService(Intent(context, VideoProcessService::class.java).apply { action = ACTION_CANCEL })
        }
    }
}