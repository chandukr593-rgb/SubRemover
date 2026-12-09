package com.subremover.app

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.*
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max
import kotlin.math.min

data class GlBox(val left: Float, val bottom: Float, val right: Float, val top: Float)
data class TimedBoxes(val startMs: Long, val endMs: Long, val boxes: List<GlBox>)
enum class SubtitleLanguage { ALL, ENGLISH, HINDI }
enum class ScanArea { FULL_SCREEN, BOTTOM_HALF }

object SubtitleDetector {

    private const val SAMPLE_STEP_US = 65_000L
    private const val SAMPLE_STEP_MS = 65L
    private const val PRE_ROLL_MS = 140L
    private const val POST_ROLL_MS = 140L
    private const val MAX_GAP_BRIDGE = 4
    const val MAX_BOXES = 20

    suspend fun detectSubtitles(
        context: Context,
        videoUri: Uri,
        language: SubtitleLanguage,
        scanArea: ScanArea,
        onProgress: (Int) -> Unit
    ): List<TimedBoxes> = withContext(Dispatchers.Default) {
        val recognizers = when (language) {
            SubtitleLanguage.ALL -> listOf(
                TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS),
                TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())
            )
            SubtitleLanguage.ENGLISH -> listOf(
                TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            )
            SubtitleLanguage.HINDI -> listOf(
                TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())
            )
        }
        try {
            val fastFrames = runCatching {
                scanFastWithMediaCodec(context, videoUri, recognizers, scanArea, onProgress)
            }.getOrNull()

            val rawFrames = if (!fastFrames.isNullOrEmpty()) {
                fastFrames.toMutableList()
            } else {
                scanFallbackRetriever(context, videoUri, recognizers, scanArea, onProgress).toMutableList()
            }

            if (rawFrames.isEmpty()) return@withContext emptyList()
            rawFrames.sortBy { it.first }
            val baseMs = rawFrames.first().first
            val normalized = rawFrames.map { max(0L, it.first - baseMs) to it.second }
            buildSmoothedTimeline(normalized)
        } finally {
            recognizers.forEach { runCatching { it.close() } }
        }
    }

    private suspend fun scanFastWithMediaCodec(
        context: Context,
        uri: Uri,
        recognizers: List<TextRecognizer>,
        scanArea: ScanArea,
        onProgress: (Int) -> Unit
    ): List<Pair<Long, List<GlBox>>> {
        val extractor = MediaExtractor()
        extractor.setDataSource(context, uri, null)
        var trackIndex = -1
        var format: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i)
            if (f.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                trackIndex = i
                format = f
                break
            }
        }
        if (trackIndex < 0 || format == null) {
            extractor.release()
            return emptyList()
        }
        extractor.selectTrack(trackIndex)

        val mime = format.getString(MediaFormat.KEY_MIME)!!
        val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
            format.getLong(MediaFormat.KEY_DURATION)
        } else {
            readDurationUs(context, uri)
        }
        val rotation = readRotation(context, uri, format)
        val codec = MediaCodec.createDecoderByType(mime)
        val rawFrames = mutableListOf<Pair<Long, List<GlBox>>>()

        try {
            codec.configure(format, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var lastSampleUs = -1L

            while (!outputDone) {
                coroutineContext.ensureActive()
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(5_000L)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!
                        val size = extractor.readSampleData(buf, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 5_000L)
                if (outIdx >= 0) {
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                    val ptsUs = info.presentationTimeUs
                    val shouldScan = info.size > 0 && (lastSampleUs < 0L || ptsUs - lastSampleUs >= SAMPLE_STEP_US)
                    if (shouldScan) {
                        val img = codec.getOutputImage(outIdx)
                        if (img != null) {
                            val uw = if (rotation == 90 || rotation == 270) img.height else img.width
                            val uh = if (rotation == 90 || rotation == 270) img.width else img.height
                            val boxes = detectWithRecognizers(
                                recognizers = recognizers,
                                imageProvider = { InputImage.fromMediaImage(img, rotation) },
                                w = uw,
                                h = uh,
                                scanArea = scanArea
                            )
                            rawFrames.add((ptsUs / 1000L) to boxes)
                            lastSampleUs = ptsUs
                            if (durationUs > 0L) {
                                onProgress(((ptsUs * 100L) / durationUs).toInt().coerceIn(0, 100))
                            }
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                }
            }
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
            extractor.release()
        }
        return rawFrames
    }

    private suspend fun scanFallbackRetriever(
        context: Context,
        uri: Uri,
        recognizers: List<TextRecognizer>,
        scanArea: ScanArea,
        onProgress: (Int) -> Unit
    ): List<Pair<Long, List<GlBox>>> {
        val r = MediaMetadataRetriever()
        val rawFrames = mutableListOf<Pair<Long, List<GlBox>>>()
        try {
            r.setDataSource(context, uri)
            val durMs = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            if (durMs <= 0L) return emptyList()
            var tMs = 0L
            while (tMs <= durMs) {
                coroutineContext.ensureActive()
                val bmp: Bitmap? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    r.getScaledFrameAtTime(tMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST, 960, 960)
                } else {
                    r.getFrameAtTime(tMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST)
                }
                val boxes = if (bmp != null) {
                    detectWithRecognizers(
                        recognizers = recognizers,
                        imageProvider = { InputImage.fromBitmap(bmp, 0) },
                        w = bmp.width,
                        h = bmp.height,
                        scanArea = scanArea
                    ).also { bmp.recycle() }
                } else emptyList()
                rawFrames.add(tMs to boxes)
                onProgress(((tMs * 100L) / durMs).toInt().coerceIn(0, 100))
                tMs += SAMPLE_STEP_MS
            }
        } finally {
            runCatching { r.release() }
        }
        return rawFrames
    }

    private suspend fun detectWithRecognizers(
        recognizers: List<TextRecognizer>,
        imageProvider: () -> InputImage,
        w: Int,
        h: Int,
        scanArea: ScanArea
    ): List<GlBox> {
        if (w <= 0 || h <= 0) return emptyList()
        val allRects = mutableListOf<FloatArray>()
        for (rec in recognizers) {
            val text = runCatching { rec.process(imageProvider()).awaitResult() }.getOrNull() ?: continue
            collectRects(text, w, h, scanArea, allRects)
        }
        val merged = mergeRects(allRects)
        return merged.take(MAX_BOXES).map {
            GlBox(it[0], (1f - it[3]).coerceIn(0f, 1f), it[2], (1f - it[1]).coerceIn(0f, 1f))
        }
    }

    private fun collectRects(
        text: Text,
        w: Int,
        h: Int,
        scanArea: ScanArea,
        out: MutableList<FloatArray>
    ) {
        val padX = 0.022f
        val padY = 0.012f
        for (block in text.textBlocks) {
            for (line in block.lines) {
                val b = line.boundingBox ?: continue
                val centerY = (b.top + b.bottom) * 0.5f / h
                if (scanArea == ScanArea.BOTTOM_HALF && centerY < 0.50f) continue
                val l = (b.left.toFloat() / w - padX).coerceIn(0f, 1f)
                val r = (b.right.toFloat() / w + padX).coerceIn(0f, 1f)
                val t = (b.top.toFloat() / h - padY).coerceIn(0f, 1f)
                val bt = (b.bottom.toFloat() / h + padY).coerceIn(0f, 1f)
                if (r > l && bt > t) out.add(floatArrayOf(l, t, r, bt))
            }
        }
    }

    private fun mergeRects(rects: List<FloatArray>): List<FloatArray> {
        if (rects.size <= 1) return rects

        val lineMerged = mutableListOf<FloatArray>()
        for (curr in rects.sortedWith(compareBy({ it[0] }, { it[1] }))) {
            var merged = false
            for (prev in lineMerged) {
                val vOv = min(prev[3], curr[3]) - max(prev[1], curr[1])
                val minH = min(prev[3] - prev[1], curr[3] - curr[1]).coerceAtLeast(0.001f)
                val hGap = max(curr[0], prev[0]) - min(curr[2], prev[2])
                if (vOv / minH > 0.55f && hGap <= 0.028f) {
                    prev[0] = min(prev[0], curr[0])
                    prev[1] = min(prev[1], curr[1])
                    prev[2] = max(prev[2], curr[2])
                    prev[3] = max(prev[3], curr[3])
                    merged = true
                    break
                }
            }
            if (!merged) lineMerged.add(curr.copyOf())
        }

        val blockMerged = mutableListOf<FloatArray>()
        for (curr in lineMerged.sortedWith(compareBy({ it[1] }, { it[0] }))) {
            var merged = false
            for (prev in blockMerged) {
                val hOv = min(prev[2], curr[2]) - max(prev[0], curr[0])
                val minW = min(prev[2] - prev[0], curr[2] - curr[0]).coerceAtLeast(0.001f)
                val vGap = max(curr[1], prev[1]) - min(curr[3], prev[3])
                if (hOv / minW > 0.35f && vGap <= 0.022f) {
                    prev[0] = min(prev[0], curr[0])
                    prev[1] = min(prev[1], curr[1])
                    prev[2] = max(prev[2], curr[2])
                    prev[3] = max(prev[3], curr[3])
                    merged = true
                    break
                }
            }
            if (!merged) blockMerged.add(curr.copyOf())
        }

        return blockMerged
    }

    private fun buildSmoothedTimeline(rawFrames: List<Pair<Long, List<GlBox>>>): List<TimedBoxes> {
        if (rawFrames.isEmpty()) return emptyList()
        val smoothed = rawFrames.map { it.second }.toMutableList()
        for (i in smoothed.indices) {
            if (smoothed[i].isNotEmpty()) {
                var end = i + 1
                while (end < smoothed.size && smoothed[end].isEmpty() && (end - i) <= MAX_GAP_BRIDGE) end++
                if (end < smoothed.size && smoothed[end].isNotEmpty() && end > i + 1) {
                    for (k in (i + 1) until end) smoothed[k] = smoothed[i]
                }
            }
        }

        val expanded = MutableList(smoothed.size) { idx ->
            smoothed[idx].map { base ->
                var l = base.left
                var b = base.bottom
                var r = base.right
                var t = base.top
                val baseH = (t - b).coerceAtLeast(0.001f)
                val baseW = (r - l).coerceAtLeast(0.001f)
                for (j in max(0, idx - 2)..min(smoothed.size - 1, idx + 2)) {
                    for (o in smoothed[j]) {
                        val vOv = min(t, o.top) - max(b, o.bottom)
                        val hOv = min(r, o.right) - max(l, o.left)
                        val minH = min(baseH, (o.top - o.bottom).coerceAtLeast(0.001f))
                        val minW = min(baseW, (o.right - o.left).coerceAtLeast(0.001f))
                        if (vOv / minH > 0.55f && hOv / minW > 0.30f) {
                            l = min(l, o.left)
                            b = min(b, o.bottom)
                            r = max(r, o.right)
                            t = max(t, o.top)
                        }
                    }
                }
                GlBox(l, b, r, t)
            }
        }

        return rawFrames.mapIndexedNotNull { idx, (timeMs, _) ->
            val boxes = expanded[idx]
            if (boxes.isEmpty()) {
                null
            } else {
                val startMs = if (idx == 0 || expanded[idx - 1].isEmpty()) {
                    max(0L, timeMs - PRE_ROLL_MS)
                } else {
                    (rawFrames[idx - 1].first + timeMs) / 2L
                }
                val endMs = if (idx == expanded.lastIndex || expanded[idx + 1].isEmpty()) {
                    timeMs + POST_ROLL_MS
                } else {
                    (timeMs + rawFrames[idx + 1].first) / 2L
                }
                TimedBoxes(startMs, max(startMs + 1L, endMs), boxes)
            }
        }
    }

    private fun readDurationUs(ctx: Context, uri: Uri): Long {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(ctx, uri)
            (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) * 1000L
        } catch (_: Exception) {
            0L
        } finally {
            runCatching { r.release() }
        }
    }

    private fun readRotation(ctx: Context, uri: Uri, f: MediaFormat): Int {
        if (f.containsKey(MediaFormat.KEY_ROTATION)) return f.getInteger(MediaFormat.KEY_ROTATION)
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(ctx, uri)
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        } catch (_: Exception) {
            0
        } finally {
            runCatching { r.release() }
        }
    }

    private suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { if (cont.isActive) cont.resume(it) }
        addOnFailureListener { if (cont.isActive) cont.resumeWithException(it) }
    }
}