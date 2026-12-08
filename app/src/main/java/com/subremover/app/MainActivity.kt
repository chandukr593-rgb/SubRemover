package com.subremover.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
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
    val processState by VideoProcessService.state.collectAsState()

    var selectedLanguage by remember { mutableStateOf(SubtitleLanguage.ALL) }
    var selectedScanArea by remember { mutableStateOf(ScanArea.FULL_SCREEN) }
    var seamlessMode by remember { mutableStateOf(true) }

    val videoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            VideoProcessService.startProcessing(
                context = context,
                videoUri = uri,
                language = selectedLanguage,
                scanArea = selectedScanArea,
                seamlessMode = seamlessMode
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
            text = "100% Free & Offline • Video ke Saare Words Hide Karein",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Text Language:", fontWeight = FontWeight.SemiBold)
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
                        selected = selectedScanArea == ScanArea.FULL_SCREEN,
                        onClick = { if (!processState.isProcessing) selectedScanArea = ScanArea.FULL_SCREEN },
                        label = { Text("Full Screen (All)") }
                    )
                    FilterChip(
                        selected = selectedScanArea == ScanArea.BOTTOM_HALF,
                        onClick = { if (!processState.isProcessing) selectedScanArea = ScanArea.BOTTOM_HALF },
                        label = { Text("Bottom Half") }
                    )
                }

                Text("Hide Style:", fontWeight = FontWeight.SemiBold)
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
            }
        }

        Button(
            onClick = {
                val needed = requiredPermissions(context)
                if (needed.isEmpty()) launchFastPicker() else permissionLauncher.launch(needed)
            },
            enabled = !processState.isProcessing,
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp)
        ) {
            Text(
                if (processState.isProcessing) "Background me chal raha hai..."
                else "Gallery se Video Chunein"
            )
        }

        if (processState.isProcessing) {
            Button(
                onClick = { VideoProcessService.cancelProcessing(context) },
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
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