package com.subremover.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.media.*
import android.net.Uri
import android.os.Build
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.*
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Semaphore
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.*
import kotlin.math.*

data class GlBox(val left: Float, val bottom: Float, val right: Float, val top: Float)
data class TimedBoxes(val startMs: Long, val endMs: Long, val boxes: List<GlBox>)
enum class SubtitleLanguage { ENGLISH, HINDI }
enum class ScanArea { BOTTOM_HALF, FULL_SCREEN }
enum class ScanSpeed { DEEP, FAST }

object SubtitleDetector {

    private const val PRE_ROLL_MS = 180L
    private const val POST_ROLL_MS = 200L
    private const val MAX_GAP_BRIDGE = 4
    private const val MAX_BOXES = 12

    private val SUB_LUT = IntArray(256) { yv ->
        val m = when {
            yv >= 220 -> 255
            yv <= 38 -> 0
            else -> 70 + ((yv - 39) * 95) / 180
        }
        (0xFF shl 24) or (m shl 16) or (m shl 8) or m
    }

    private fun makeRecognizer(lang: SubtitleLanguage): TextRecognizer = when (lang) {
        SubtitleLanguage.ENGLISH -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        SubtitleLanguage.HINDI -> TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())
    }

    suspend fun detectSubtitles(
        context: Context, videoUri: Uri, language: SubtitleLanguage, scanArea: ScanArea,
        scanSpeed: ScanSpeed = ScanSpeed.DEEP, onProgress: (Int) -> Unit
    ): List<TimedBoxes> = withContext(Dispatchers.Default) {
        val topRatio = if (scanArea == ScanArea.BOTTOM_HALF) 0.50f else 0.0f
        val stepMs = if (scanSpeed == ScanSpeed.DEEP) 70L else 95L
        val fastFrames = runCatching { scanWithMediaCodec(context, videoUri, language, topRatio, scanSpeed, onProgress) }.getOrNull()
        val rawFrames = if (!fastFrames.isNullOrEmpty()) fastFrames.toMutableList()
        else scanFallbackRetriever(context, videoUri, language, topRatio, stepMs, onProgress).toMutableList()
        if (rawFrames.isEmpty()) return@withContext emptyList()
        rawFrames.sortBy { it.first }
        val baseMs = rawFrames.first().first
        buildSmoothedTimeline(rawFrames.map { max(0L, it.first - baseMs) to it.second }, stepMs)
    }

    private suspend fun scanWithMediaCodec(
        context: Context, uri: Uri, lang: SubtitleLanguage, topRatio: Float, scanSpeed: ScanSpeed, onProgress: (Int) -> Unit
    ): List<Pair<Long, List<GlBox>>> {
        val extractor = MediaExtractor()
        extractor.setDataSource(context, uri, null)
        var trackIndex = -1; var format: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i)
            if (f.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) { trackIndex = i; format = f; break }
        }
        if (trackIndex < 0 || format == null) { extractor.release(); return emptyList() }
        extractor.selectTrack(trackIndex)
        val mime = format.getString(MediaFormat.KEY_MIME)!!
        val durUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else readDurationUs(context, uri)
        val rot = readRotation(context, uri, format)
        runCatching { format.setInteger(MediaFormat.KEY_PRIORITY, 0) }
        val codec = MediaCodec.createDecoderByType(mime)

        val workers = 3
        val recognizers = List(workers) { makeRecognizer(lang) }
        val recPool = Channel<TextRecognizer>(workers).apply { recognizers.forEach { trySend(it) } }
        val sem = Semaphore(workers)
        val rawFrames = Collections.synchronizedList(mutableListOf<Pair<Long, List<GlBox>>>())
        val deep = scanSpeed == ScanSpeed.DEEP
        val stepUs = if (deep) 70_000L else 95_000L

        val bandTopNorm = AtomicInteger(-1)
        val bandBotNorm = AtomicInteger(-1)

        try {
            codec.configure(format, null, null, 0); codec.start()
            val info = MediaCodec.BufferInfo()
            var inDone = false; var outDone = false
            var lastSampleUs = -1L; var lastOcrUs = -1L
            var prevSig: IntArray? = null; var lastBoxes: List<GlBox> = emptyList()

            coroutineScope {
                val jobs = mutableListOf<Job>()
                while (!outDone) {
                    ensureActive()
                    if (!inDone) {
                        val inIdx = codec.dequeueInputBuffer(1_000L)
                        if (inIdx >= 0) {
                            val size = extractor.readSampleData(codec.getInputBuffer(inIdx)!!, 0)
                            if (size < 0) { codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                            else { codec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0); extractor.advance() }
                        }
                    }
                    val outIdx = codec.dequeueOutputBuffer(info, 1_000L)
                    if (outIdx >= 0) {
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outDone = true
                        val ptsUs = info.presentationTimeUs
                        if (info.size > 0 && (lastSampleUs < 0L || ptsUs - lastSampleUs >= stepUs)) {
                            val img = codec.getOutputImage(outIdx)
                            if (img != null) {
                                val needOcr = if (deep) true else {
                                    val sig = computeBottomYSig(img, rot, topRatio)
                                    val chg = prevSig == null || (ptsUs - lastOcrUs) >= 240_000L || sigChanged(sig, prevSig!!)
                                    if (chg) prevSig = sig
                                    chg
                                }
                                if (needOcr) {
                                    val bmp = cropYToBitmap(img, rot, topRatio)
                                    codec.releaseOutputBuffer(outIdx, false)
                                    sem.acquire()
                                    jobs.add(launch(Dispatchers.Default) {
                                        val rec = recPool.receive()
                                        try {
                                            val text = rec.process(InputImage.fromBitmap(bmp, 0)).awaitResult()
                                            var boxes = extractBoxes(text, bmp, topRatio)
                                            for (gb in boxes) {
                                                val topY = 1f - gb.top; val botY = 1f - gb.bottom
                                                if ((topY + botY) * 0.5f >= 0.72f) {
                                                    bandTopNorm.compareAndSet(-1, (topY * 1000).toInt())
                                                    bandBotNorm.compareAndSet(-1, (botY * 1000).toInt())
                                                }
                                            }
                                            val bTop = bandTopNorm.get() / 1000f
                                            val bBot = bandBotNorm.get() / 1000f
                                            if (bTop > 0f && boxes.none { (1f - it.bottom) > bTop && (1f - it.top) < bBot }) {
                                                val backup = findWhiteClusterInBand(bmp, bTop, bBot, topRatio)
                                                if (backup != null) boxes = boxes + backup
                                            }
                                            if (!deep) lastBoxes = boxes
                                            rawFrames.add((ptsUs / 1000L) to boxes)
                                        } finally { bmp.recycle(); recPool.send(rec); sem.release() }
                                    })
                                    lastOcrUs = ptsUs
                                } else {
                                    codec.releaseOutputBuffer(outIdx, false)
                                    rawFrames.add((ptsUs / 1000L) to lastBoxes)
                                }
                                lastSampleUs = ptsUs
                                if (durUs > 0L) onProgress(((ptsUs * 100L) / durUs).toInt().coerceIn(0, 100))
                            } else codec.releaseOutputBuffer(outIdx, false)
                        } else codec.releaseOutputBuffer(outIdx, false)
                    }
                }
                jobs.joinAll()
            }
        } finally {
            runCatching { codec.stop() }; runCatching { codec.release() }; extractor.release()
            recognizers.forEach { runCatching { it.close() } }
        }
        return rawFrames
    }

    private fun findWhiteClusterInBand(bmp: Bitmap, bandTop: Float, bandBot: Float, topRatio: Float): GlBox? {
        val w = bmp.width; val h = bmp.height; val hRatio = 1f - topRatio
        val y1 = (((bandTop - 0.020f - topRatio) / hRatio) * h).toInt().coerceIn(0, h - 1)
        val y2 = (((bandBot + 0.020f - topRatio) / hRatio) * h).toInt().coerceIn(y1 + 1, h)
        val xStart = (w * 0.14f).toInt(); val xEnd = (w * 0.86f).toInt()
        var minX = w; var maxX = -1; var minY = h; var maxY = -1; var hitCols = 0
        for (x in xStart until xEnd step 2) {
            var hasW = false; var hasB = false; var colMinY = h; var colMaxY = -1
            for (y in y1 until y2 step 2) {
                val p = bmp.getPixel(x, y) and 0xFF
                if (p >= 235) { hasW = true; if (y < colMinY) colMinY = y; if (y > colMaxY) colMaxY = y }
                else if (p <= 20) hasB = true
            }
            if (hasW && hasB) {
                hitCols++
                if (x < minX) minX = x; if (x > maxX) maxX = x
                if (colMinY < minY) minY = colMinY; if (colMaxY > maxY) maxY = colMaxY
            }
        }
        if (hitCols < 5 || maxX <= minX || maxY <= minY) return null
        val l = (minX.toFloat() / w - 0.068f).coerceIn(0f, 1f)
        val r = (maxX.toFloat() / w + 0.068f).coerceIn(0f, 1f)
        val t = (topRatio + (minY.toFloat() / h) * hRatio - 0.021f).coerceIn(0f, 1f)
        val bt = (topRatio + (maxY.toFloat() / h) * hRatio + 0.021f).coerceIn(0f, 1f)
        return GlBox(l, (1f - bt).coerceIn(0f, 1f), r, (1f - t).coerceIn(0f, 1f))
    }

    private fun computeBottomYSig(img: Image, rot: Int, topRatio: Float): IntArray {
        val rw = img.width; val rh = img.height
        val uw = if (rot == 90 || rot == 270) rh else rw; val uh = if (rot == 90 || rot == 270) rw else rh
        val y0 = (uh * topRatio).toInt().coerceIn(0, uh - 1); val roiH = max(1, uh - y0)
        val p = img.planes[0]; val buf = p.buffer; val rs = p.rowStride; val ps = p.pixelStride; val lim = buf.limit()
        val sig = IntArray(240); var idx = 0
        for (gy in 0 until 12) {
            val uy = y0 + ((gy + 0.5f) * roiH / 12f).toInt().coerceIn(0, roiH - 1)
            for (gx in 0 until 20) {
                val ux = ((gx + 0.5f) * uw / 20f).toInt().coerceIn(0, uw - 1)
                val rx: Int; val ry: Int
                when (rot) { 90 -> { rx = uy; ry = rh - 1 - ux }; 180 -> { rx = rw - 1 - ux; ry = rh - 1 - uy }; 270 -> { rx = rw - 1 - uy; ry = ux }; else -> { rx = ux; ry = uy } }
                val pos = ry * rs + rx * ps
                sig[idx++] = if (pos in 0 until lim) (buf.get(pos).toInt() and 0xFF) else 0
            }
        }
        return sig
    }

    private fun sigChanged(a: IntArray, b: IntArray): Boolean {
        var sum = 0; var changed = 0
        for (i in a.indices) { val d = abs(a[i] - b[i]); sum += d; if (d >= 25) changed++ }
        return changed >= 2 || (sum / a.size) >= 8
    }

    private fun cropYToBitmap(img: Image, rot: Int, topRatio: Float): Bitmap {
        val rw = img.width; val rh = img.height
        val uw = if (rot == 90 || rot == 270) rh else rw; val uh = if (rot == 90 || rot == 270) rw else rh
        val y0 = (uh * topRatio).toInt().coerceIn(0, uh - 1); val step = if (uw >= 1000) 2 else 1
        val outW = max(1, uw / step); val outH = max(1, (uh - y0) / step)
        val p = img.planes[0]; val buf = p.buffer; val rs = p.rowStride; val ps = p.pixelStride; val lim = buf.limit()
        val px = IntArray(outW * outH)
        if (rot == 0 && ps == 1) {
            val rowBuf = ByteArray(rw)
            for (oy in 0 until outH) {
                val start = (y0 + oy * step) * rs
                if (start + rw <= lim) {
                    buf.position(start); buf.get(rowBuf, 0, rw); val off = oy * outW
                    for (ox in 0 until outW) px[off + ox] = SUB_LUT[rowBuf[ox * step].toInt() and 0xFF]
                }
            }
        } else {
            for (oy in 0 until outH) {
                val uy = y0 + oy * step; val off = oy * outW
                for (ox in 0 until outW) {
                    val ux = ox * step; val rx: Int; val ry: Int
                    when (rot) { 90 -> { rx = uy; ry = rh - 1 - ux }; 180 -> { rx = rw - 1 - ux; ry = rh - 1 - uy }; else -> { rx = rw - 1 - uy; ry = ux } }
                    val pos = ry * rs + rx * ps
                    px[off + ox] = SUB_LUT[if (pos in 0 until lim) (buf.get(pos).toInt() and 0xFF) else 0]
                }
            }
        }
        return Bitmap.createBitmap(px, outW, outH, Bitmap.Config.ARGB_8888)
    }

    private suspend fun scanFallbackRetriever(
        context: Context, uri: Uri, lang: SubtitleLanguage, topRatio: Float, stepMs: Long, onProgress: (Int) -> Unit
    ): List<Pair<Long, List<GlBox>>> {
        val r = MediaMetadataRetriever(); val rec = makeRecognizer(lang); val rawFrames = mutableListOf<Pair<Long, List<GlBox>>>()
        try {
            r.setDataSource(context, uri)
            val durMs = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            if (durMs <= 0L) return emptyList()
            var tMs = 0L
            while (tMs <= durMs) {
                coroutineContext.ensureActive()
                val full = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) r.getScaledFrameAtTime(tMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST, 960, 960)
                else r.getFrameAtTime(tMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST)
                val boxes = if (full != null) {
                    val y0 = (full.height * topRatio).toInt().coerceIn(0, full.height - 1)
                    val crop = if (y0 > 0) Bitmap.createBitmap(full, 0, y0, full.width, max(1, full.height - y0)).also { full.recycle() } else full
                    val text = rec.process(InputImage.fromBitmap(crop, 0)).awaitResult()
                    extractBoxes(text, crop, topRatio).also { crop.recycle() }
                } else emptyList()
                rawFrames.add(tMs to boxes); onProgress(((tMs * 100L) / durMs).toInt().coerceIn(0, 100)); tMs += stepMs
            }
        } finally { runCatching { r.release() }; runCatching { rec.close() } }
        return rawFrames
    }

    private fun hasSolidDigitalSubtitle(bmp: Bitmap, b: Rect): Boolean {
        val l = b.left.coerceIn(0, bmp.width - 1); val r = b.right.coerceIn(l + 1, bmp.width)
        val t = b.top.coerceIn(0, bmp.height - 1); val bt = b.bottom.coerceIn(t + 1, bmp.height)
        val sx = max(1, (r - l) / 16); val sy = max(1, (bt - t) / 8)
        var pureBright = 0; var pureDark = 0; var minL = 255; var maxL = 0
        var y = t
        while (y < bt) {
            var x = l
            while (x < r) {
                val p = bmp.getPixel(x, y) and 0xFF
                if (p < minL) minL = p; if (p > maxL) maxL = p
                if (p >= 220) pureBright++; if (p <= 40) pureDark++
                x += sx
            }
            y += sy
        }
        return (pureBright >= 5 && pureDark >= 4 && (maxL - minL) >= 165) || pureBright >= 9
    }

    private fun extractBoxes(text: Text, bmp: Bitmap, topRatio: Float): List<GlBox> {
        val w = bmp.width; val h = bmp.height; if (w <= 0 || h <= 0) return emptyList()
        val padX = 0.068f; val padY = 0.021f; val hRatio = 1f - topRatio; val rects = mutableListOf<FloatArray>()
        for (block in text.textBlocks) {
            for (line in block.lines) {
                val txt = line.text.trim()
                if (txt.count { it.isLetterOrDigit() } < 1 || txt.startsWith("@") || txt.startsWith("#")) continue
                val b = line.boundingBox ?: continue
                val boxH = (b.height().toFloat() / h) * hRatio
                if (boxH > 0.14f || boxH < 0.020f) continue
                val cx = (b.left + b.right) * 0.5f / w; val cy = topRatio + ((b.top + b.bottom) * 0.5f / h) * hRatio
                if (cy < 0.72f && (cx < 0.28f || cx > 0.72f)) continue
                if (!hasSolidDigitalSubtitle(bmp, b)) continue
                val l = (b.left.toFloat() / w - padX).coerceIn(0f, 1f); val r = (b.right.toFloat() / w + padX).coerceIn(0f, 1f)
                val t = (topRatio + (b.top.toFloat() / h) * hRatio - padY).coerceIn(0f, 1f)
                val bt = (topRatio + (b.bottom.toFloat() / h) * hRatio + padY).coerceIn(0f, 1f)
                if (r > l && bt > t) rects.add(floatArrayOf(l, t, r, bt))
            }
        }
        return mergeRects(rects).take(MAX_BOXES).map { GlBox(it[0], (1f - it[3]).coerceIn(0f, 1f), it[2], (1f - it[1]).coerceIn(0f, 1f)) }
    }

    private fun mergeRects(rects: List<FloatArray>): List<FloatArray> {
        if (rects.size <= 1) return rects
        val result = mutableListOf<FloatArray>()
        for (curr in rects.sortedWith(compareBy({ it[1] }, { it[0] }))) {
            var merged = false
            for (prev in result) {
                val minH = min(prev[3] - prev[1], curr[3] - curr[1]).coerceAtLeast(0.001f)
                if ((min(prev[3], curr[3]) - max(prev[1], curr[1])) / minH > 0.70f && (curr[0] - prev[2]) in -0.02f..0.03f) {
                    prev[0] = min(prev[0], curr[0]); prev[1] = min(prev[1], curr[1]); prev[2] = max(prev[2], curr[2]); prev[3] = max(prev[3], curr[3])
                    merged = true; break
                }
            }
            if (!merged) result.add(curr.copyOf())
        }
        return result
    }

    private fun buildSmoothedTimeline(rawFrames: List<Pair<Long, List<GlBox>>>, stepMs: Long): List<TimedBoxes> {
        if (rawFrames.isEmpty()) return emptyList()
        val smoothed = rawFrames.map { it.second }.toMutableList()
        for (i in smoothed.indices) {
            if (smoothed[i].isNotEmpty()) {
                var end = i + 1
                while (end < smoothed.size && smoothed[end].isEmpty() && (end - i) <= MAX_GAP_BRIDGE) end++
                if (end < smoothed.size && smoothed[end].isNotEmpty() && end > i + 1) for (k in (i + 1) until end) smoothed[k] = smoothed[i]
            }
        }
        val expanded = MutableList(smoothed.size) { idx ->
            smoothed[idx].map { base ->
                var l = base.left; var b = base.bottom; var r = base.right; var t = base.top
                val bh = (t - b).coerceAtLeast(0.001f); val bw = (r - l).coerceAtLeast(0.001f)
                for (j in max(0, idx - 1)..min(smoothed.size - 1, idx + 1)) {
                    for (o in smoothed[j]) {
                        val mh = min(bh, (o.top - o.bottom).coerceAtLeast(0.001f)); val mw = min(bw, (o.right - o.left).coerceAtLeast(0.001f))
                        if ((min(t, o.top) - max(b, o.bottom)) / mh > 0.72f && (min(r, o.right) - max(l, o.left)) / mw > 0.35f) {
                            l = min(l, o.left); b = min(b, o.bottom); r = max(r, o.right); t = max(t, o.top)
                        }
                    }
                }
                GlBox(l, b, r, t)
            }
        }
        val half = stepMs / 2L
        return rawFrames.mapIndexedNotNull { idx, (timeMs, _) ->
            val boxes = expanded[idx]
            if (boxes.isEmpty()) null else {
                val sPad = if (idx == 0 || expanded[idx - 1].isEmpty()) PRE_ROLL_MS else half
                val ePad = if (idx >= expanded.size - 3) 500L else if (expanded[idx + 1].isEmpty()) POST_ROLL_MS else (stepMs + half)
                TimedBoxes(max(0L, timeMs - sPad), timeMs + ePad, boxes)
            }
        }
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