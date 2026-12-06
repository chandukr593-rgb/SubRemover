package com.subremover.app

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
import java.io.File

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    SubRemoverScreen()
                }
            }
        }
    }
}

@Composable
fun SubRemoverScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var selectedLanguage by remember { mutableStateOf(SubtitleLanguage.ENGLISH) }
    var seamlessMode by remember { mutableStateOf(true) }
    var isProcessing by remember { mutableStateOf(false) }
    var stageText by remember { mutableStateOf("Video select karein (Bilkul Free & Offline)") }
    var progress by remember { mutableIntStateOf(0) }
    var statusMessage by remember { mutableStateOf<String?>(null) }

    fun startPipeline(uri: Uri) {
        if (isProcessing) return
        isProcessing = true
        statusMessage = null
        progress = 0

        scope.launch {
            try {
                stageText = "1/2 Subtitles scan ho rahe hain..."
                val timeline = SubtitleDetector.detectSubtitles(
                    context = context,
                    videoUri = uri,
                    language = selectedLanguage
                ) { pct ->
                    progress = pct
                }

                if (timeline.isEmpty()) {
                    isProcessing = false
                    stageText = "Koi subtitle nahi mila!"
                    statusMessage = "Video ke neeche koi readable subtitle detect nahi hua. Doosri language try karein."
                    return@launch
                }

                stageText = "2/2 HD Quality me video export ho raha hai..."
                progress = 0

                val tempOut = File(context.cacheDir, "subremoved_${System.currentTimeMillis()}.mp4")
                exportVideoHighQuality(
                    context = context,
                    inputUri = uri,
                    outputFile = tempOut,
                    timeline = timeline,
                    seamlessMode = seamlessMode,
                    onProgress = { pct -> progress = pct }
                )

                val savedUri = saveVideoToGallery(context, tempOut)
                tempOut.delete()

                isProcessing = false
                progress = 100
                stageText = "Complete!"
                statusMessage = if (savedUri != null) {
                    "Video Gallery me save ho gaya! (Movies/SubRemover)"
                } else {
                    "Video process hua par Gallery save me dikkat aayi."
                }
            } catch (e: Exception) {
                isProcessing = false
                stageText = "Error aaya"
                statusMessage = e.localizedMessage ?: "Unknown error"
            }
        }
    }

    val videoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            startPipeline(uri)
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        videoPicker.launch("video/*")
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text(
            text = "SubRemover",
            fontSize = 26.sp,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = "Auto Hardcoded Subtitle Remover • 100% Free & Offline",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Subtitle Language:", fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    FilterChip(
                        selected = selectedLanguage == SubtitleLanguage.ENGLISH,
                        onClick = { if (!isProcessing) selectedLanguage = SubtitleLanguage.ENGLISH },
                        label = { Text("English / Hinglish") }
                    )
                    FilterChip(
                        selected = selectedLanguage == SubtitleLanguage.HINDI,
                        onClick = { if (!isProcessing) selectedLanguage = SubtitleLanguage.HINDI },
                        label = { Text("Hindi (Devanagari)") }
                    )
                }

                Spacer(modifier = Modifier.height(4.dp))
                Text("Removal Style:", fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    FilterChip(
                        selected = seamlessMode,
                        onClick = { if (!isProcessing) seamlessMode = true },
                        label = { Text("Seamless Blend (Best)") }
                    )
                    FilterChip(
                        selected = !seamlessMode,
                        onClick = { if (!isProcessing) seamlessMode = false },
                        label = { Text("Soft Blur") }
                    )
                }
            }
        }

        Button(
            onClick = {
                val needed = requiredPermissions(context)
                if (needed.isEmpty()) {
                    videoPicker.launch("video/*")
                } else {
                    permissionLauncher.launch(needed)
                }
            },
            enabled = !isProcessing,
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp)
        ) {
            Text(if (isProcessing) "Processing chal rahi hai..." else "Gallery se Video Chunein")
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stageText, fontWeight = FontWeight.Medium)
                LinearProgressIndicator(
                    progress = { progress / 100f },
                    modifier = Modifier.fillMaxWidth()
                )
                Text("$progress%", modifier = Modifier.align(Alignment.End))
            }
        }

        if (statusMessage != null) {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = statusMessage!!,
                    modifier = Modifier.padding(16.dp),
                    fontWeight = FontWeight.Medium
                )
            }
        }
    }
}

private fun requiredPermissions(context: Context): Array<String> {
    val perms = mutableListOf<String>()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VIDEO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            perms.add(Manifest.permission.READ_MEDIA_VIDEO)
        }
    } else {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            perms.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
    }
    return perms.toTypedArray()
}

@androidx.annotation.OptIn(UnstableApi::class)
private suspend fun exportVideoHighQuality(
    context: Context,
    inputUri: Uri,
    outputFile: File,
    timeline: List<TimedBoxes>,
    seamlessMode: Boolean,
    onProgress: (Int) -> Unit
) = withContext(Dispatchers.Main) {
    val sourceBitrate = readSourceBitrate(context, inputUri)
    val targetBitrate = (sourceBitrate * 1.2f).toInt().coerceIn(5_000_000, 50_000_000)

    val videoEncoderSettings = VideoEncoderSettings.Builder()
        .setBitrate(targetBitrate)
        .build()

    val encoderFactory = DefaultEncoderFactory.Builder(context)
        .setRequestedVideoEncoderSettings(videoEncoderSettings)
        .build()

    val effect = SubtitleRemovalEffect(timeline = timeline, seamlessMode = seamlessMode)
    val editedMediaItem = EditedMediaItem.Builder(MediaItem.fromUri(inputUri))
        .setEffects(Effects(emptyList(), listOf(effect)))
        .build()

    suspendCancellableCoroutine<Unit> { cont ->
        var pollingJob: Job? = null

        val transformer = Transformer.Builder(context)
            .setEncoderFactory(encoderFactory)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Media3Composition, exportResult: ExportResult) {
                    pollingJob?.cancel()
                    if (cont.isActive) cont.resumeWith(Result.success(Unit))
                }

                override fun onError(
                    composition: Media3Composition,
                    exportResult: ExportResult,
                    exportException: ExportException
                ) {
                    pollingJob?.cancel()
                    if (cont.isActive) cont.resumeWith(Result.failure(exportException))
                }
            })
            .build()

        transformer.start(editedMediaItem, outputFile.absolutePath)

        val progressHolder = ProgressHolder()
        pollingJob = CoroutineScope(Dispatchers.Main).launch {
            while (isActive) {
                if (transformer.getProgress(progressHolder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                    onProgress(progressHolder.progress)
                }
                delay(200L)
            }
        }

        cont.invokeOnCancellation {
            pollingJob?.cancel()
            transformer.cancel()
        }
    }
}

private fun readSourceBitrate(context: Context, uri: Uri): Int {
    val retriever = MediaMetadataRetriever()
    return try {
        retriever.setDataSource(context, uri)
        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)
            ?.toIntOrNull() ?: 10_000_000
    } catch (_: Exception) {
        10_000_000
    } finally {
        try {
            retriever.release()
        } catch (_: Exception) {
        }
    }
}

private suspend fun saveVideoToGallery(context: Context, sourceFile: File): Uri? =
    withContext(Dispatchers.IO) {
        val filename = "SubRemoved_${System.currentTimeMillis()}.mp4"
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, filename)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/SubRemover")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }

        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: return@withContext null

        try {
            resolver.openOutputStream(uri)?.use { out ->
                sourceFile.inputStream().use { input ->
                    input.copyTo(out)
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
            uri
        } catch (_: Exception) {
            null
        }
    }