package com.subremover.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.media.*
import android.net.Uri
import android.os.Build
import android.os.Process
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.*
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Semaphore
import java.util.concurrent.Executors
import kotlin.coroutines.*
import kotlin.math.*

data class GlBox(val left: Float, val bottom: Float, val right: Float, val top: Float)
data class TimedBoxes(val startMs: Long, val endMs: Long, val boxes: List<GlBox>)
enum class SubtitleLanguage { ENGLISH, HINDI }
enum class ScanArea { BOTTOM_HALF, FULL_SCREEN }
enum class ScanSpeed { DEEP, FAST }

object SubtitleDetector {

    private const val PRE_ROLL_MS = 85L
    private const val POST_ROLL_MS = 95L
    private const val MAX_GAP_BRIDGE = 3
    private const val MAX_BOXES = 12

    private val SUB_LUT = IntArray(256) { yv ->
        val m = when {
            yv >= 195 -> 255
            yv <= 56 -> 0
            else -> 65 + ((yv - 57) * 105) / 137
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
    ): List<TimedBoxes> {
        val topRatio = if (scanArea == ScanArea.BOTTOM_HALF) 0.45f else 0.0f
        val stepMs = if (scanSpeed == ScanSpeed.DEEP) 50L else 85L
        val fastFrames = runCatching { scanWithMediaCodec(context, videoUri, language, topRatio, scanSpeed, onProgress) }.getOrNull()
        val rawFrames = if (!fastFrames.isNullOrEmpty()) fastFrames.toMutableList()
        else scanFallbackRetriever(context, videoUri, language, topRatio, stepMs, onProgress).toMutableList()
        if (rawFrames.isEmpty()) return emptyList()
        rawFrames.sortBy { it.first }
        val baseMs = rawFrames.first().first
        return buildSmoothedTimeline(rawFrames.map { max(0L, it.first - baseMs) to it.second }, stepMs)
    }

    private suspend fun scanWithMediaCodec(
        context: Context, uri: Uri, lang: SubtitleLanguage, topRatio: Float, scanSpeed: ScanSpeed, onProgress: (Int) -> Unit
    ): List<Pair<Long, List<GlBox>>> {
        val decExec = Executors.newSingleThreadExecutor { r ->
            Thread({ runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY) }; r.run() }, "SubDec")
        }
        val decDisp = decExec.asCoroutineDispatcher()
        val ocrExec = Executors.newFixedThreadPool(3) { r ->
            Thread({ runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY) }; r.run() }, "SubOCR")
        }
        val ocrDisp = ocrExec.asCoroutineDispatcher()

        val extractor = MediaExtractor(); extractor.setDataSource(context, uri, null)
        var trackIndex = -1; var format: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i)
            if (f.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) { trackIndex = i; format = f; break }
        }
        if (trackIndex < 0 || format == null) {
            extractor.release(); runCatching { decDisp.close(); ocrDisp.close() }
            return emptyList()
        }
        extractor.selectTrack(trackIndex)
        val mime = format.getString(MediaFormat.KEY_MIME)!!
        val durUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else readDurationUs(context, uri)
        val rot = readRotation(context, uri, format)

        val codec = MediaCodec.createDecoderByType(mime)
        val workers = 3
        val recognizers = List(workers) { makeRecognizer(lang) }
        val recPool = Channel<TextRecognizer>(workers).apply { recognizers.forEach { trySend(it) } }
        val sem = Semaphore(workers)
        val deep = scanSpeed == ScanSpeed.DEEP
        val stepUs = if (deep) 50_000L else 85_000L
        val heartbeatUs = if (deep) 100_000L else 220_000L
        val flipThresh = if (deep) 2 else 4

        return try {
            withContext(decDisp) {
                try {
                    format.setInteger(MediaFormat.KEY_PRIORITY, 0)
                    codec.configure(format, null, null, 0)
                } catch (_: Exception) {
                    val cleanFmt = extractor.getTrackFormat(trackIndex)
                    codec.configure(cleanFmt, null, null, 0)
                }
                codec.start()

                val info = MediaCodec.BufferInfo()
                var inDone = false; var outDone = false
                var lastSampleUs = -1L; var lastOcrUs = -1L; var lastPct = -1
                var rowBuf = ByteArray(0); var px = IntArray(0); var prevY: ByteArray? = null
                var lastDef: Deferred<List<GlBox>>? = null
                var prevOutW = 0f; var prevOutCx = 0f; var prevOutCnt = 0
                val frames = mutableListOf<Pair<Long, Deferred<List<GlBox>>>>()

                coroutineScope {
                    while (!outDone) {
                        ensureActive()
                        if (!inDone) {
                            val inIdx = codec.dequeueInputBuffer(0L)
                            if (inIdx >= 0) {
                                val size = extractor.readSampleData(codec.getInputBuffer(inIdx)!!, 0)
                                if (size < 0) { codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                                else { codec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0); extractor.advance() }
                            }
                        }
                        val outIdx = codec.dequeueOutputBuffer(info, 500L)
                        if (outIdx >= 0) {
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outDone = true
                            val ptsUs = info.presentationTimeUs
                            if (info.size > 0 && (lastSampleUs < 0L || ptsUs - lastSampleUs >= stepUs)) {
                                val img = codec.getOutputImage(outIdx)
                                if (img != null) {
                                    val rw = img.width; val rh = img.height
                                    val uw = if (rot == 90 || rot == 270) rh else rw
                                    val uh = if (rot == 90 || rot == 270) rw else rh
                                    val y0 = (uh * topRatio).toInt().coerceIn(0, uh - 1)
                                    val step = if (uw > 1200) 2 else 1
                                    val outW = max(1, uw / step); val outH = max(1, (uh - y0) / step)
                                    val totalPx = outW * outH
                                    if (px.size != totalPx) px = IntArray(totalPx)
                                    if (rot == 0 && img.planes[0].pixelStride == 1 && rowBuf.size < rw) rowBuf = ByteArray(rw)

                                    val brightCount = fillCleanGray(img, rot, y0, step, outW, outH, rowBuf, px)
                                    codec.releaseOutputBuffer(outIdx, false)

                                    if (brightCount < 4) {
                                        prevY = null; prevOutW = 0f; prevOutCx = 0f; prevOutCnt = 0
                                        val emptyDef = CompletableDeferred(emptyList<GlBox>())
                                        lastDef = emptyDef
                                        frames.add((ptsUs / 1000L) to emptyDef)
                                    } else {
                                        val outlinedRects = findOutlinedSubtitleRects(px, outW, outH, topRatio)
                                        val currOutW = if (outlinedRects.isEmpty()) 0f else outlinedRects.maxOf { it[2] - it[0] }
                                        val currOutCx = if (outlinedRects.isEmpty()) 0f else (outlinedRects.first()[0] + outlinedRects.first()[2]) * 0.5f
                                        val currOutCnt = outlinedRects.size
                                        val outlinedChanged = (currOutCnt != prevOutCnt) ||
                                            abs(currOutW - prevOutW) > 0.010f ||
                                            abs(currOutCx - prevOutCx) > 0.010f

                                        val pY = prevY
                                        val needOcr = if (pY == null || pY.size != totalPx || outlinedChanged || (ptsUs - lastOcrUs) >= heartbeatUs) {
                                            true
                                        } else {
                                            var diffCnt = 0; var brightFlip = 0
                                            var i = 0
                                            while (i < totalPx) {
                                                val cy = px[i] and 0xFF
                                                val py = pY[i].toInt() and 0xFF
                                                val d = abs(cy - py)
                                                if (d >= 18) diffCnt++
                                                if ((cy >= 175) != (py >= 175) && d >= 18) brightFlip++
                                                i += 3
                                            }
                                            brightFlip >= flipThresh || diffCnt > (totalPx / 3) * 0.05f
                                        }

                                        if (needOcr) {
                                            val saveY = if (pY != null && pY.size == totalPx) pY else ByteArray(totalPx).also { prevY = it }
                                            var i = 0
                                            while (i < totalPx) { saveY[i] = (px[i] and 0xFF).toByte(); i += 3 }
                                            prevOutW = currOutW; prevOutCx = currOutCx; prevOutCnt = currOutCnt

                                            val bmp = Bitmap.createBitmap(px, outW, outH, Bitmap.Config.ARGB_8888)
                                            sem.acquire()
                                            val def = async(ocrDisp) {
                                                val rec = recPool.receive()
                                                try {
                                                    val text = rec.process(InputImage.fromBitmap(bmp, 0)).awaitResult()
                                                    var mlRects = extractRects(text, bmp, topRatio)
                                                    if (mlRects.isEmpty() && brightCount >= 14) {
                                                        val lutBmp = toLutBitmap(bmp)
                                                        try {
                                                            val text2 = rec.process(InputImage.fromBitmap(lutBmp, 0)).awaitResult()
                                                            mlRects = extractRects(text2, bmp, topRatio)
                                                        } finally { lutBmp.recycle() }
                                                    }
                                                    val merged = mergeRects(if (outlinedRects.isEmpty()) mlRects else (mlRects + outlinedRects))
                                                    merged.filter { it[0] < 0.78f && it[2] > 0.22f }.take(MAX_BOXES).map {
                                                        GlBox(it[0], (1f - it[3]).coerceIn(0f, 1f), it[2], (1f - it[1]).coerceIn(0f, 1f))
                                                    }
                                                } finally { bmp.recycle(); recPool.send(rec); sem.release() }
                                            }
                                            lastDef = def
                                            lastOcrUs = ptsUs
                                            frames.add((ptsUs / 1000L) to def)
                                        } else {
                                            frames.add((ptsUs / 1000L) to (lastDef ?: CompletableDeferred(emptyList())))
                                        }
                                    }
                                    lastSampleUs = ptsUs
                                    if (durUs > 0L) {
                                        val pct = ((ptsUs * 100L) / durUs).toInt().coerceIn(0, 100)
                                        if (pct != lastPct) { lastPct = pct; onProgress(pct) }
                                    }
                                } else codec.releaseOutputBuffer(outIdx, false)
                            } else codec.releaseOutputBuffer(outIdx, false)
                        }
                    }
                    frames.map { it.first to it.second.await() }
                }
            }
        } finally {
            runCatching { codec.stop() }; runCatching { codec.release() }; extractor.release()
            recognizers.forEach { runCatching { it.close() } }
            runCatching { decDisp.close() }; runCatching { ocrDisp.close() }
            runCatching { decExec.shutdownNow(); ocrExec.shutdownNow() }
        }
    }

    private fun findOutlinedSubtitleRects(px: IntArray, w: Int, h: Int, topRatio: Float): List<FloatArray> {
        if (w < 32 || h < 32) return emptyList()
        val hRatio = 1f - topRatio
        val rad = (w * 0.024f).toInt().coerceIn(8, 28)
        val cols = 48; val rows = 24; val gridSize = rows * cols
        val gridCnt = IntArray(gridSize)
        val gridMinX = IntArray(gridSize) { w }
        val gridMaxX = IntArray(gridSize) { -1 }
        val gridMinY = IntArray(gridSize) { h }
        val gridMaxY = IntArray(gridSize) { -1 }

        val sy1 = (h * 0.05f).toInt().coerceIn(0, h - 1)
        val sy2 = (h * 0.96f).toInt().coerceIn(sy1 + 1, h)
        val sx1 = (w * 0.05f).toInt().coerceIn(0, w - 1)
        val sx2 = (w * 0.95f).toInt().coerceIn(sx1 + 1, w)

        var y = sy1
        while (y < sy2) {
            val rIdx = ((y * rows) / h).coerceIn(0, rows - 1)
            val rowOff = y * w
            var x = sx1
            while (x < sx2) {
                if ((px[rowOff + x] and 0xFF) >= 185) {
                    var hasL = false; var hasR = false
                    val xl0 = max(0, x - rad); val xr1 = min(w - 1, x + rad)
                    for (tx in (x - 1) downTo xl0) { if ((px[rowOff + tx] and 0xFF) <= 58) { hasL = true; break } }
                    if (hasL) {
                        for (tx in (x + 1)..xr1) { if ((px[rowOff + tx] and 0xFF) <= 58) { hasR = true; break } }
                    }
                    var ok = hasL && hasR
                    if (!ok) {
                        var hasU = false; var hasD = false
                        val yu0 = max(0, y - rad); val yd1 = min(h - 1, y + rad)
                        for (ty in (y - 1) downTo yu0) { if ((px[ty * w + x] and 0xFF) <= 58) { hasU = true; break } }
                        if (hasU) {
                            for (ty in (y + 1)..yd1) { if ((px[ty * w + x] and 0xFF) <= 58) { hasD = true; break } }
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
        val minHits = max(8, (20 * w) / 1080)
        val padX = 0.036f; val padY = 0.013f
        val raw = mutableListOf<FloatArray>()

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
                if (bh in 0.010f..0.20f && bw in 0.015f..0.94f) {
                    val l = (ln - padX).coerceIn(0f, 1f); val r = (rn + padX).coerceIn(0f, 1f)
                    val t = (topRatio + (minY.toFloat() / h) * hRatio - padY).coerceIn(0f, 1f)
                    val bt = (topRatio + (maxY.toFloat() / h) * hRatio + padY).coerceIn(0f, 1f)
                    if (r > l && bt > t) raw.add(floatArrayOf(l, t, r, bt))
                }
            }
        }
        return mergeRects(raw).filter { it[0] < 0.78f && it[2] > 0.22f }
    }

    private fun fillCleanGray(
        img: Image, rot: Int, y0: Int, step: Int, outW: Int, outH: Int, rowBuf: ByteArray, px: IntArray
    ): Int {
        val rw = img.width; val rh = img.height
        val p = img.planes[0]; val buf = p.buffer; val rs = p.rowStride; val ps = p.pixelStride; val lim = buf.limit()
        var bright = 0
        if (rot == 0 && ps == 1) {
            for (oy in 0 until outH) {
                val start = (y0 + oy * step) * rs
                if (start + rw <= lim) {
                    buf.position(start); buf.get(rowBuf, 0, rw); val off = oy * outW
                    for (ox in 0 until outW) {
                        val yv = rowBuf[ox * step].toInt() and 0xFF
                        if (yv >= 165) bright++
                        px[off + ox] = (0xFF shl 24) or (yv shl 16) or (yv shl 8) or yv
                    }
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
                    val yv = if (pos in 0 until lim) (buf.get(pos).toInt() and 0xFF) else 0
                    if (yv >= 165) bright++
                    px[off + ox] = (0xFF shl 24) or (yv shl 16) or (yv shl 8) or yv
                }
            }
        }
        return bright
    }

    private fun toLutBitmap(src: Bitmap): Bitmap {
        val w = src.width; val h = src.height; val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        for (i in px.indices) px[i] = SUB_LUT[px[i] and 0xFF]
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    private suspend fun scanFallbackRetriever(
        context: Context, uri: Uri, lang: SubtitleLanguage, topRatio: Float, stepMs: Long, onProgress: (Int) -> Unit
    ): List<Pair<Long, List<GlBox>>> = withContext(Dispatchers.Default) {
        val r = MediaMetadataRetriever(); val rec = makeRecognizer(lang); val rawFrames = mutableListOf<Pair<Long, List<GlBox>>>()
        try {
            r.setDataSource(context, uri)
            val durMs = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            if (durMs <= 0L) return@withContext emptyList()
            var tMs = 0L; var px = IntArray(0)
            while (tMs <= durMs) {
                coroutineContext.ensureActive()
                val full = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) r.getScaledFrameAtTime(tMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST, 1080, 1080)
                else r.getFrameAtTime(tMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST)
                val boxes = if (full != null) {
                    val y0 = (full.height * topRatio).toInt().coerceIn(0, full.height - 1)
                    val crop = if (y0 > 0) Bitmap.createBitmap(full, 0, y0, full.width, max(1, full.height - y0)).also { full.recycle() } else full
                    val cw = crop.width; val ch = crop.height
                    if (px.size != cw * ch) px = IntArray(cw * ch)
                    crop.getPixels(px, 0, cw, 0, 0, cw, ch)
                    for (i in px.indices) {
                        val c = px[i]
                        val lum = (((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) shr 8
                        px[i] = (0xFF shl 24) or (lum shl 16) or (lum shl 8) or lum
                    }
                    val outRects = findOutlinedSubtitleRects(px, cw, ch, topRatio)
                    val text = rec.process(InputImage.fromBitmap(crop, 0)).awaitResult()
                    val mlRects = extractRects(text, crop, topRatio)
                    val merged = mergeRects(if (outRects.isEmpty()) mlRects else (mlRects + outRects))
                    merged.filter { it[0] < 0.78f && it[2] > 0.22f }.take(MAX_BOXES).map {
                        GlBox(it[0], (1f - it[3]).coerceIn(0f, 1f), it[2], (1f - it[1]).coerceIn(0f, 1f))
                    }.also { crop.recycle() }
                } else emptyList()
                rawFrames.add(tMs to boxes); onProgress(((tMs * 100L) / durMs).toInt().coerceIn(0, 100)); tMs += stepMs
            }
        } finally { runCatching { r.release() }; runCatching { rec.close() } }
        rawFrames
    }

    private fun hasCleanContrast(bmp: Bitmap, b: Rect): Boolean {
        val l = b.left.coerceIn(0, bmp.width - 1); val r = b.right.coerceIn(l + 1, bmp.width)
        val t = b.top.coerceIn(0, bmp.height - 1); val bt = b.bottom.coerceIn(t + 1, bmp.height)
        val sx = max(1, (r - l) / 24); val sy = max(1, (bt - t) / 12)
        var minL = 255; var maxL = 0; var y = t
        while (y < bt) {
            var x = l
            while (x < r) { val p = bmp.getPixel(x, y) and 0xFF; if (p < minL) minL = p; if (p > maxL) maxL = p; x += sx }
            y += sy
        }
        return (maxL >= 165 && (maxL - minL) >= 85) || (minL <= 55 && (maxL - minL) >= 95)
    }

    private fun extractRects(text: Text, bmp: Bitmap, topRatio: Float): List<FloatArray> {
        val w = bmp.width; val h = bmp.height; if (w <= 0 || h <= 0) return emptyList()
        val padX = 0.038f; val padY = 0.014f; val hRatio = 1f - topRatio; val rects = mutableListOf<FloatArray>()
        for (block in text.textBlocks) {
            for (line in block.lines) {
                val txt = line.text.trim()
                val alpha = txt.count { it.isLetterOrDigit() }
                if (alpha < 1 || txt.startsWith("@") || txt.startsWith("#")) continue
                val b = line.boundingBox ?: continue
                val boxH = (b.height().toFloat() / h) * hRatio
                if (boxH > 0.20f || boxH < 0.007f) continue
                if (alpha == 1 && boxH < 0.016f && txt !in listOf("A", "I", "a")) continue
                if (!hasCleanContrast(bmp, b)) continue
                val l = (b.left.toFloat() / w - padX).coerceIn(0f, 1f); val r = (b.right.toFloat() / w + padX).coerceIn(0f, 1f)
                val t = (topRatio + (b.top.toFloat() / h) * hRatio - padY).coerceIn(0f, 1f)
                val bt = (topRatio + (b.bottom.toFloat() / h) * hRatio + padY).coerceIn(0f, 1f)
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
                val minH = min(prev[3] - prev[1], curr[3] - curr[1]).coerceAtLeast(0.001f)
                if ((min(prev[3], curr[3]) - max(prev[1], curr[1])) / minH > 0.55f && (curr[0] - prev[2]) in -0.08f..0.12f) {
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