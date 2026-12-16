package com.subremover.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
    val processState by VideoProcessService.state.collectAsState()

    val prefs = remember { context.getSharedPreferences("subremover_prefs", Context.MODE_PRIVATE) }
    var selectedLanguage by remember { mutableStateOf(SubtitleLanguage.ALL) }
    var selectedScanArea by remember { mutableStateOf(ScanArea.BOTTOM_HALF) }
    var seamlessMode by remember { mutableStateOf(true) }
    var zeroMissMode by remember { mutableStateOf(true) }

    var overlayName by remember {
        mutableStateOf(
            if (VideoProcessService.getSavedOverlayFile(context).exists()) {
                prefs.getString("overlay_name", "channel_overlay.mp4")
            } else null
        )
    }
    var useOverlay by remember { mutableStateOf(prefs.getBoolean("use_overlay", true)) }
    var moveFourCorners by remember { mutableStateOf(prefs.getBoolean("move_corners", true)) }
    var savingOverlay by remember { mutableStateOf(false) }

    val overlayPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            savingOverlay = true
            scope.launch(Dispatchers.IO) {
                val name = queryDisplayName(context, uri)
                val dest = VideoProcessService.getSavedOverlayFile(context)
                val tmp = File(context.filesDir, "channel_overlay.tmp")
                val ok = runCatching {
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        tmp.outputStream().use { output -> input.copyTo(output) }
                    } != null
                }.getOrDefault(false)
                if (ok && tmp.length() > 0L) {
                    if (dest.exists()) dest.delete()
                    tmp.renameTo(dest)
                    prefs.edit().putString("overlay_name", name).putBoolean("use_overlay", true).apply()
                    withContext(Dispatchers.Main) {
                        overlayName = name
                        useOverlay = true
                    }
                } else {
                    tmp.delete()
                }
                withContext(Dispatchers.Main) { savingOverlay = false }
            }
        }
    }

    val videoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            VideoProcessService.startProcessing(
                context = context,
                videoUri = uri,
                language = selectedLanguage,
                scanArea = selectedScanArea,
                seamlessMode = seamlessMode,
                zeroMissMode = zeroMissMode,
                useOverlay = useOverlay && overlayName != null,
                moveFourCorners = moveFourCorners
            )
        }
    }

    fun launchFastPicker() {
        videoPicker.launch(
            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        launchFastPicker()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(text = "SubRemover", fontSize = 26.sp, fontWeight = FontWeight.Bold)
        Text(
            text = "100% Free & Offline • Subtitle Remove + Channel Watermark",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Subtitle Language:", fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = selectedLanguage == SubtitleLanguage.ALL,
                        onClick = { if (!processState.isProcessing) selectedLanguage = SubtitleLanguage.ALL },
                        label = { Text("All") }
                    )
                    FilterChip(
                        selected = selectedLanguage == SubtitleLanguage.ENGLISH,
                        onClick = { if (!processState.isProcessing) selectedLanguage = SubtitleLanguage.ENGLISH },
                        label = { Text("English") }
                    )
                    FilterChip(
                        selected = selectedLanguage == SubtitleLanguage.HINDI,
                        onClick = { if (!processState.isProcessing) selectedLanguage = SubtitleLanguage.HINDI },
                        label = { Text("Hindi") }
                    )
                }

                Text("Scan Area:", fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    FilterChip(
                        selected = selectedScanArea == ScanArea.BOTTOM_HALF,
                        onClick = { if (!processState.isProcessing) selectedScanArea = ScanArea.BOTTOM_HALF },
                        label = { Text("Subtitle Zone (Best)") }
                    )
                    FilterChip(
                        selected = selectedScanArea == ScanArea.FULL_SCREEN,
                        onClick = { if (!processState.isProcessing) selectedScanArea = ScanArea.FULL_SCREEN },
                        label = { Text("Full Screen") }
                    )
                }

                Text("Removal Style:", fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    FilterChip(
                        selected = seamlessMode,
                        onClick = { if (!processState.isProcessing) seamlessMode = true },
                        label = { Text("Seamless Blend") }
                    )
                    FilterChip(
                        selected = !seamlessMode,
                        onClick = { if (!processState.isProcessing) seamlessMode = false },
                        label = { Text("Soft Blur") }
                    )
                }

                Text("Zero-Miss Mode (\"I\" jaise 1-letter words):", fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    FilterChip(
                        selected = zeroMissMode,
                        onClick = { if (!processState.isProcessing) zeroMissMode = true },
                        label = { Text("ON (Pakka Hide)") }
                    )
                    FilterChip(
                        selected = !zeroMissMode,
                        onClick = { if (!processState.isProcessing) zeroMissMode = false },
                        label = { Text("Normal") }
                    )
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("YouTube Channel Video (Black Screen):", fontWeight = FontWeight.SemiBold)
                Text(
                    text = if (savingOverlay) "Video app me save ho raha hai..."
                    else if (overlayName != null) "Uploaded: $overlayName"
                    else "Abhi koi black-screen video upload nahi hai",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = {
                            overlayPicker.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
                            )
                        },
                        enabled = !processState.isProcessing && !savingOverlay,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(if (overlayName == null) "Upload Clip" else "Change Clip")
                    }

                    if (overlayName != null) {
                        OutlinedButton(
                            onClick = {
                                VideoProcessService.getSavedOverlayFile(context).delete()
                                prefs.edit().remove("overlay_name").apply()
                                overlayName = null
                            },
                            enabled = !processState.isProcessing && !savingOverlay
                        ) {
                            Text("Delete")
                        }
                    }
                }

                if (overlayName != null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        FilterChip(
                            selected = useOverlay,
                            onClick = {
                                if (!processState.isProcessing) {
                                    useOverlay = !useOverlay
                                    prefs.edit().putBoolean("use_overlay", useOverlay).apply()
                                }
                            },
                            label = { Text(if (useOverlay) "Overlay: ON" else "Overlay: OFF") }
                        )
                        FilterChip(
                            selected = moveFourCorners,
                            onClick = {
                                if (!processState.isProcessing) {
                                    moveFourCorners = !moveFourCorners
                                    prefs.edit().putBoolean("move_corners", moveFourCorners).apply()
                                }
                            },
                            label = { Text(if (moveFourCorners) "4-Corner Move: ON" else "Fixed Position") }
                        )
                    }
                }
            }
        }

        Button(
            onClick = {
                val needed = requiredPermissions(context)
                if (needed.isEmpty()) launchFastPicker() else permissionLauncher.launch(needed)
            },
            enabled = !processState.isProcessing && !savingOverlay,
            modifier = Modifier.fillMaxWidth().height(54.dp)
        ) {
            Text(
                if (processState.isProcessing) "Background me chal raha hai..."
                else "Gallery se Main Video Chunein"
            )
        }

        if (processState.isProcessing) {
            Button(
                onClick = { VideoProcessService.cancelProcessing(context) },
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                modifier = Modifier.fillMaxWidth().height(48.dp)
            ) {
                Text("Cancel Processing")
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(processState.stageText, fontWeight = FontWeight.Medium)
                LinearProgressIndicator(
                    progress = { processState.progress / 100f },
                    modifier = Modifier.fillMaxWidth()
                )
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        text = if (processState.isProcessing) "Back karne par bhi chalta rahega" else "",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text("${processState.progress}%", fontWeight = FontWeight.SemiBold)
                }
            }
        }

        if (processState.statusMessage != null) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = processState.statusMessage!!,
                    modifier = Modifier.padding(16.dp),
                    fontWeight = FontWeight.Medium
                )
            }
        }

        TextButton(
            onClick = {
                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", context.packageName, null)
                }
                context.startActivity(intent)
            },
            modifier = Modifier.align(Alignment.CenterHorizontally)
        ) {
            Text("Background Speed Boost: Battery -> Unrestricted karein")
        }
    }
}

private fun queryDisplayName(context: Context, uri: Uri): String {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) {
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0) return c.getString(idx) ?: "channel_overlay.mp4"
        }
    }
    return "channel_overlay.mp4"
}

private fun requiredPermissions(context: Context): Array<String> {
    val perms = mutableListOf<String>()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VIDEO) != PackageManager.PERMISSION_GRANTED) {
            perms.add(Manifest.permission.READ_MEDIA_VIDEO)
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
    } else {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            perms.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
    }
    return perms.toTypedArray()
}