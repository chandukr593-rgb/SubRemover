package com.subremover.app

import android.content.Context
import android.graphics.Bitmap
import android.media.Image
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
enum class SubtitleLanguage { ENGLISH, HINDI }
enum class ScanArea { BOTTOM_HALF, FULL_SCREEN }

object SubtitleDetector {

    private const val SAMPLE_STEP_US = 50_000L
    private const val SAMPLE_STEP_MS = 50L
    private const val PRE_ROLL_MS = 120L
    private const val POST_ROLL_MS = 120L
    private const val MAX_GAP_BRIDGE = 3
    private const val MAX_BOXES = 12

    suspend fun detectSubtitles(
        context: Context, videoUri: Uri, language: SubtitleLanguage, scanArea: ScanArea, onProgress: (Int) -> Unit
    ): List<TimedBoxes> = withContext(Dispatchers.Default) {
        val recognizer = when (language) {
            SubtitleLanguage.ENGLISH -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            SubtitleLanguage.HINDI -> TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())
        }
        try {
            val fastFrames = runCatching { scanWithMediaCodec(context, videoUri, recognizer, scanArea, onProgress) }.getOrNull()
            val rawFrames = if (!fastFrames.isNullOrEmpty()) fastFrames.toMutableList()
            else scanFallbackRetriever(context, videoUri, recognizer, scanArea, onProgress).toMutableList()

            if (rawFrames.isEmpty()) return@withContext emptyList()
            rawFrames.sortBy { it.first }
            val baseMs = rawFrames.first().first
            buildSmoothedTimeline(rawFrames.map { max(0L, it.first - baseMs) to it.second })
        } finally {
            recognizer.close()
        }
    }

    private suspend fun scanWithMediaCodec(
        context: Context, uri: Uri, recognizer: TextRecognizer, scanArea: ScanArea, onProgress: (Int) -> Unit
    ): List<Pair<Long, List<GlBox>>> {
        val extractor = MediaExtractor()
        extractor.setDataSource(context, uri, null)
        var trackIndex = -1
        var format: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i)
            if (f.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) { trackIndex = i; format = f; break }
        }
        if (trackIndex < 0 || format == null) { extractor.release(); return emptyList() }
        extractor.selectTrack(trackIndex)

        val mime = format.getString(MediaFormat.KEY_MIME)!!
        val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else readDurationUs(context, uri)
        val rotation = readRotation(context, uri, format)
        val codec = MediaCodec.createDecoderByType(mime)
        val rawFrames = mutableListOf<Pair<Long, List<GlBox>>>()
        var grayBuf = IntArray(0)

        try {
            codec.configure(format, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var inputDone = false; var outputDone = false; var lastSampleUs = -1L

            while (!outputDone) {
                coroutineContext.ensureActive()
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(5_000L)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!
                        val size = extractor.readSampleData(buf, 0)
                        if (size < 0) { codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true }
                        else { codec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0); extractor.advance() }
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
                            val text = recognizer.process(InputImage.fromMediaImage(img, rotation)).awaitResult()
                            val mlRects = extractMlRects(text, uw, uh, scanArea)

                            val topRatio = if (scanArea == ScanArea.BOTTOM_HALF) 0.42f else 0.0f
                            val step = if (uw > 1200) 2 else 1
                            val outW = max(1, uw / step)
                            val y0 = (uh * topRatio).toInt().coerceIn(0, uh - 1)
                            val outH = max(1, (uh - y0) / step)
                            if (grayBuf.size != outW * outH) grayBuf = IntArray(outW * outH)
                            fillGrayFromImage(img, rotation, y0, step, outW, outH, grayBuf)
                            val outRects = findOutlinedRects(grayBuf, outW, outH, topRatio)

                            val allRects = mergeRects(mlRects + outRects)
                            val boxes = allRects
                                .filter { scanArea == ScanArea.FULL_SCREEN || (it[0] < 0.68f && it[2] > 0.32f) }
                                .take(MAX_BOXES)
                                .map { GlBox(it[0], (1f - it[3]).coerceIn(0f, 1f), it[2], (1f - it[1]).coerceIn(0f, 1f)) }

                            rawFrames.add((ptsUs / 1000L) to boxes)
                            lastSampleUs = ptsUs
                            if (durationUs > 0L) onProgress(((ptsUs * 100L) / durationUs).toInt().coerceIn(0, 100))
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                }
            }
        } finally {
            runCatching { codec.stop() }; runCatching { codec.release() }; extractor.release()
        }
        return rawFrames
    }

    private suspend fun scanFallbackRetriever(
        context: Context, uri: Uri, recognizer: TextRecognizer, scanArea: ScanArea, onProgress: (Int) -> Unit
    ): List<Pair<Long, List<GlBox>>> {
        val r = MediaMetadataRetriever(); val rawFrames = mutableListOf<Pair<Long, List<GlBox>>>()
        try {
            r.setDataSource(context, uri)
            val durMs = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            if (durMs <= 0L) return emptyList()
            var tMs = 0L; var px = IntArray(0)
            val topRatio = if (scanArea == ScanArea.BOTTOM_HALF) 0.42f else 0.0f
            while (tMs <= durMs) {
                coroutineContext.ensureActive()
                val bmp: Bitmap? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) r.getScaledFrameAtTime(tMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST, 1080, 1080)
                else r.getFrameAtTime(tMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST)
                val boxes = if (bmp != null) {
                    val text = recognizer.process(InputImage.fromBitmap(bmp, 0)).awaitResult()
                    val mlRects = extractMlRects(text, bmp.width, bmp.height, scanArea)
                    val y0 = (bmp.height * topRatio).toInt().coerceIn(0, bmp.height - 1)
                    val cw = bmp.width; val ch = max(1, bmp.height - y0)
                    if (px.size != cw * ch) px = IntArray(cw * ch)
                    bmp.getPixels(px, 0, cw, 0, y0, cw, ch)
                    for (i in px.indices) {
                        val c = px[i]
                        px[i] = (((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) shr 8
                    }
                    val outRects = findOutlinedRects(px, cw, ch, topRatio)
                    bmp.recycle()
                    mergeRects(mlRects + outRects)
                        .filter { scanArea == ScanArea.FULL_SCREEN || (it[0] < 0.68f && it[2] > 0.32f) }
                        .take(MAX_BOXES)
                        .map { GlBox(it[0], (1f - it[3]).coerceIn(0f, 1f), it[2], (1f - it[1]).coerceIn(0f, 1f)) }
                } else emptyList()
                rawFrames.add(tMs to boxes)
                onProgress(((tMs * 100L) / durMs).toInt().coerceIn(0, 100))
                tMs += SAMPLE_STEP_MS
            }
        } finally { runCatching { r.release() } }
        return rawFrames
    }

    private fun fillGrayFromImage(img: Image, rot: Int, y0: Int, step: Int, outW: Int, outH: Int, out: IntArray) {
        val rw = img.width; val rh = img.height
        val p = img.planes[0]; val buf = p.buffer.duplicate()
        val rs = p.rowStride; val ps = p.pixelStride; val lim = buf.limit()
        if (rot == 0 && ps == 1) {
            val rowBuf = ByteArray(rw)
            for (oy in 0 until outH) {
                val start = (y0 + oy * step) * rs
                if (start + rw <= lim) {
                    buf.position(start); buf.get(rowBuf, 0, rw); val off = oy * outW
                    for (ox in 0 until outW) out[off + ox] = rowBuf[ox * step].toInt() and 0xFF
                }
            }
        } else {
            for (oy in 0 until outH) {
                val uy = y0 + oy * step; val off = oy * outW
                for (ox in 0 until outW) {
                    val ux = ox * step; val rx: Int; val ry: Int
                    when (rot) {
                        90 -> { rx = uy; ry = rh - 1 - ux }
                        180 -> { rx = rw - 1 - ux; ry = rh - 1 - uy }
                        270 -> { rx = rw - 1 - uy; ry = ux }
                        else -> { rx = ux; ry = uy }
                    }
                    val pos = ry * rs + rx * ps
                    out[off + ox] = if (pos in 0 until lim) (buf.get(pos).toInt() and 0xFF) else 0
                }
            }
        }
    }

    private fun findOutlinedRects(lum: IntArray, w: Int, h: Int, topRatio: Float): List<FloatArray> {
        if (w < 32 || h < 32) return emptyList()
        val hRatio = 1f - topRatio
        val rad = (w * 0.024f).toInt().coerceIn(8, 28)
        val cols = 48; val rows = 24; val gridSize = rows * cols
        val gridCnt = IntArray(gridSize)
        val gridMinX = IntArray(gridSize) { w }
        val gridMaxX = IntArray(gridSize) { -1 }
        val gridMinY = IntArray(gridSize) { h }
        val gridMaxY = IntArray(gridSize) { -1 }

        val sy1 = (h * 0.04f).toInt().coerceIn(0, h - 1)
        val sy2 = (h * 0.96f).toInt().coerceIn(sy1 + 1, h)
        val sx1 = (w * 0.05f).toInt().coerceIn(0, w - 1)
        val sx2 = (w * 0.95f).toInt().coerceIn(sx1 + 1, w)

        var y = sy1
        while (y < sy2) {
            val rIdx = ((y * rows) / h).coerceIn(0, rows - 1)
            val rowOff = y * w
            var x = sx1
            while (x < sx2) {
                if (lum[rowOff + x] >= 188) {
                    var hasL = false; var hasR = false
                    val xl0 = max(0, x - rad); val xr1 = min(w - 1, x + rad)
                    for (tx in (x - 1) downTo xl0) { if (lum[rowOff + tx] <= 55) { hasL = true; break } }
                    if (hasL) {
                        for (tx in (x + 1)..xr1) { if (lum[rowOff + tx] <= 55) { hasR = true; break } }
                    }
                    var ok = hasL && hasR
                    if (!ok) {
                        var hasU = false; var hasD = false
                        val yu0 = max(0, y - rad); val yd1 = min(h - 1, y + rad)
                        for (ty in (y - 1) downTo yu0) { if (lum[ty * w + x] <= 55) { hasU = true; break } }
                        if (hasU) {
                            for (ty in (y + 1)..yd1) { if (lum[ty * w + x] <= 55) { hasD = true; break } }
                        }
                        ok = hasU && hasD
                    }
                    if (ok) {
                        val cIdx = ((x * cols) / w).coerceIn(0, cols - 1)
                        val g = rIdx * cols + cIdx
                        gridCnt[g]++
                        if (x < gridMinX[g]) gridMinX[g] = x
                        if (x > gridMaxX[g]) gridMaxX[g] = x
                        if (y < gridMinY[g]) gridMinY[g] = y
                        if (y > gridMaxY[g]) gridMaxY[g] = y
                    }
                }
                x += 2
            }
            y += 2
        }

        val visited = BooleanArray(gridSize)
        val q = IntArray(gridSize)
        val minHits = max(8, (18 * w) / 1080)
        val padX = 0.048f; val padY = 0.018f
        val out = mutableListOf<FloatArray>()

        for (start in 0 until gridSize) {
            if (visited[start] || gridCnt[start] < 2) continue
            var qHead = 0; var qTail = 0
            q[qTail++] = start; visited[start] = true
            var hits = 0; var minX = w; var maxX = -1; var minY = h; var maxY = -1
            while (qHead < qTail) {
                val cur = q[qHead++]
                hits += gridCnt[cur]
                if (gridMinX[cur] < minX) minX = gridMinX[cur]
                if (gridMaxX[cur] > maxX) maxX = gridMaxX[cur]
                if (gridMinY[cur] < minY) minY = gridMinY[cur]
                if (gridMaxY[cur] > maxY) maxY = gridMaxY[cur]
                val cr = cur / cols; val cc = cur % cols
                for (nr in max(0, cr - 1)..min(rows - 1, cr + 1)) {
                    val dcMax = if (nr == cr) 6 else 1
                    for (nc in max(0, cc - dcMax)..min(cols - 1, cc + dcMax)) {
                        val nb = nr * cols + nc
                        if (!visited[nb] && gridCnt[nb] >= 1) {
                            visited[nb] = true
                            q[qTail++] = nb
                        }
                    }
                }
            }
            if (hits >= minHits && maxX > minX && maxY > minY) {
                val ln = minX.toFloat() / w; val rn = maxX.toFloat() / w
                val bh = ((maxY - minY).toFloat() / h) * hRatio
                val bw = rn - ln
                if (bh in 0.012f..0.20f && bw in 0.015f..0.94f) {
                    val l = (ln - padX).coerceIn(0f, 1f); val r = (rn + padX).coerceIn(0f, 1f)
                    val t = (topRatio + (minY.toFloat() / h) * hRatio - padY).coerceIn(0f, 1f)
                    val bt = (topRatio + (maxY.toFloat() / h) * hRatio + padY).coerceIn(0f, 1f)
                    if (r > l && bt > t) out.add(floatArrayOf(l, t, r, bt))
                }
            }
        }
        return out
    }

    private fun extractMlRects(text: Text, w: Int, h: Int, scanArea: ScanArea): List<FloatArray> {
        if (w <= 0 || h <= 0) return emptyList()
        val padX = 0.048f; val padY = 0.018f; val rects = mutableListOf<FloatArray>()
        for (block in text.textBlocks) {
            for (line in block.lines) {
                val txt = line.text.trim()
                if (txt.startsWith("@") || txt.startsWith("#")) continue
                val b = line.boundingBox ?: continue
                if (scanArea == ScanArea.BOTTOM_HALF && ((b.top + b.bottom) * 0.5f / h) < 0.42f) continue
                val l = (b.left.toFloat() / w - padX).coerceIn(0f, 1f); val r = (b.right.toFloat() / w + padX).coerceIn(0f, 1f)
                val t = (b.top.toFloat() / h - padY).coerceIn(0f, 1f); val bt = (b.bottom.toFloat() / h + padY).coerceIn(0f, 1f)
                if (r > l && bt > t) rects.add(floatArrayOf(l, t, r, bt))
            }
        }
        return rects
    }

    private fun mergeRects(rects: List<FloatArray>): List<FloatArray> {
        if (rects.size <= 1) return rects
        val result = mutableListOf<FloatArray>()
        for (curr in rects.sortedWith(compareBy({ it[1] }, { it[0] }))) {
            var merged = false
            for (prev in result) {
                val vOv = min(prev[3], curr[3]) - max(prev[1], curr[1])
                val minH = min(prev[3] - prev[1], curr[3] - curr[1]).coerceAtLeast(0.001f)
                if (vOv / minH > 0.55f && (curr[0] - prev[2]) in -0.08f..0.10f) {
                    prev[0] = min(prev[0], curr[0]); prev[1] = min(prev[1], curr[1])
                    prev[2] = max(prev[2], curr[2]); prev[3] = max(prev[3], curr[3])
                    merged = true; break
                }
            }
            if (!merged) result.add(curr.copyOf())
        }
        return result
    }

    private fun buildSmoothedTimeline(rawFrames: List<Pair<Long, List<GlBox>>>): List<TimedBoxes> {
        if (rawFrames.isEmpty()) return emptyList()
        val smoothed = rawFrames.map { it.second }.toMutableList()
        for (i in smoothed.indices) {
            if (smoothed[i].isNotEmpty()) {
                var end = i + 1
                while (end < smoothed.size && smoothed[end].isEmpty() && (end - i) <= MAX_GAP_BRIDGE) end++
                if (end < smoothed.size && smoothed[end].isNotEmpty() && end > i + 1) for (k in (i + 1) until end) smoothed[k] = smoothed[i]
            }
        }
        val out = mutableListOf<TimedBoxes>()
        var prevEnd = 0L
        for (idx in rawFrames.indices) {
            val boxes = smoothed[idx]
            if (boxes.isEmpty()) continue
            val timeMs = rawFrames[idx].first
            val prevEmpty = (idx == 0) || smoothed[idx - 1].isEmpty()
            val nextEmpty = (idx == smoothed.lastIndex) || smoothed[idx + 1].isEmpty()
            var s = if (prevEmpty) max(0L, timeMs - PRE_ROLL_MS) else (rawFrames[idx - 1].first + timeMs) / 2L
            if (s < prevEnd) s = prevEnd
            val e = if (idx >= smoothed.lastIndex - 1) timeMs + 300L
            else if (nextEmpty) timeMs + POST_ROLL_MS
            else (timeMs + rawFrames[idx + 1].first) / 2L
            if (e > s) {
                out.add(TimedBoxes(s, e, boxes))
                prevEnd = e
            }
        }
        return out
    }

    private fun readDurationUs(ctx: Context, uri: Uri): Long {
        val r = MediaMetadataRetriever()
        return try { r.setDataSource(ctx, uri); (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) * 1000L } catch (_: Exception) { 0L } finally { runCatching { r.release() } }
    }

    private fun readRotation(ctx: Context, uri: Uri, f: MediaFormat): Int {
        if (f.containsKey(MediaFormat.KEY_ROTATION)) return f.getInteger(MediaFormat.KEY_ROTATION)
        val r = MediaMetadataRetriever()
        return try { r.setDataSource(ctx, uri); r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0 } catch (_: Exception) { 0 } finally { runCatching { r.release() } }
    }

    private suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { if (cont.isActive) cont.resume(it) }
        addOnFailureListener { if (cont.isActive) cont.resumeWithException(it) }
    }
}