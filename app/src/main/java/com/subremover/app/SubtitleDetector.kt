package com.subremover.app

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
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

object SubtitleDetector {

    private const val SAMPLE_STEP_MS = 120L
    private const val ROI_TOP_RATIO = 0.60f
    private const val ROI_HEIGHT_RATIO = 0.40f
    private const val MAX_BOXES_PER_FRAME = 12

    suspend fun detectSubtitles(
        context: Context,
        videoUri: Uri,
        language: SubtitleLanguage,
        onProgress: (Int) -> Unit
    ): List<TimedBoxes> = withContext(Dispatchers.Default) {
        val recognizer: TextRecognizer = when (language) {
            SubtitleLanguage.ENGLISH -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            SubtitleLanguage.HINDI -> TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())
        }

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
                val frame = retriever.getFrameAtTime(
                    tMs * 1000L,
                    MediaMetadataRetriever.OPTION_CLOSEST
                )

                val boxes = if (frame != null) {
                    val detected = detectOnBottomRoi(frame, recognizer)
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

    private suspend fun detectOnBottomRoi(
        fullFrame: Bitmap,
        recognizer: TextRecognizer
    ): List<GlBox> {
        val fullW = fullFrame.width
        val fullH = fullFrame.height
        if (fullW <= 0 || fullH <= 0) return emptyList()

        val roiTopPx = (fullH * ROI_TOP_RATIO).toInt().coerceIn(0, fullH - 1)
        val roiH = (fullH - roiTopPx).coerceAtLeast(1)
        val roiCrop = Bitmap.createBitmap(fullFrame, 0, roiTopPx, fullW, roiH)

        val targetW = min(roiCrop.width, 1280)
        val targetH = max(1, (roiCrop.height * (targetW.toFloat() / roiCrop.width)).toInt())
        val scaledRoi = if (targetW < roiCrop.width) {
            Bitmap.createScaledBitmap(roiCrop, targetW, targetH, true).also {
                roiCrop.recycle()
            }
        } else {
            roiCrop
        }

        return try {
            val image = InputImage.fromBitmap(scaledRoi, 0)
            val result = recognizer.process(image).awaitResult()
            extractLineGlBoxes(result, scaledRoi.width, scaledRoi.height)
        } catch (_: Exception) {
            emptyList()
        } finally {
            scaledRoi.recycle()
        }
    }

    private fun extractLineGlBoxes(
        text: Text,
        roiW: Int,
        roiH: Int
    ): List<GlBox> {
        if (roiW <= 0 || roiH <= 0) return emptyList()

        val padX = 0.040f
        val padY = 0.020f
        val normRects = mutableListOf<FloatArray>()

        for (block in text.textBlocks) {
            for (line in block.lines) {
                val b = line.boundingBox ?: continue
                val l = (b.left.toFloat() / roiW - padX).coerceIn(0f, 1f)
                val r = (b.right.toFloat() / roiW + padX).coerceIn(0f, 1f)
                val t = (ROI_TOP_RATIO + (b.top.toFloat() / roiH) * ROI_HEIGHT_RATIO - padY).coerceIn(0f, 1f)
                val bt = (ROI_TOP_RATIO + (b.bottom.toFloat() / roiH) * ROI_HEIGHT_RATIO + padY).coerceIn(0f, 1f)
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
        for (i in 1 until smoothed.size - 1) {
            if (smoothed[i].isEmpty() && smoothed[i - 1].isNotEmpty() && smoothed[i + 1].isNotEmpty()) {
                smoothed[i] = smoothed[i - 1]
            }
        }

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
                    val from = max(0, idx - 2)
                    val to = min(smoothed.size - 1, idx + 2)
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
                TimedBoxes(
                    startMs = max(0L, timeMs - halfStep),
                    endMs = timeMs + SAMPLE_STEP_MS + halfStep,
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