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
import androidx.compose.foundation.horizontalScroll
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

    val prefs = remember { context.getSharedPreferences("subremover_prefs", Context.MODE_PRIVATE) }
    var selectedLanguage by remember { mutableStateOf(SubtitleLanguage.ALL) }
    var selectedScanArea by remember { mutableStateOf(ScanArea.BOTTOM_HALF) }
    var seamlessMode by remember { mutableStateOf(true) }
    var zeroMissMode by remember { mutableStateOf(true) }

    var channelName by remember { mutableStateOf(prefs.getString("channel_name", "") ?: "") }
    var nameDurationSec by remember { mutableStateOf(prefs.getInt("name_duration_sec", 5)) }
    var namePosition by remember {
        val saved = prefs.getString("name_position", NamePosition.AUTO.name) ?: NamePosition.AUTO.name
        mutableStateOf(runCatching { NamePosition.valueOf(saved) }.getOrDefault(NamePosition.AUTO))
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
                channelName = channelName.trim(),
                nameDurationSec = nameDurationSec,
                namePosition = namePosition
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
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(text = "SubRemover", fontSize = 26.sp, fontWeight = FontWeight.Bold)
        Text(
            text = "100% Free & Offline • Subtitle Remove + Channel Name",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Card(modifier = Modifier.fillMaxWidth(0.92f).align(Alignment.Start)) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Channel Name (3s baad aayega)", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    if (channelName.isNotEmpty()) {
                        TextButton(
                            onClick = {
                                if (!processState.isProcessing) {
                                    channelName = ""
                                    prefs.edit().remove("channel_name").apply()
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            modifier = Modifier.height(28.dp)
                        ) {
                            Text("Delete", fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                        }
                    }
                }

                OutlinedTextField(
                    value = channelName,
                    onValueChange = {
                        if (!processState.isProcessing && it.length <= 40) {
                            channelName = it
                            prefs.edit().putString("channel_name", it).apply()
                        }
                    },
                    enabled = !processState.isProcessing,
                    singleLine = true,
                    placeholder = { Text("Channel naam likhein...", fontSize = 13.sp) },
                    modifier = Modifier.fillMaxWidth()
                )

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("Time:", fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    OutlinedButton(
                        onClick = {
                            if (!processState.isProcessing && nameDurationSec > 1) {
                                nameDurationSec -= 1
                                prefs.edit().putInt("name_duration_sec", nameDurationSec).apply()
                            }
                        },
                        contentPadding = PaddingValues(0.dp),
                        modifier = Modifier.size(30.dp)
                    ) { Text("-") }
                    Text("${nameDurationSec}s", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    OutlinedButton(
                        onClick = {
                            if (!processState.isProcessing && nameDurationSec < 30) {
                                nameDurationSec += 1
                                prefs.edit().putInt("name_duration_sec", nameDurationSec).apply()
                            }
                        },
                        contentPadding = PaddingValues(0.dp),
                        modifier = Modifier.size(30.dp)
                    ) { Text("+") }
                }

                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(
                        NamePosition.AUTO to "Auto (L/U/R/D)",
                        NamePosition.LEFT to "Left",
                        NamePosition.RIGHT to "Right",
                        NamePosition.UP to "Up",
                        NamePosition.DOWN to "Down"
                    ).forEach { (pos, label) ->
                        FilterChip(
                            selected = namePosition == pos,
                            onClick = {
                                if (!processState.isProcessing) {
                                    namePosition = pos
                                    prefs.edit().putString("name_position", pos.name).apply()
                                }
                            },
                            label = { Text(label, fontSize = 12.sp) }
                        )
                    }
                }
            }
        }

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

        Button(
            onClick = {
                val needed = requiredPermissions(context)
                if (needed.isEmpty()) launchFastPicker() else permissionLauncher.launch(needed)
            },
            enabled = !processState.isProcessing,
            modifier = Modifier.fillMaxWidth().height(54.dp)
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