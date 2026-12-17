package com.subremover.app

import android.Manifest
import android.content.*
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { Surface(modifier = Modifier.fillMaxSize()) { SubRemoverScreen() } } }
    }
}

@Composable
fun SubRemoverScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { context.getSharedPreferences("subremover_prefs", Context.MODE_PRIVATE) }
    val queue by VideoProcessService.queue.collectAsState()
    val isRunning by VideoProcessService.running.collectAsState()

    var channelName by remember { mutableStateOf(prefs.getString("channel_name", "") ?: "") }
    var showWatermark by remember { mutableStateOf(prefs.getBoolean("show_watermark", true)) }
    var wmDurationSec by remember { mutableFloatStateOf(prefs.getFloat("wm_duration_sec", 10f).coerceIn(5f, 25f)) }
    var selectedLang by remember { mutableStateOf(SubtitleLanguage.ENGLISH) }
    var selectedArea by remember { mutableStateOf(ScanArea.BOTTOM_HALF) }
    var seamlessMode by remember { mutableStateOf(true) }

    var expandSub by remember { mutableStateOf(false) }
    var expandChannel by remember { mutableStateOf(false) }
    var pendingUris by remember { mutableStateOf<List<Uri>>(emptyList()) }
    var cancelTargetId by remember { mutableStateOf<String?>(null) }

    var updateInfo by remember { mutableStateOf<UpdateInfo?>(null) }
    var isUpdating by remember { mutableStateOf(false) }
    var updatePct by remember { mutableIntStateOf(0) }
    var updateErr by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) { updateInfo = AppUpdater.checkForUpdate() }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(5)) { uris ->
        if (uris.isNotEmpty()) pendingUris = uris
    }
    fun openPicker() { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)) }
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { openPicker() }

    if (updateInfo != null) {
        val info = updateInfo!!
        AlertDialog(
            onDismissRequest = { if (!isUpdating) updateInfo = null },
            title = { Text("New Update Available (v${info.versionName})") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Naya version aa gaya hai! 1 click me update karein.")
                    if (isUpdating) { LinearProgressIndicator(progress = { updatePct / 100f }, modifier = Modifier.fillMaxWidth()); Text("Downloading... $updatePct%") }
                    if (updateErr != null) Text(updateErr!!, color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = {
                Button(enabled = !isUpdating, onClick = {
                    isUpdating = true; updateErr = null; updatePct = 0
                    scope.launch {
                        val err = AppUpdater.downloadAndInstall(context, info.apkUrl) { updatePct = it }
                        isUpdating = false; if (err != null) updateErr = err else updateInfo = null
                    }
                }) { Text(if (isUpdating) "Downloading..." else "Update Now") }
            },
            dismissButton = { if (!isUpdating) TextButton(onClick = { updateInfo = null }) { Text("Later") } }
        )
    }

    if (pendingUris.isNotEmpty()) {
        val activeCh = if (showWatermark) channelName.trim() else ""
        AlertDialog(
            onDismissRequest = { pendingUris = emptyList() },
            title = { Text("Save Confirmation (${pendingUris.size} Video)") },
            text = {
                Text(if (activeCh.isNotEmpty()) "Channel Name add hai:\n\"$activeCh\"\n\nVideo ke beech me Right se Left (${wmDurationSec.toInt()} sec) chalega."
                else "Koi Channel Name ON nahi hai! Sirf subtitle remove hoga.")
            },
            confirmButton = {
                Button(onClick = {
                    val uris = pendingUris; pendingUris = emptyList()
                    VideoProcessService.startVideos(context, uris, selectedLang, selectedArea, seamlessMode, activeCh, wmDurationSec)
                }) { Text("Confirm & Start") }
            },
            dismissButton = { TextButton(onClick = { pendingUris = emptyList() }) { Text("Change") } }
        )
    }

    if (cancelTargetId != null) {
        AlertDialog(
            onDismissRequest = { cancelTargetId = null },
            title = { Text("Cancel Karein?") },
            text = { Text("Kya aap ye kaam cancel karna chahte hain? Dobara karne ke liye video phir se dalna padega.") },
            confirmButton = {
                Button(colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error), onClick = {
                    val id = cancelTargetId!!; cancelTargetId = null
                    VideoProcessService.cancelItem(context, id)
                }) { Text("Haan, Cancel") }
            },
            dismissButton = { TextButton(onClick = { cancelTargetId = null }) { Text("Nahi") } }
        )
    }

    Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Surface(
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.clip(RoundedCornerShape(50)).clickable {
                        val msg = VideoProcessService.clearDoneAndCache(context)
                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    }
                ) { Text("🗑️ Clear", fontSize = 10.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) }
                Text("SubRemover", fontSize = 22.sp, fontWeight = FontWeight.Bold)
            }
            Text("v${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(modifier = Modifier.fillMaxWidth().clickable { expandSub = !expandSub }, horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column {
                        Text("Subtitle Language", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        Text("${if (selectedLang == SubtitleLanguage.ENGLISH) "English" else "Hindi"} • ${if (selectedArea == ScanArea.BOTTOM_HALF) "Bottom 65%" else "Full Screen"} • ${if (seamlessMode) "Seamless" else "Blur"}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    FilledTonalIconButton(onClick = { expandSub = !expandSub }, modifier = Modifier.size(34.dp)) { Text(if (expandSub) "▲" else "⚙️", fontSize = 14.sp) }
                }
                if (expandSub) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(selected = selectedLang == SubtitleLanguage.ENGLISH, onClick = { if (!isRunning) selectedLang = SubtitleLanguage.ENGLISH }, label = { Text("English", fontSize = 12.sp) })
                        FilterChip(selected = selectedLang == SubtitleLanguage.HINDI, onClick = { if (!isRunning) selectedLang = SubtitleLanguage.HINDI }, label = { Text("Hindi", fontSize = 12.sp) })
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(selected = selectedArea == ScanArea.BOTTOM_HALF, onClick = { if (!isRunning) selectedArea = ScanArea.BOTTOM_HALF }, label = { Text("Bottom 65%", fontSize = 12.sp) })
                        FilterChip(selected = selectedArea == ScanArea.FULL_SCREEN, onClick = { if (!isRunning) selectedArea = ScanArea.FULL_SCREEN }, label = { Text("Full Screen", fontSize = 12.sp) })
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(selected = seamlessMode, onClick = { if (!isRunning) seamlessMode = true }, label = { Text("Seamless", fontSize = 12.sp) })
                        FilterChip(selected = !seamlessMode, onClick = { if (!isRunning) seamlessMode = false }, label = { Text("Soft Blur", fontSize = 12.sp) })
                    }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(modifier = Modifier.fillMaxWidth().clickable { expandChannel = !expandChannel }, horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column {
                        Text("Channel Name", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        Text(if (showWatermark && channelName.isNotBlank()) "${channelName.trim()} (${wmDurationSec.toInt()}s • ON)" else "OFF (Click to set)", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    FilledTonalIconButton(onClick = { expandChannel = !expandChannel }, modifier = Modifier.size(34.dp)) { Text(if (expandChannel) "▲" else "✏️", fontSize = 14.sp) }
                }
                if (expandChannel) {
                    OutlinedTextField(
                        value = channelName,
                        onValueChange = { channelName = it },
                        placeholder = { Text("Channel Name likhein...", fontSize = 13.sp) },
                        singleLine = true, enabled = !isRunning, modifier = Modifier.fillMaxWidth()
                    )
                    FilterChip(
                        selected = showWatermark && channelName.isNotBlank(),
                        onClick = { if (!isRunning) showWatermark = !showWatermark },
                        label = { Text(if (showWatermark && channelName.isNotBlank()) "Show on Video: ON (Tap to Hide)" else "Show on Video: OFF (Tap to Show)", fontSize = 12.sp) }
                    )
                    Text("Right se Left Speed: ${wmDurationSec.toInt()} sec", fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                        listOf(5, 10, 15, 20, 25).forEach { sec ->
                            val selected = wmDurationSec.toInt() == sec
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                                modifier = Modifier.weight(1f).clip(RoundedCornerShape(8.dp)).clickable(enabled = !isRunning) { wmDurationSec = sec.toFloat() }
                            ) {
                                Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(vertical = 8.dp)) {
                                    Text("${sec}s", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                    Button(
                        onClick = {
                            prefs.edit().putString("channel_name", channelName).putBoolean("show_watermark", showWatermark).putFloat("wm_duration_sec", wmDurationSec).apply()
                            expandChannel = false
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Save") }
                }
            }
        }

        val activeCount = queue.count { !it.isDone }
        Button(
            onClick = { val needed = requiredPermissions(context); if (needed.isEmpty()) openPicker() else permLauncher.launch(needed) },
            enabled = activeCount < 5,
            modifier = Modifier.fillMaxWidth().height(48.dp)
        ) { Text(if (activeCount == 0) "5 Videos tak Chunein (Gallery)" else "Aur Videos Add Karein (${5 - activeCount} bache)") }

        queue.forEach { item ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(modifier = Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(modifier = Modifier.size(52.dp).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
                        if (item.thumb != null) Image(bitmap = item.thumb.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                        else Text("🎬", fontSize = 20.sp)
                    }
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(item.status, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                            Text("${item.progress}%", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                        LinearProgressIndicator(progress = { item.progress / 100f }, modifier = Modifier.fillMaxWidth())
                    }
                    if (!item.isDone) {
                        IconButton(onClick = { cancelTargetId = item.id }, modifier = Modifier.size(34.dp)) {
                            Text("✕", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }

        TextButton(
            onClick = { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply { data = Uri.fromParts("package", context.packageName, null) }) },
            modifier = Modifier.align(Alignment.CenterHorizontally)
        ) { Text("Background Speed Boost: Battery -> Unrestricted karein", fontSize = 12.sp) }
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