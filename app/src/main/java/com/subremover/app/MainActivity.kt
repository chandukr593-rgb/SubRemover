package com.subremover.app

import android.Manifest
import android.content.*
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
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
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val prefs = remember { context.getSharedPreferences("subremover_prefs", Context.MODE_PRIVATE) }
    val pm = remember { context.getSystemService(PowerManager::class.java) }
    val queue by VideoProcessService.queue.collectAsState()
    val isRunning by VideoProcessService.running.collectAsState()
    val history by VideoProcessService.history.collectAsState()
    val dlState by AppUpdater.downloadState.collectAsState()

    var channelName by remember { mutableStateOf(prefs.getString("channel_name", "") ?: "") }
    var showWatermark by remember { mutableStateOf(prefs.getBoolean("show_watermark", true)) }
    var selectedLang by remember { mutableStateOf(SubtitleLanguage.ENGLISH) }
    var selectedArea by remember { mutableStateOf(ScanArea.BOTTOM_HALF) }
    var selectedSpeed by remember { mutableStateOf(ScanSpeed.DEEP) }
    var seamlessMode by remember { mutableStateOf(true) }

    var expandSub by remember { mutableStateOf(false) }
    var expandChannel by remember { mutableStateOf(false) }
    var pendingUris by remember { mutableStateOf<List<Uri>>(emptyList()) }
    var cancelTargetId by remember { mutableStateOf<String?>(null) }
    var cacheText by remember { mutableStateOf(VideoProcessService.getCacheSizeText(context)) }
    var batteryOk by remember { mutableStateOf(pm?.isIgnoringBatteryOptimizations(context.packageName) == true) }

    var updateInfo by remember { mutableStateOf<UpdateInfo?>(null) }
    var isCheckingUpdate by remember { mutableStateOf(false) }
    var installErr by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) { VideoProcessService.loadHistory(context); updateInfo = AppUpdater.checkForUpdate() }
    LaunchedEffect(updateInfo) {
        val info = updateInfo ?: return@LaunchedEffect
        val ready = AppUpdater.isApkReady(context, info.versionCode)
        val savedPct = AppUpdater.getSavedProgress(context, info.versionCode)
        if (!ready && savedPct in 1..99 && !dlState.isDownloading) {
            VideoProcessService.startUpdate(context, info.versionCode, info.apkUrl)
        }
    }
    LaunchedEffect(queue.size, history.size, isRunning, dlState.isDownloading) {
        cacheText = VideoProcessService.getCacheSizeText(context)
        batteryOk = pm?.isIgnoringBatteryOptimizations(context.packageName) == true
        while (isRunning || dlState.isDownloading) { delay(1000L); cacheText = VideoProcessService.getCacheSizeText(context) }
    }

    fun manualCheckUpdate() {
        if (isCheckingUpdate) return
        isCheckingUpdate = true
        scope.launch {
            val res = AppUpdater.checkForUpdate()
            isCheckingUpdate = false
            if (res != null) updateInfo = res
            else Toast.makeText(context, "Latest version v${BuildConfig.VERSION_NAME} installed ✓", Toast.LENGTH_SHORT).show()
        }
    }

    val batteryLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        batteryOk = pm?.isIgnoringBatteryOptimizations(context.packageName) == true
    }

    fun requestUnrestrictedBattery() {
        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
        }
        runCatching { batteryLauncher.launch(direct) }.onFailure {
            runCatching {
                context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", context.packageName, null)
                })
            }
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(5)) { uris -> if (uris.isNotEmpty()) pendingUris = uris }
    fun openPicker() { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)) }
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { openPicker() }

    if (updateInfo != null) {
        val info = updateInfo!!
        val ready = AppUpdater.isApkReady(context, info.versionCode)
        val shownPct = if (ready) 100 else if (dlState.isDownloading) dlState.progress else AppUpdater.getSavedProgress(context, info.versionCode)
        val shownErr = installErr ?: dlState.error
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Update Zaroori Hai (v${info.versionName})") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (ready) "Update 100% download ho chuka hai! Install Now par tap karein." else "Naya update aa gaya hai! Back karne par bhi download chalta rahega.")
                    if (dlState.isDownloading || shownPct > 0) {
                        LinearProgressIndicator(progress = { shownPct / 100f }, modifier = Modifier.fillMaxWidth())
                        Text(if (ready) "Download Complete: 100%" else "Fast Downloading... $shownPct%")
                    }
                    if (shownErr != null) Text(shownErr, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                }
            },
            confirmButton = {
                Button(
                    enabled = !dlState.isDownloading,
                    onClick = {
                        installErr = null
                        if (ready) installErr = AppUpdater.installSavedApk(context, info.versionCode)
                        else VideoProcessService.startUpdate(context, info.versionCode, info.apkUrl)
                    }
                ) { Text(if (ready) "Install Now" else if (dlState.isDownloading) "Downloading $shownPct%" else "Update Now") }
            }
        )
    }

    if (pendingUris.isNotEmpty()) {
        val activeCh = if (showWatermark) channelName.trim() else ""
        AlertDialog(
            onDismissRequest = { pendingUris = emptyList() },
            title = { Text("Save Confirmation (${pendingUris.size} Video)") },
            text = { Text(if (activeCh.isNotEmpty()) "Channel Name add hai:\n\"$activeCh\"\n\n3 sec baad Upar-Left se Neeche-Right kone tak jayega." else "Koi Channel Name ON nahi hai! Sirf subtitle remove hoga.") },
            confirmButton = {
                Button(onClick = {
                    val uris = pendingUris; pendingUris = emptyList()
                    VideoProcessService.startVideos(context, uris, selectedLang, selectedArea, selectedSpeed, seamlessMode, activeCh)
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
                    val id = cancelTargetId!!; cancelTargetId = null; VideoProcessService.cancelItem(context, id)
                }) { Text("Haan, Cancel") }
            },
            dismissButton = { TextButton(onClick = { cancelTargetId = null }) { Text("Nahi") } }
        )
    }

    Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Surface(
                    shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.clip(RoundedCornerShape(50)).clickable {
                        val msg = VideoProcessService.clearDoneAndCache(context)
                        cacheText = VideoProcessService.getCacheSizeText(context)
                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    }
                ) { Text("🗑️ $cacheText", fontSize = 10.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp)) }
                Text("SubRemover", fontSize = 20.sp, fontWeight = FontWeight.Bold)
            }
            Surface(
                shape = RoundedCornerShape(50),
                color = if (updateInfo != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondaryContainer,
                modifier = Modifier.clip(RoundedCornerShape(50)).clickable(enabled = !isCheckingUpdate) { manualCheckUpdate() }
            ) {
                Text(
                    if (isCheckingUpdate) "🔄 Checking..." else if (updateInfo != null) "⬆️ Update Now" else "🔄 Check Update",
                    fontSize = 10.sp, fontWeight = FontWeight.SemiBold,
                    color = if (updateInfo != null) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(modifier = Modifier.fillMaxWidth().clickable { expandSub = !expandSub }, horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column {
                        Text("Subtitle Language", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        Text("${if (selectedLang == SubtitleLanguage.ENGLISH) "English" else "Hindi"} • ${if (selectedArea == ScanArea.BOTTOM_HALF) "Bottom" else "Full"} • ${if (selectedSpeed == ScanSpeed.DEEP) "Deep (0 Miss)" else "Fast"} • ${if (seamlessMode) "Seamless" else "Blur"}", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    FilledTonalIconButton(onClick = { expandSub = !expandSub }, modifier = Modifier.size(34.dp)) { Text(if (expandSub) "▲" else "⚙️", fontSize = 14.sp) }
                }
                if (expandSub) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(selected = selectedLang == SubtitleLanguage.ENGLISH, onClick = { if (!isRunning) selectedLang = SubtitleLanguage.ENGLISH }, label = { Text("English", fontSize = 12.sp) })
                        FilterChip(selected = selectedLang == SubtitleLanguage.HINDI, onClick = { if (!isRunning) selectedLang = SubtitleLanguage.HINDI }, label = { Text("Hindi", fontSize = 12.sp) })
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(selected = selectedArea == ScanArea.BOTTOM_HALF, onClick = { if (!isRunning) selectedArea = ScanArea.BOTTOM_HALF }, label = { Text("Bottom", fontSize = 12.sp) })
                        FilterChip(selected = selectedArea == ScanArea.FULL_SCREEN, onClick = { if (!isRunning) selectedArea = ScanArea.FULL_SCREEN }, label = { Text("Full Screen", fontSize = 12.sp) })
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(selected = selectedSpeed == ScanSpeed.DEEP, onClick = { if (!isRunning) selectedSpeed = ScanSpeed.DEEP }, label = { Text("Deep (0 Miss)", fontSize = 12.sp) })
                        FilterChip(selected = selectedSpeed == ScanSpeed.FAST, onClick = { if (!isRunning) selectedSpeed = ScanSpeed.FAST }, label = { Text("Fast Scan", fontSize = 12.sp) })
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
                        Text(if (showWatermark && channelName.isNotBlank()) "${channelName.trim()} (ON)" else "OFF (Click to set)", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    FilledTonalIconButton(onClick = { expandChannel = !expandChannel }, modifier = Modifier.size(34.dp)) { Text(if (expandChannel) "▲" else "✏️", fontSize = 14.sp) }
                }
                if (expandChannel) {
                    OutlinedTextField(value = channelName, onValueChange = { channelName = it }, placeholder = { Text("Channel Name likhein...", fontSize = 13.sp) }, singleLine = true, enabled = !isRunning, modifier = Modifier.fillMaxWidth())
                    FilterChip(selected = showWatermark && channelName.isNotBlank(), onClick = { if (!isRunning) showWatermark = !showWatermark }, label = { Text(if (showWatermark && channelName.isNotBlank()) "Show on Video: ON (Tap to Hide)" else "Show on Video: OFF (Tap to Show)", fontSize = 12.sp) })
                    Button(onClick = { prefs.edit().putString("channel_name", channelName).putBoolean("show_watermark", showWatermark).apply(); expandChannel = false }, modifier = Modifier.fillMaxWidth()) { Text("Save") }
                }
            }
        }

        val activeCount = queue.count { !it.isDone }
        Button(onClick = { val needed = requiredPermissions(context); if (needed.isEmpty()) openPicker() else permLauncher.launch(needed) }, enabled = activeCount < 5 && updateInfo == null, modifier = Modifier.fillMaxWidth().height(48.dp)) {
            Text(if (updateInfo != null) "Pehle App Update Karein" else if (activeCount == 0) "5 Videos tak Chunein (Gallery)" else "Aur Videos Add Karein (${5 - activeCount} bache)")
        }

        queue.forEach { item ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(modifier = Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(modifier = Modifier.size(52.dp).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
                        if (item.thumb != null) Image(bitmap = item.thumb.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) else Text("🎬", fontSize = 20.sp)
                    }
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(item.status, fontSize = 13.sp, fontWeight = FontWeight.Medium); Text("${item.progress}%", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                        LinearProgressIndicator(progress = { item.progress / 100f }, modifier = Modifier.fillMaxWidth())
                    }
                    if (!item.isDone) IconButton(onClick = { cancelTargetId = item.id }, modifier = Modifier.size(34.dp)) { Text("✕", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.error) }
                }
            }
        }

        if (history.isNotEmpty()) {
            Text("History (${history.size})", fontWeight = FontWeight.Bold, fontSize = 14.sp, modifier = Modifier.padding(top = 4.dp))
            history.forEach { h ->
                val bmp = remember(h.thumbPath) { if (h.thumbPath.isNotEmpty()) BitmapFactory.decodeFile(h.thumbPath) else null }
                val cleanDur = if (h.durationText.length == 12 && h.durationText.startsWith("00:")) h.durationText.drop(3) else h.durationText
                Card(modifier = Modifier.fillMaxWidth()) {
                    Row(modifier = Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(modifier = Modifier.size(46.dp).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
                            if (bmp != null) Image(bitmap = bmp.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) else Text("🎬", fontSize = 18.sp)
                        }
                        Text(h.status, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = if (h.isSuccess) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable {
                                clipboard.setText(AnnotatedString(cleanDur))
                                Toast.makeText(context, "Copied: $cleanDur", Toast.LENGTH_SHORT).show()
                            }
                        ) {
                            Text("📋 $cleanDur", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp))
                        }
                    }
                }
            }
        }

        TextButton(
            onClick = { requestUnrestrictedBattery() },
            modifier = Modifier.align(Alignment.CenterHorizontally)
        ) {
            Text(
                if (batteryOk) "v${BuildConfig.VERSION_NAME} • Background Boost ON ✓"
                else "⚡ Tap: Background Speed Boost ON karein",
                fontSize = 12.sp,
                color = if (batteryOk) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
            )
        }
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