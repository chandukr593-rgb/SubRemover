package com.subremover.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition as Media3Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                activeJob?.cancel()
                activeJob = null
                _state.value = ProcessState(
                    isProcessing = false,
                    stageText = "Cancelled",
                    progress = 0,
                    statusMessage = "Kaam cancel kar diya gaya."
                )
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_START -> {
                val videoUri = intent.data
                val langName = intent.getStringExtra(EXTRA_LANGUAGE) ?: SubtitleLanguage.ENGLISH.name
                val areaName = intent.getStringExtra(EXTRA_SCAN_AREA) ?: ScanArea.BOTTOM_HALF.name
                val seamless = intent.getBooleanExtra(EXTRA_SEAMLESS, true)

                val language = runCatching { SubtitleLanguage.valueOf(langName) }
                    .getOrDefault(SubtitleLanguage.ENGLISH)
                val scanArea = runCatching { ScanArea.valueOf(areaName) }
                    .getOrDefault(ScanArea.BOTTOM_HALF)

                if (videoUri == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }

                startInForeground("1/2 Subtitles scan ho rahe hain...", 0)
                activeJob?.cancel()
                activeJob = serviceScope.launch {
                    runPipeline(videoUri, language, scanArea, seamless)
                }
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun runPipeline(
        videoUri: Uri,
        language: SubtitleLanguage,
        scanArea: ScanArea,
        seamlessMode: Boolean
    ) {
        var tempOut: File? = null
        try {
            _state.value = ProcessState(
                isProcessing = true,
                stageText = "1/2 Subtitles scan ho rahe hain...",
                progress = 0,
                statusMessage = null
            )

            val timeline = SubtitleDetector.detectSubtitles(
                context = applicationContext,
                videoUri = videoUri,
                language = language,
                scanArea = scanArea
            ) { pct ->
                _state.value = _state.value.copy(progress = pct)
                updateProgressNotification("1/2 Subtitles scan ho rahe hain... ($pct%)", pct)
            }

            if (timeline.isEmpty()) {
                _state.value = ProcessState(
                    isProcessing = false,
                    stageText = "Koi subtitle nahi mila!",
                    progress = 0,
                    statusMessage = "Video me koi readable subtitle nahi mila. Language ya Full Screen try karein."
                )
                showResultNotification(
                    title = "SubRemover • Koi Subtitle Nahi Mila",
                    message = "Is video me readable subtitle detect nahi hua."
                )
                return
            }

            _state.value = ProcessState(
                isProcessing = true,
                stageText = "2/2 HD Quality me video export ho raha hai...",
                progress = 0,
                statusMessage = null
            )
            updateProgressNotification("2/2 HD Video ban raha hai... (0%)", 0)

            tempOut = File(cacheDir, "subremoved_${System.currentTimeMillis()}.mp4")
            exportVideoHighQuality(
                context = applicationContext,
                inputUri = videoUri,
                outputFile = tempOut,
                timeline = timeline,
                seamlessMode = seamlessMode
            ) { pct ->
                _state.value = _state.value.copy(progress = pct)
                updateProgressNotification("2/2 HD Video ban raha hai... ($pct%)", pct)
            }

            val savedUri = saveVideoToGallery(applicationContext, tempOut)

            _state.value = ProcessState(
                isProcessing = false,
                stageText = "Complete!",
                progress = 100,
                statusMessage = if (savedUri != null) {
                    "Video Gallery me save ho gaya! (Movies/SubRemover)"
                } else {
                    "Video process hua par Gallery save me dikkat aayi."
                }
            )

            showResultNotification(
                title = "SubRemover • Task Complete!",
                message = "Aapka task complete ho gaya hai. Video Gallery me save ho gaya (Movies/SubRemover)."
            )
        } catch (_: CancellationException) {
            _state.value = ProcessState(
                isProcessing = false,
                stageText = "Cancelled",
                progress = 0,
                statusMessage = "Kaam cancel kar diya gaya."
            )
        } catch (e: Exception) {
            val errMsg = e.localizedMessage ?: "Unknown error"
            _state.value = ProcessState(
                isProcessing = false,
                stageText = "Error aaya",
                progress = 0,
                statusMessage = errMsg
            )
            showResultNotification(
                title = "SubRemover • Error Aaya",
                message = errMsg
            )
        } finally {
            tempOut?.delete()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun startInForeground(text: String, progress: Int) {
        val notif = buildProgressNotification(text, progress)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                PROGRESS_NOTIF_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(PROGRESS_NOTIF_ID, notif)
        }
    }

    private fun updateProgressNotification(text
