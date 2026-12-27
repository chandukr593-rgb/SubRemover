package com.subremover.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.media.Image
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Process
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Semaphore
import java.util.concurrent.Executors
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class GlBox(val left: Float, val bottom: Float, val right: Float, val top: Float)
data class TimedBoxes(val startMs: Long, val endMs: Long, val boxes: List<GlBox>)
enum class SubtitleLanguage { ENGLISH, HINDI }
enum class ScanArea { BOTTOM_HALF, FULL_SCREEN }

object SubtitleDetector {

    private const val SAMPLE_STEP_US = 60_000L
    private const val SAMPLE_STEP_MS = 60L
    private const val PRE_ROLL_MS = 140L
    private const val POST_ROLL_MS = 140L
    private const val MAX_GAP_BRIDGE = 3
    private const val MAX_BOXES = 12

    private fun makeRecognizer(lang: SubtitleLanguage): TextRecognizer = when (lang) {
        SubtitleLanguage.ENGLISH -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        SubtitleLanguage.HINDI -> TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())
    }

    suspend fun detectSubtitles(
        context: Context, videoUri: Uri, language: SubtitleLanguage, scanArea: ScanArea, onProgress: (Int) -> Unit
    ): List<TimedBoxes> {
        val topRatio = if (scanArea == ScanArea.BOTTOM_HALF) 0.42f else 0.0f
        val fastFrames = runCatching { scanWithMediaCodec(context, videoUri, language, scanArea, topRatio, onProgress) }.getOrNull()
        val rawFrames = if (!fastFrames.isNullOrEmpty()) fastFrames.toMutableList()
        else scanFallbackRetriever(context, videoUri, language, scanArea, topRatio, onProgress).toMutableList()

        if (rawFrames.isEmpty()) return emptyList()
        rawFrames.sortBy { it.first }
        val baseMs = rawFrames.first().first
        return buildSmoothedTimeline(rawFrames.map { max(0L, it.first - baseMs) to it.second })
    }

    private suspend fun scanWithMediaCodec(
        context: Context, uri: Uri, lang: SubtitleLanguage, scanArea: ScanArea, topRatio: Float, onProgress: (Int) -> Unit
    ): List<Pair<Long, List<GlBox>>> {
        val decExec = Executors.newSingleThreadExecutor { r ->
            Thread({ runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY) }; r.run() }, "SubDec")
        }
        val decDisp = decExec.asCoroutineDispatcher()
        val ocrExec = Executors.newFixedThreadPool(4) { r ->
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
            extractor.release(); runCatching { decDisp.close(); ocrDisp.close(); decExec.shutdownNow(); ocrExec.shutdownNow() }
            return emptyList()
        }
        extractor.selectTrack(trackIndex)

        val mime = format.getString(MediaFormat.KEY_MIME)!!
        val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else readDurationUs(context, uri)
        val rotation = readRotation(context, uri, format)
        val codec = MediaCodec.createDecoderByType(mime)

        val workers = 4
        val recognizers = List(workers) { makeRecognizer(lang) }
        val recPool = Channel<TextRecognizer>(workers).apply { recognizers.forEach { trySend(it) } }
        val sem = Semaphore(workers)

        return try {
            withContext(decDisp) {
                try {
                    format.setInteger(MediaFormat.KEY_PRIORITY, 0)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                    codec.configure(format, null, null, 0)
                } catch (_: Exception) {
                    codec.configure(extractor.getTrackFormat(trackIndex), null, null, 0)
                }
                codec.start()

                val info = MediaCodec.BufferInfo()
                var inDone = false; var outDone = false
                var lastSampleUs = -1L; var lastOcrUs = -1L; var lastPct = -1
                var rowBuf = ByteArray(0); var px = IntArray(0); var prevY: ByteArray? = null
                var prevSpanW = 0f; var prevSpanCx = 0f; var prevOutCnt = 0
                var lastMlDef: Deferred<List<FloatArray>>? = null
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
                        val outIdx = codec.dequeueOutputBuffer(info, 400L)
                        if (outIdx >= 0) {
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outDone = true
                            val ptsUs = info.presentationTimeUs
                            if (info.size > 0 && (lastSampleUs < 0L || ptsUs - lastSampleUs >= SAMPLE_STEP_US)) {
                                val img = codec.getOutputImage(outIdx)
                                if (img != null) {
                                    val rw = img.width; val rh = img.height
                                    val uw = if (rotation == 90 || rotation == 270) rh else rw
                                    val uh = if (rotation == 90 || rotation == 270) rw else rh
                                    val y0 = (uh * topRatio).toInt().coerceIn(0, uh - 1)
                                    val step = if (uw > 800) 2 else 1
                                    val outW = max(1, uw / step); val outH = max(1, (uh - y0) / step)
                                    val totalPx = outW * outH
                                    if (px.size != totalPx) px = IntArray(totalPx)
                                    if (rotation == 0 && img.planes[0].pixelStride == 1 && rowBuf.size < rw) rowBuf = ByteArray(rw)

                                    val brightCount = fillGrayFromImage(img, rotation, y0, step, outW, outH, rowBuf, px)
                                    codec.releaseOutputBuffer(outIdx, false)

                                    if (brightCount < 4) {
                                        prevY = null; prevSpanW = 0f; prevSpanCx = 0f; prevOutCnt = 0; lastMlDef = null
                                        frames.add((ptsUs / 1000L) to CompletableDeferred(emptyList()))
                                    } else {
                                        val outRects = findOutlinedRects(px, outW, outH, topRatio, scanArea)
                                        val minL = if (outRects.isEmpty()) 0f else outRects.minOf { it[0] }
                                        val maxR = if (outRects.isEmpty()) 0f else outRects.maxOf { it[2] }
                                        val currSpanW = maxR - minL
                                        val currSpanCx = (minL + maxR) * 0.5f
                                        val currOutCnt = outRects.size
                                        val outlinedChanged = (currOutCnt != prevOutCnt) ||
                                            abs(currSpanW - prevSpanW) > 0.010f ||
                                            abs(currSpanCx - prevSpanCx) > 0.010f

                                        val pY = prevY
                                        val needOcr = if (pY == null || pY.size != totalPx || outlinedChanged || (ptsUs - lastOcrUs) >= 250_000L) {
                                            true
                                        } else {
                                            var diffCnt = 0; var brightFlip = 0; var i = 0
                                            while (i < totalPx) {
                                                val cy = px[i] and 0xFF
                                                val py = pY[i].toInt() and 0xFF
                                                val d = abs(cy - py)
                                                if (d >= 20) diffCnt++
                                                if ((cy >= 180) != (py >= 180) && d >= 20) brightFlip++
                                                i += 3
                                            }
                                            brightFlip >= 2 || diffCnt > (totalPx / 3) * 0.06f
                                        }

                                        if (needOcr) {
                                            val saveY = if (pY != null && pY.size == totalPx) pY else ByteArray(totalPx).also { prevY = it }
                                            var i = 0
                                            while (i < totalPx) { saveY[i] = (px[i] and 0xFF).toByte(); i += 3 }
                                            prevSpanW = currSpanW; prevSpanCx = currSpanCx; prevOutCnt = currOutCnt

                                            val bmp = Bitmap.createBitmap(px, outW, outH, Bitmap.Config.ARGB_8888)
                                            sem.acquire()
                                            val mlDef = async(ocrDisp) {
                                                val rec = recPool.receive()
                                                try {
                                                    val text = rec.process(InputImage.fromBitmap(bmp, 0)).awaitResult()
                                                    extractMlRects(text, bmp, topRatio)
                                                } finally { bmp.recycle(); recPool.send(rec); sem.release() }
                                            }
                                            lastMlDef = mlDef
                                            lastOcrUs = ptsUs
                                            frames.add((ptsUs / 1000L) to async(Dispatchers.Default) {
                                                toBoxes(mlDef.await() + outRects, scanArea)
                                            })
                                        } else {
                                            val prevMl = lastMlDef
                                            val def = if (prevMl == null && outRects.isEmpty()) {
                                                CompletableDeferred(emptyList())
                                            } else {
                                                async(Dispatchers.Default) {
                                                    toBoxes((prevMl?.await() ?: emptyList()) + outRects, scanArea)
                                                }
                                            }
                                            frames.add((ptsUs / 1000L) to def)
                                        }
                                    }
                                    lastSampleUs = ptsUs
                                    if (durationUs > 0L) {
                                        val pct = ((ptsUs * 100L) / durationUs).toInt().coerceIn(0, 100)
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

    private fun toBoxes(rects: List<FloatArray>, scanArea: ScanArea): List<GlBox> {
        if (rects.isEmpty()) return emptyList()
        return mergeRects(rects)
            .filter { scanArea == ScanArea.FULL_SCREEN || (it[0] < 0.72f && it[2] > 0.28f) }
            .take(MAX_BOXES)
            .map { GlBox(it[0], (1f - it[3]).coerceIn(0f, 1f), it[2], (1f - it[1]).coerceIn(0f, 1f)) }
    }

    private suspend fun scanFallbackRetriever(
        context: Context, uri: Uri, lang: SubtitleLanguage, scanArea: ScanArea, topRatio: Float, onProgress: (Int) -> Unit
    ): List<Pair<Long, List<GlBox>>> = withContext(Dispatchers.Default) {
        val r = MediaMetadataRetriever(); val rec = makeRecognizer(lang); val rawFrames = mutableListOf<Pair<Long, List<GlBox>>>()
        try {
            r.setDataSource(context, uri)
            val durMs = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            if (durMs <= 0L) return@withContext emptyList()
            var tMs = 0L; var px = IntArray(0)
            while (tMs <= durMs) {
                coroutineContext.ensureActive()
                val full = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) r.getScaledFrameAtTime(tMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST, 640, 640)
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
                    val outRects = findOutlinedRects(px, cw, ch, topRatio, scanArea)
                    val text = rec.process(InputImage.fromBitmap(crop, 0)).awaitResult()
                    val mlRects = extractMlRects(text, crop, topRatio)
                    crop.recycle()
                    toBoxes(mlRects + outRects, scanArea)
                } else emptyList()
                rawFrames.add(tMs to boxes); onProgress(((tMs * 100L) / durMs).toInt().coerceIn(0, 100)); tMs += SAMPLE_STEP_MS
            }
        } finally { runCatching { r.release() }; runCatching { rec.close() } }
        rawFrames
    }

    private fun fillGrayFromImage(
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
                        if (yv >= 155) bright++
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
                    if (yv >= 155) bright++
                    px[off + ox] = (0xFF shl 24) or (yv shl 16) or (yv shl 8) or yv
                }
            }
        }
        return bright
    }

    private fun findOutlinedRects(px: IntArray, w: Int, h: Int, topRatio: Float, scanArea: ScanArea): List<FloatArray> {
        if (w < 32 || h < 32) return emptyList()
        val hRatio = 1f - topRatio
        val rad = (w * 0.022f).toInt().coerceIn(6, 18)
        val strideX = if (w > 700) 2 else 1
        val cols = 48; val rows = 24; val gridSize = rows * cols
        val gridCnt = IntArray(gridSize)
        val gridMinX = IntArray(gridSize) { w }
        val gridMaxX = IntArray(gridSize) { -1 }
        val gridMinY = IntArray(gridSize) { h }
        val gridMaxY = IntArray(gridSize) { -1 }

        val minNormY = if (scanArea == ScanArea.BOTTOM_HALF) 0.63f else 0.06f
        val sy1 = (((minNormY - topRatio) / hRatio) * h).toInt().coerceIn(0, h - 1)
        val sy2 = (((0.95f - topRatio) / hRatio) * h).toInt().coerceIn(sy1 + 1, h)
        val sx1 = (w * 0.06f).toInt().coerceIn(0, w - 1)
        val sx2 = (w * 0.94f).toInt().coerceIn(sx1 + 1, w)

        var y = sy1
        while (y < sy2) {
            val rIdx = ((y * rows) / h).coerceIn(0, rows - 1)
            val rowOff = y * w
            var x = sx1
            while (x < sx2) {
                if ((px[rowOff + x] and 0xFF) >= 220) {
                    var hasL = false; var hasR = false
                    val xl0 = max(0, x - rad); val xr1 = min(w - 1, x + rad)
                    for (tx in (x - 1) downTo xl0) { if ((px[rowOff + tx] and 0xFF) <= 36) { hasL = true; break } }
                    if (hasL) {
                        for (tx in (x + 1)..xr1) { if ((px[rowOff + tx] and 0xFF) <= 36) { hasR = true; break } }
                    }
                    var ok = hasL && hasR
                    if (!ok) {
                        var hasU = false; var hasD = false
                        val yu0 = max(0, y - rad); val yd1 = min(h - 1, y + rad)
                        for (ty in (y - 1) downTo yu0) { if ((px[ty * w + x] and 0xFF) <= 36) { hasU = true; break } }
                        if (hasU) {
                            for (ty in (y + 1)..yd1) { if ((px[ty * w + x] and 0xFF) <= 36) { hasD = true; break } }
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
                x += strideX
            }
            y += 2
        }

        val visited = BooleanArray(gridSize)
        val q = IntArray(gridSize)
        val minHits = if (strideX == 1) max(10, (24 * w) / 1080) else max(8, (18 * w) / 1080)
        val maxSpanY = ((0.082f / hRatio) * h).toInt().coerceAtLeast(10)
        val padX = 0.044f; val padY = 0.010f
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
                            val candMinY = min(minY, gridMinY[nb])
                            val candMaxY = max(maxY, gridMaxY[nb])
                            if ((candMaxY - candMinY) <= maxSpanY) {
                                visited[nb] = true
                                q[qTail++] = nb
                            }
                        }
                    }
                }
            }
            if (hits >= minHits && maxX > minX && maxY > minY) {
                val ln = minX.toFloat() / w; val rn = maxX.toFloat() / w
                val bh = ((maxY - minY).toFloat() / h) * hRatio
                val bw = rn - ln
                if (bh in 0.015f..0.082f && bw in 0.015f..0.82f && bw >= bh * 0.35f &&
                    (scanArea == ScanArea.FULL_SCREEN || (ln < 0.72f && rn > 0.28f))) {
                    if (isTextLikeCluster(px, w, h, minX, maxX, minY, maxY, bw)) {
                        val l = (ln - padX).coerceIn(0f, 1f); val r = (rn + padX).coerceIn(0f, 1f)
                        val t = (topRatio + (minY.toFloat() / h) * hRatio - padY).coerceIn(0f, 1f)
                        val bt = (topRatio + (maxY.toFloat() / h) * hRatio + padY).coerceIn(0f, 1f)
                        if (r > l && bt > t) out.add(floatArrayOf(l, t, r, bt))
                    }
                }
            }
        }
        return out
    }

    private fun isTextLikeCluster(
        px: IntArray, w: Int, h: Int, minX: Int, maxX: Int, minY: Int, maxY: Int, bw: Float
    ): Boolean {
        val x0 = max(0, minX - 4); val x1 = min(w - 1, maxX + 4)
        val ch = max(1, maxY - minY)
        val stepD = max(2, (w * 3) / 540)
        var maxLum = 0; var minLum = 255
        var brightCnt = 0; var darkCnt = 0; var totalSamples = 0
        var goodRows = 0; var sharpEdges = 0
        val minCross = if (bw >= 0.06f) 4 else 2

        for (stepIdx in 0..4) {
            val sy = (minY + (ch * (20 + stepIdx * 15)) / 100).coerceIn(0, h - 1)
            val rowOff = sy * w
            var inBright = false
            var cross = 0
            for (x in x0..x1) {
                val lum = px[rowOff + x] and 0xFF
                totalSamples++
                if (lum > maxLum) maxLum = lum
                if (lum < minLum) minLum = lum
                if (lum >= 220) brightCnt++
                if (lum <= 36) darkCnt++
                if (!inBright && lum >= 205) { inBright = true; cross++ }
                else if (inBright && lum <= 80) { inBright = false; cross++ }
                if (x + stepD <= x1) {
                    val lum2 = px[rowOff + x + stepD] and 0xFF
                    if ((lum >= 220 && lum2 <= 38) || (lum <= 38 && lum2 >= 220)) sharpEdges++
                }
            }
            if (cross >= minCross) goodRows++
        }

        if (maxLum < 232 || minLum > 34 || darkCnt < 4 || totalSamples <= 0) return false
        val brightFrac = brightCnt.toFloat() / totalSamples
        if (brightFrac < 0.04f) return false
        return goodRows >= 2 && sharpEdges >= 4
    }

    private fun hasCleanContrast(bmp: Bitmap, b: Rect): Boolean {
        val l = b.left.coerceIn(0, bmp.width - 1); val r = b.right.coerceIn(l + 1, bmp.width)
        val t = b.top.coerceIn(0, bmp.height - 1); val bt = b.bottom.coerceIn(t + 1, bmp.height)
        val sx = max(1, (r - l) / 20); val sy = max(1, (bt - t) / 10)
        var minL = 255; var maxL = 0; var y = t
        while (y < bt) {
            var x = l
            while (x < r) { val p = bmp.getPixel(x, y) and 0xFF; if (p < minL) minL = p; if (p > maxL) maxL = p; x += sx }
            y += sy
        }
        return maxL >= 185 && (maxL - minL) >= 95
    }

    private fun extractMlRects(text: Text, bmp: Bitmap, topRatio: Float): List<FloatArray> {
        val w = bmp.width; val h = bmp.height; if (w <= 0 || h <= 0) return emptyList()
        val padX = 0.044f; val padY = 0.010f; val hRatio = 1f - topRatio; val rects = mutableListOf<FloatArray>()
        for (block in text.textBlocks) {
            for (line in block.lines) {
                val txt = line.text.trim()
                val alpha = txt.count { it.isLetterOrDigit() }
                if (alpha < 1 || txt.startsWith("@") || txt.startsWith("#")) continue
                val b = line.boundingBox ?: continue
                val bh = (b.height().toFloat() / h) * hRatio
                if (bh > 0.095f || bh < 0.008f) continue
                if (alpha == 1 && (txt !in listOf("A", "I", "a") || bh < 0.022f)) continue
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
        val list = rects.sortedWith(compareBy({ it[1] }, { it[0] })).map { it.copyOf() }.toMutableList()
        var changed = true
        while (changed) {
            changed = false
            val next = mutableListOf<FloatArray>()
            for (curr in list) {
                var merged = false
                for (prev in next) {
                    val vOv = min(prev[3], curr[3]) - max(prev[1], curr[1])
                    val minH = min(prev[3] - prev[1], curr[3] - curr[1]).coerceAtLeast(0.001f)
                    val hOv = min(prev[2], curr[2]) - max(prev[0], curr[0])
                    val minW = min(prev[2] - prev[0], curr[2] - curr[0]).coerceAtLeast(0.001f)
                    val unionH = max(prev[3], curr[3]) - min(prev[1], curr[1])
                    val sameWordOverlap = (vOv / minH > 0.60f) && (hOv / minW > 0.25f) && (unionH <= 0.115f)
                    val sideBySideLine = (vOv / minH > 0.65f) && (unionH <= 0.105f) && (max(prev[0], curr[0]) <= min(prev[2], curr[2]) + 0.12f)
                    if (sameWordOverlap || sideBySideLine) {
                        prev[0] = min(prev[0], curr[0]); prev[1] = min(prev[1], curr[1])
                        prev[2] = max(prev[2], curr[2]); prev[3] = max(prev[3], curr[3])
                        merged = true; changed = true; break
                    }
                }
                if (!merged) next.add(curr)
            }
            list.clear(); list.addAll(next)
        }
        return list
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
        val expanded = MutableList(smoothed.size) { idx ->
            val rawExpanded = smoothed[idx].map { base ->
                var l = base.left; var b = base.bottom; var r = base.right; var t = base.top
                val bh = (t - b).coerceAtLeast(0.001f); val bw = (r - l).coerceAtLeast(0.001f)
                for (j in max(0, idx - 2)..min(smoothed.size - 1, idx + 2)) {
                    for (o in smoothed[j]) {
                        val minH = min(bh, (o.top - o.bottom).coerceAtLeast(0.001f))
                        val minW = min(bw, (o.right - o.left).coerceAtLeast(0.001f))
                        val unionH = max(t, o.top) - min(b, o.bottom)
                        if (unionH <= 0.105f && (min(t, o.top) - max(b, o.bottom)) / minH > 0.65f && (min(r, o.right) - max(l, o.left)) / minW > 0.25f) {
                            l = min(l, o.left); b = min(b, o.bottom); r = max(r, o.right); t = max(t, o.top)
                        }
                    }
                }
                floatArrayOf(l, (1f - t).coerceIn(0f, 1f), r, (1f - b).coerceIn(0f, 1f))
            }
            mergeRects(rawExpanded).take(MAX_BOXES).map {
                GlBox(it[0], (1f - it[3]).coerceIn(0f, 1f), it[2], (1f - it[1]).coerceIn(0f, 1f))
            }
        }
        val out = mutableListOf<TimedBoxes>()
        var prevEnd = 0L
        for (idx in rawFrames.indices) {
            val boxes = expanded[idx]
            if (boxes.isEmpty()) continue
            val timeMs = rawFrames[idx].first
            val prevEmpty = (idx == 0) || expanded[idx - 1].isEmpty()
            val nextEmpty = (idx == expanded.lastIndex) || expanded[idx + 1].isEmpty()
            var s = if (prevEmpty) max(0L, timeMs - PRE_ROLL_MS) else (rawFrames[idx - 1].first + timeMs) / 2L
            if (s < prevEnd) s = prevEnd
            val e = if (idx >= expanded.lastIndex - 1) timeMs + 300L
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