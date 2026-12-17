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
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) { SubRemoverScreen() }
            }
        }
    }
}

@Composable
fun SubRemoverScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { context.getSharedPreferences("subremover_prefs", Context.MODE_PRIVATE) }
    val processState by VideoProcessService.state.collectAsState()

    var channelName by remember { mutableStateOf(prefs.getString("channel_name", "") ?: "") }
    var showWatermark by remember { mutableStateOf(prefs.getBoolean("show_watermark", true)) }
    var selectedLanguage by remember { mutableStateOf(SubtitleLanguage.ENGLISH) }
    var selectedScanArea by remember { mutableStateOf(ScanArea.BOTTOM_HALF) }
    var seamlessMode by remember { mutableStateOf(true) }
    var pendingVideoUri by remember { mutableStateOf<Uri?>(null) }

    var updateInfo by remember { mutableStateOf<UpdateInfo?>(null) }
    var isUpdating by remember { mutableStateOf(false) }
    var updateProgress by remember { mutableIntStateOf(0) }
    var updateError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) { updateInfo = AppUpdater.checkForUpdate() }

    val videoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) pendingVideoUri = uri
    }
    fun launchFastPicker() { videoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)) }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { launchFastPicker() }

    if (updateInfo != null) {
        val info = updateInfo!!
        AlertDialog(
            onDismissRequest = { if (!isUpdating) updateInfo = null },
            title = { Text("New Update Available (v${info.versionName})") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Naya version aa gaya hai! 1 click me update karein.")
                    if (isUpdating) {
                        LinearProgressIndicator(progress = { updateProgress / 100f }, modifier = Modifier.fillMaxWidth())
                        Text("Downloading... $updateProgress%")
                    }
                    if (updateError != null) Text(updateError!!, color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = {
                Button(
                    enabled = !isUpdating,
                    onClick = {
                        isUpdating = true; updateError = null; updateProgress = 0
                        scope.launch {
                            val err = AppUpdater.downloadAndInstall(context, info.apkUrl) { updateProgress = it }
                            isUpdating = false
                            if (err != null) updateError = err else updateInfo = null
                        }
                    }
                ) { Text(if (isUpdating) "Downloading..." else "Update Now") }
            },
            dismissButton = {
                if (!isUpdating) TextButton(onClick = { updateInfo = null }) { Text("Later") }
            }
        )
    }

    if (pendingVideoUri != null) {
        val activeChannel = if (showWatermark) channelName.trim() else ""
        AlertDialog(
            onDismissRequest = { pendingVideoUri = null },
            title = { Text("Save Confirmation") },
            text = {
                Text(
                    if (activeChannel.isNotEmpty())
                        "Aapka Channel Name add hai:\n\"$activeChannel\"\n\nYe video ke beech me Right se Left chalega."
                    else
                        "Abhi koi Channel Name add/ON nahi hai!\nSirf subtitle remove hoga."
                )
            },
            confirmButton = {
                Button(onClick = {
                    val uri = pendingVideoUri; pendingVideoUri = null
                    if (uri != null) VideoProcessService.startProcessing(context, uri, selectedLanguage, selectedScanArea, seamlessMode, activeChannel)
                }) { Text("Confirm & Save") }
            },
            dismissButton = { TextButton(onClick = { pendingVideoUri = null }) { Text("Change") } }
        )
    }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(text = "SubRemover", fontSize = 26.sp, fontWeight = FontWeight.Bold)
            Text(text = "v${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Channel Name", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                OutlinedTextField(
                    value = channelName,
                    onValueChange = { channelName = it; prefs.edit().putString("channel_name", it).apply() },
                    placeholder = { Text("Apna Channel Name likhein...") },
                    singleLine = true,
                    enabled = !processState.isProcessing,
                    modifier = Modifier.fillMaxWidth()
                )
                FilterChip(
                    selected = showWatermark && channelName.isNotBlank(),
                    onClick = {
                        if (!processState.isProcessing) {
                            showWatermark = !showWatermark
                            prefs.edit().putBoolean("show_watermark", showWatermark).apply()
                        }
                    },
                    label = {
                        Text(if (showWatermark && channelName.isNotBlank()) "Video par Show: ON (Hide karne click karein)" else "Video par Show: OFF (Show karne click karein)")
                    }
                )
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Subtitle Language:", fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = selectedLanguage == SubtitleLanguage.ENGLISH, onClick = { if (!processState.isProcessing) selectedLanguage = SubtitleLanguage.ENGLISH }, label = { Text("English / Hinglish") })
                    FilterChip(selected = selectedLanguage == SubtitleLanguage.HINDI, onClick = { if (!processState.isProcessing) selectedLanguage = SubtitleLanguage.HINDI }, label = { Text("Hindi") })
                }
                Text("Scan Area:", fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = selectedScanArea == ScanArea.BOTTOM_HALF, onClick = { if (!processState.isProcessing) selectedScanArea = ScanArea.BOTTOM_HALF }, label = { Text("Bottom Half (Best)") })
                    FilterChip(selected = selectedScanArea == ScanArea.FULL_SCREEN, onClick = { if (!processState.isProcessing) selectedScanArea = ScanArea.FULL_SCREEN }, label = { Text("Full Screen") })
                }
                Text("Removal Style:", fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = seamlessMode, onClick = { if (!processState.isProcessing) seamlessMode = true }, label = { Text("Seamless Blend") })
                    FilterChip(selected = !seamlessMode, onClick = { if (!processState.isProcessing) seamlessMode = false }, label = { Text("Soft Blur") })
                }
            }
        }

        Button(
            onClick = { val needed = requiredPermissions(context); if (needed.isEmpty()) launchFastPicker() else permissionLauncher.launch(needed) },
            enabled = !processState.isProcessing,
            modifier = Modifier.fillMaxWidth().height(52.dp)
        ) { Text(if (processState.isProcessing) "Background me chal raha hai..." else "Gallery se Video Chunein & Save Karein") }

        if (processState.isProcessing) {
            Button(
                onClick = { VideoProcessService.cancelProcessing(context) },
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                modifier = Modifier.fillMaxWidth().height(46.dp)
            ) { Text("Cancel Processing") }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(processState.stageText, fontWeight = FontWeight.Medium)
                LinearProgressIndicator(progress = { processState.progress / 100f }, modifier = Modifier.fillMaxWidth())
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(if (processState.isProcessing) "Back karne par bhi chalta rahega" else "", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("${processState.progress}%", fontWeight = FontWeight.SemiBold)
                }
            }
        }

        if (processState.statusMessage != null) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer), modifier = Modifier.fillMaxWidth()) {
                Text(text = processState.statusMessage!!, modifier = Modifier.padding(14.dp), fontWeight = FontWeight.Medium)
            }
        }

        TextButton(
            onClick = { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply { data = Uri.fromParts("package", context.packageName, null) }) },
            modifier = Modifier.align(Alignment.CenterHorizontally)
        ) { Text("Background Speed Boost: Battery -> Unrestricted karein") }
    }
}

private fun requiredPermissions(context: Context): Array<String> {
    val perms = mutableListOf<String>()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VIDEO) != PackageManager.PERMISSION_GRANTED) perms.add(Manifest.permission.READ_MEDIA_VIDEO)
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) perms.add(Manifest.permission.POST_NOTIFICATIONS)
    } else {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) perms.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P && ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
    }
    return perms.toTypedArray()
}