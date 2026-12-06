package com.subremover.app

import android.content.Context
import android.graphics.Bitmap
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max
import kotlin.math.min

data class GlBox(
    val left: Float,
    val bottom: Float,
    val right: Float,
    val top: Float
)

data class TimedBoxes(
    val startMs: Long,
    val endMs: Long,
    val boxes: List<GlBox>
)

enum class SubtitleLanguage {
    ENGLISH,
    HINDI
}

enum class ScanArea {
    BOTTOM_HALF,
    FULL_SCREEN
}

object SubtitleDetector {

    private const val SAMPLE_STEP_MS = 65L
    private const val PRE_ROLL_MS = 120L
    private const val POST_ROLL_MS = 120L
    private const val MAX_GAP_BRIDGE_FRAMES = 3
    private const val MAX_BOXES_PER_FRAME = 12

    suspend fun detectSubtitles(
        context: Context,
        videoUri: Uri,
        language: SubtitleLanguage,
        scanArea: ScanArea,
        onProgress: (Int) -> Unit
    ): List<TimedBoxes> = withContext(Dispatchers.Default) {
        val recognizer: TextRecognizer = when (language) {
            SubtitleLanguage.ENGLISH -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            SubtitleLanguage.HINDI -> TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())
        }

        val roiTopRatio = if (scanArea == ScanArea.BOTTOM_HALF) 0.50f else 0.0f
        val roiHeightRatio = 1.0f - roiTopRatio

        val retriever = MediaMetadataRetriever()
        val rawFrames = mutableListOf<Pair<Long, List<GlBox>>>()

        try {
            retriever.setDataSource(context, videoUri)
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L

            if (durationMs <= 0L) return@withContext emptyList()

            val totalSteps = max(1L, durationMs / SAMPLE_STEP_MS)
            var stepIndex = 0L
            var tMs = 0L

            while (tMs <= durationMs) {
                coroutineContext.ensureActive()

                val frame = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    retriever.getScaledFrameAtTime(
                        tMs * 1000L,
                        MediaMetadataRetriever.OPTION_CLOSEST,
                        1280,
                        1280
                    )
                } else {
                    retriever.getFrameAtTime(
                        tMs * 1000L,
                        MediaMetadataRetriever.OPTION_CLOSEST
                    )
                }

                val boxes = if (frame != null) {
                    val detected = detectOnRoi(frame, recognizer, roiTopRatio, roiHeightRatio)
                    frame.recycle()
                    detected
                } else {
                    emptyList()
                }

                rawFrames.add(tMs to boxes)
                stepIndex++
                val pct = ((stepIndex * 100L) / totalSteps).toInt().coerceIn(0, 100)
                onProgress(pct)
                tMs += SAMPLE_STEP_MS
            }
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
            }
            recognizer.close()
        }

        buildSmoothedTimeline(rawFrames)
    }

    private suspend fun detectOnRoi(
        fullFrame: Bitmap,
        recognizer: TextRecognizer,
        roiTopRatio: Float,
        roiHeightRatio: Float
    ): List<GlBox> {
        val fullW = fullFrame.width
        val fullH = fullFrame.height
        if (fullW <= 0 || fullH <= 0) return emptyList()

        val roiBitmap = if (roiTopRatio > 0f) {
            val roiTopPx = (fullH * roiTopRatio).toInt().coerceIn(0, fullH - 1)
            val roiH = (fullH - roiTopPx).coerceAtLeast(1)
            Bitmap.createBitmap(fullFrame, 0, roiTopPx, fullW, roiH)
        } else {
            fullFrame
        }

        return try {
            val image = InputImage.fromBitmap(roiBitmap, 0)
            val result = recognizer.process(image).awaitResult()
            extractLineGlBoxes(result, roiBitmap.width, roiBitmap.height, roiTopRatio, roiHeightRatio)
        } catch (_: Exception) {
            emptyList()
        } finally {
            if (roiBitmap !== fullFrame) {
                roiBitmap.recycle()
            }
        }
    }

    private fun extractLineGlBoxes(
        text: Text,
        roiW: Int,
        roiH: Int,
        roiTopRatio: Float,
        roiHeightRatio: Float
    ): List<GlBox> {
        if (roiW <= 0 || roiH <= 0) return emptyList()

        // Generous safety bounds; shader hugs only actual text strokes inside
        val padX = 0.045f
        val padY = 0.022f
        val normRects = mutableListOf<FloatArray>()

        for (block in text.textBlocks) {
            for (line in block.lines) {
                val b = line.boundingBox ?: continue
                val l = (b.left.toFloat() / roiW - padX).coerceIn(0f, 1f)
                val r = (b.right.toFloat() / roiW + padX).coerceIn(0f, 1f)
                val t = (roiTopRatio + (b.top.toFloat() / roiH) * roiHeightRatio - padY).coerceIn(0f, 1f)
                val bt = (roiTopRatio + (b.bottom.toFloat() / roiH) * roiHeightRatio + padY).coerceIn(0f, 1f)
                if (r > l && bt > t) {
                    normRects.add(floatArrayOf(l, t, r, bt))
                }
            }
        }

        val merged = mergeAdjacentRects(normRects)
        return merged.take(MAX_BOXES_PER_FRAME).map { rect ->
            GlBox(
                left = rect[0],
                bottom = (1f - rect[3]).coerceIn(0f, 1f),
                right = rect[2],
                top = (1f - rect[1]).coerceIn(0f, 1f)
            )
        }
    }

    private fun mergeAdjacentRects(rects: List<FloatArray>): List<FloatArray> {
        if (rects.size <= 1) return rects
        val sorted = rects.sortedWith(compareBy({ it[1] }, { it[0] }))
        val result = mutableListOf<FloatArray>()

        for (curr in sorted) {
            var mergedIntoExisting = false
            for (i in result.indices) {
                val prev = result[i]
                val verticalOverlap = min(prev[3], curr[3]) - max(prev[1], curr[1])
                val minH = min(prev[3] - prev[1], curr[3] - curr[1]).coerceAtLeast(0.001f)
                val horizGap = curr[0] - prev[2]

                if (verticalOverlap / minH > 0.35f && horizGap in -0.05f..0.04f) {
                    prev[0] = min(prev[0], curr[0])
                    prev[1] = min(prev[1], curr[1])
                    prev[2] = max(prev[2], curr[2])
                    prev[3] = max(prev[3], curr[3])
                    mergedIntoExisting = true
                    break
                }
            }
            if (!mergedIntoExisting) {
                result.add(curr.copyOf())
            }
        }
        return result
    }

    private fun buildSmoothedTimeline(
        rawFrames: List<Pair<Long, List<GlBox>>>
    ): List<TimedBoxes> {
        if (rawFrames.isEmpty()) return emptyList()

        val smoothed = rawFrames.map { it.second }.toMutableList()

        // Bridge short OCR gaps up to MAX_GAP_BRIDGE_FRAMES
        var i = 0
        while (i < smoothed.size) {
            if (smoothed[i].isNotEmpty()) {
                var gapEnd = i + 1
                while (gapEnd < smoothed.size && smoothed[gapEnd].isEmpty() && (gapEnd - i) <= MAX_GAP_BRIDGE_FRAMES) {
                    gapEnd++
                }
                if (gapEnd < smoothed.size && smoothed[gapEnd].isNotEmpty() && gapEnd > i + 1) {
                    for (k in (i + 1) until gapEnd) {
                        smoothed[k] = smoothed[i]
                    }
                }
            }
            i++
        }

        // Union overlapping boxes across +-3 nearby frames
        val expanded = MutableList(smoothed.size) { idx ->
            val current = smoothed[idx]
            if (current.isEmpty()) {
                emptyList()
            } else {
                current.map { base ->
                    var l = base.left
                    var b = base.bottom
                    var r = base.right
                    var t = base.top
                    val from = max(0, idx - 3)
                    val to = min(smoothed.size - 1, idx + 3)
                    for (j in from..to) {
                        for (other in smoothed[j]) {
                            val vOverlap = min(t, other.top) - max(b, other.bottom)
                            val hOverlap = min(r, other.right) - max(l, other.left)
                            if (vOverlap > 0f && hOverlap > -0.05f) {
                                l = min(l, other.left)
                                b = min(b, other.bottom)
                                r = max(r, other.right)
                                t = max(t, other.top)
                            }
                        }
                    }
                    GlBox(l, b, r, t)
                }
            }
        }

        val halfStep = SAMPLE_STEP_MS / 2L
        return rawFrames.mapIndexedNotNull { idx, (timeMs, _) ->
            val boxes = expanded[idx]
            if (boxes.isEmpty()) {
                null
            } else {
                val prevEmpty = (idx == 0) || expanded[idx - 1].isEmpty()
                val nextEmpty = (idx == expanded.lastIndex) || expanded[idx + 1].isEmpty()
                val startPad = if (prevEmpty) PRE_ROLL_MS else halfStep
                val endPad = if (nextEmpty) POST_ROLL_MS else (SAMPLE_STEP_MS + halfStep)

                TimedBoxes(
                    startMs = max(0L, timeMs - startPad),
                    endMs = timeMs + endPad,
                    boxes = boxes
                )
            }
        }
    }

    private suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { result ->
            if (cont.isActive) cont.resume(result)
        }
        addOnFailureListener { e ->
            if (cont.isActive) cont.resumeWithException(e)
        }
    }
}