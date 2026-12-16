package com.subremover.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.opengl.GLES20
import android.opengl.GLUtils
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import kotlin.math.max
import kotlin.math.min

enum class NamePosition { AUTO, LEFT, RIGHT, UP, DOWN }

@androidx.annotation.OptIn(UnstableApi::class)
class SubtitleRemovalEffect(
    private val timeline: List<TimedBoxes>,
    private val seamlessMode: Boolean,
    private val channelName: String = "",
    private val nameDurationSec: Int = 5,
    private val namePosition: NamePosition = NamePosition.AUTO,
    private val videoDurationSec: Float = 0f
) : GlEffect {

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        return SubtitleShaderProgram(
            useHdr = useHdr,
            timeline = timeline,
            seamlessMode = seamlessMode,
            channelName = channelName.trim(),
            nameDurationSec = nameDurationSec.coerceIn(1, 60),
            namePosition = namePosition,
            videoDurationSec = videoDurationSec
        )
    }

    private class SubtitleShaderProgram(
        useHdr: Boolean,
        private val timeline: List<TimedBoxes>,
        private val seamlessMode: Boolean,
        channelName: String,
        private val nameDurationSec: Int,
        private val namePosition: NamePosition,
        private val videoDurationSec: Float
    ) : BaseGlShaderProgram(useHdr, 1) {

        private val glProgram: GlProgram
        private var textTexId = 0
        private var textBmpW = 1
        private var textBmpH = 1
        private var hasTextOverlay = false
        private var inputWidth = 1
        private var inputHeight = 1
        private var hintIdx = 0

        init {
            if (channelName.isNotEmpty()) {
                val created = runCatching { createTextTexture(channelName) }.getOrNull()
                if (created != null && created.first != 0) {
                    textTexId = created.first
                    textBmpW = created.second
                    textBmpH = created.third
                    hasTextOverlay = true
                }
            }
            try {
                glProgram = if (hasTextOverlay) {
                    GlProgram(VERTEX_SHADER, FRAGMENT_SHADER_WITH_TEXT)
                } else {
                    GlProgram(VERTEX_SHADER, FRAGMENT_SHADER)
                }
            } catch (e: GlUtil.GlException) {
                if (textTexId != 0) GLES20.glDeleteTextures(1, intArrayOf(textTexId), 0)
                throw VideoFrameProcessingException(e)
            }
        }

        private fun createTextTexture(text: String): Triple<Int, Int, Int> {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(215, 255, 255, 255)
                textSize = 44f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                setShadowLayer(4f, 1.5f, 1.5f, Color.argb(180, 0, 0, 0))
            }
            val pad = 16
            val textW = paint.measureText(text).toInt().coerceAtLeast(1)
            val fm = paint.fontMetrics
            val textH = (fm.descent - fm.ascent).toInt().coerceAtLeast(1)
            val bmpW = textW + pad * 2
            val bmpH = textH + pad * 2
            val bmp = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            canvas.drawColor(Color.TRANSPARENT)
            canvas.drawText(text, pad.toFloat(), pad - fm.ascent, paint)

            val texIds = IntArray(1)
            GLES20.glGenTextures(1, texIds, 0)
            val texId = texIds[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
            bmp.recycle()
            return Triple(texId, bmpW, bmpH)
        }

        override fun configure(inputWidth: Int, inputHeight: Int): Size {
            this.inputWidth = inputWidth
            this.inputHeight = inputHeight
            return Size(inputWidth, inputHeight)
        }

        override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
            val timeMs = presentationTimeUs / 1000L
            val activeBoxes = findBoxesForTime(timeMs)
            try {
                glProgram.use()
                glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                glProgram.setFloatsUniform("uTexSize", floatArrayOf(inputWidth.toFloat(), inputHeight.toFloat()))
                glProgram.setIntUniform("uSeamless", if (seamlessMode) 1 else 0)
                glProgram.setIntUniform("uBoxCount", activeBoxes.size.coerceAtMost(12))
                for (i in 0 until 12) {
                    val b = activeBoxes.getOrNull(i)
                    val arr = if (b != null) floatArrayOf(b.left, b.bottom, b.right, b.top) else floatArrayOf(0f, 0f, 0f, 0f)
                    glProgram.setFloatsUniform("uBox$i", arr)
                }

                if (hasTextOverlay) {
                    val (rect, alpha) = computeNameRectAndAlpha(presentationTimeUs / 1_000_000f)
                    glProgram.setSamplerTexIdUniform("uNameSampler", textTexId, 1)
                    glProgram.setFloatsUniform("uNameRect", rect)
                    glProgram.setFloatUniform("uNameAlpha", alpha)
                }

                glProgram.setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
                glProgram.bindAttributesAndUniforms()
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            } catch (e: GlUtil.GlException) {
                throw VideoFrameProcessingException(e)
            }
        }

        private fun computeNameRectAndAlpha(timeSec: Float): Pair<FloatArray, Float> {
            val slotLen = nameDurationSec.toFloat()
            val startDelay = if (videoDurationSec > 0f && videoDurationSec <= slotLen + 2.5f) 0.8f else 3.0f
            if (timeSec < startDelay) return floatArrayOf(0f, 0f, 0f, 0f) to 0f

            val targetPxH = (min(inputWidth, inputHeight) * 0.042f).coerceIn(22f, 96f)
            val bmpAspect = textBmpW.toFloat() / max(1, textBmpH).toFloat()
            var boxH = targetPxH / max(1, inputHeight).toFloat()
            var boxW = (targetPxH * bmpAspect) / max(1, inputWidth).toFloat()
            if (boxW > 0.72f) {
                val s = 0.72f / boxW
                boxW *= s
                boxH *= s
            }

            val m = 0.04f
            val localT = timeSec - startDelay
            val posSlot: NamePosition
            val alpha: Float

            if (namePosition == NamePosition.AUTO) {
                val cycleT = localT % (slotLen * 4f)
                val idx = (cycleT / slotLen).toInt().coerceIn(0, 3)
                val inSlotT = cycleT - idx * slotLen
                alpha = min(inSlotT / 0.35f, (slotLen - inSlotT) / 0.35f).coerceIn(0f, 1f)
                posSlot = when (idx) {
                    0 -> NamePosition.LEFT
                    1 -> NamePosition.UP
                    2 -> NamePosition.RIGHT
                    else -> NamePosition.DOWN
                }
            } else {
                if (localT > slotLen) return floatArrayOf(0f, 0f, 0f, 0f) to 0f
                alpha = min(localT / 0.35f, (slotLen - localT) / 0.35f).coerceIn(0f, 1f)
                posSlot = namePosition
            }

            val boxX: Float
            val boxY: Float
            when (posSlot) {
                NamePosition.LEFT -> {
                    boxX = m
                    boxY = (0.5f - boxH * 0.5f).coerceIn(m, 1f - m - boxH)
                }
                NamePosition.RIGHT -> {
                    boxX = (1f - m - boxW).coerceAtLeast(m)
                    boxY = (0.5f - boxH * 0.5f).coerceIn(m, 1f - m - boxH)
                }
                NamePosition.UP -> {
                    boxX = (0.5f - boxW * 0.5f).coerceIn(m, 1f - m - boxW)
                    boxY = (1f - m - boxH).coerceAtLeast(m)
                }
                else -> {
                    boxX = (0.5f - boxW * 0.5f).coerceIn(m, 1f - m - boxW)
                    boxY = m
                }
            }

            return floatArrayOf(boxX, boxY, boxW, boxH) to alpha
        }

        private fun findBoxesForTime(timeMs: Long): List<GlBox> {
            if (timeline.isEmpty()) return emptyList()
            if (hintIdx >= timeline.size || timeMs < timeline[hintIdx].startMs) hintIdx = 0
            while (hintIdx < timeline.size && timeline[hintIdx].endMs < timeMs) hintIdx++
            val combined = ArrayList<GlBox>(12)
            var idx = hintIdx
            while (idx < timeline.size) {
                val entry = timeline[idx]
                if (entry.startMs > timeMs) break
                if (timeMs in entry.startMs..entry.endMs) {
                    for (b in entry.boxes) {
                        if (combined.size < 12 && !combined.contains(b)) combined.add(b)
                    }
                }
                idx++
            }
            return combined
        }

        override fun release() {
            super.release()
            if (textTexId != 0) runCatching { GLES20.glDeleteTextures(1, intArrayOf(textTexId), 0) }
            try { glProgram.delete() } catch (e: GlUtil.GlException) { throw VideoFrameProcessingException(e) }
        }
    }

    companion object {
        private const val VERTEX_SHADER = """
            #version 100
            attribute vec4 aFramePosition;
            varying vec2 vTexSamplingCoord;
            void main() {
                gl_Position = aFramePosition;
                vTexSamplingCoord = vec2(aFramePosition.x * 0.5 + 0.5, aFramePosition.y * 0.5 + 0.5);
            }
        """

        private const val FRAGMENT_SHADER_BODY = """
            float evalBoxMask(vec2 uv, vec4 box) {
                if (uv.x < box.x || uv.x > box.z || uv.y < box.y || uv.y > box.w) return 0.0;
                vec2 feather = 8.0 / uTexSize;
                float mx = smoothstep(box.x, box.x + feather.x, uv.x) * (1.0 - smoothstep(box.z - feather.x, box.z, uv.x));
                float my = smoothstep(box.y, box.y + feather.y, uv.y) * (1.0 - smoothstep(box.w - feather.y, box.w, uv.y));
                return clamp(mx * my, 0.0, 1.0);
            }

            vec3 sampleSoftBlur(vec2 uv) {
                vec2 px = 7.0 / uTexSize;
                vec3 sum = texture2D(uTexSampler, uv).rgb * 0.20;
                sum += texture2D(uTexSampler, clamp(uv + vec2(px.x, 0.0), 0.0, 1.0)).rgb * 0.12;
                sum += texture2D(uTexSampler, clamp(uv - vec2(px.x, 0.0), 0.0, 1.0)).rgb * 0.12;
                sum += texture2D(uTexSampler, clamp(uv + vec2(0.0, px.y), 0.0, 1.0)).rgb * 0.12;
                sum += texture2D(uTexSampler, clamp(uv - vec2(0.0, px.y), 0.0, 1.0)).rgb * 0.12;
                sum += texture2D(uTexSampler, clamp(uv + vec2(px.x * 1.8, px.y * 1.8), 0.0, 1.0)).rgb * 0.08;
                sum += texture2D(uTexSampler, clamp(uv + vec2(-px.x * 1.8, px.y * 1.8), 0.0, 1.0)).rgb * 0.08;
                sum += texture2D(uTexSampler, clamp(uv + vec2(px.x * 1.8, -px.y * 1.8), 0.0, 1.0)).rgb * 0.08;
                sum += texture2D(uTexSampler, clamp(uv + vec2(-px.x * 1.8, -px.y * 1.8), 0.0, 1.0)).rgb * 0.08;
                return sum;
            }

            vec3 sampleSeamlessFill(vec2 uv, vec4 box) {
                vec2 px = 1.0 / uTexSize;
                float topY = min(1.0, box.w + px.y * 8.0);
                float botY = max(0.0, box.y - px.y * 8.0);
                float leftX = max(0.0, box.x - px.x * 8.0);
                float rightX = min(1.0, box.z + px.x * 8.0);

                vec3 topAvg = (
                    texture2D(uTexSampler, clamp(vec2(uv.x - px.x * 22.0, topY), 0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(uv.x,               topY), 0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(uv.x + px.x * 22.0, topY), 0.0, 1.0)).rgb
                ) / 3.0;

                vec3 botAvg = (
                    texture2D(uTexSampler, clamp(vec2(uv.x - px.x * 22.0, botY), 0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(uv.x,               botY), 0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(uv.x + px.x * 22.0, botY), 0.0, 1.0)).rgb
                ) / 3.0;

                vec3 leftAvg = (
                    texture2D(uTexSampler, clamp(vec2(leftX, uv.y - px.y * 10.0), 0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(leftX, uv.y),               0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(leftX, uv.y + px.y * 10.0), 0.0, 1.0)).rgb
                ) / 3.0;

                vec3 rightAvg = (
                    texture2D(uTexSampler, clamp(vec2(rightX, uv.y - px.y * 10.0), 0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(rightX, uv.y),               0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(rightX, uv.y + px.y * 10.0), 0.0, 1.0)).rgb
                ) / 3.0;

                float dxL = max(uv.x - box.x, 0.0) * uTexSize.x;
                float dxR = max(box.z - uv.x, 0.0) * uTexSize.x;
                float dyB = max(uv.y - box.y, 0.0) * uTexSize.y;
                float dyT = max(box.w - uv.y, 0.0) * uTexSize.y;

                float wL = 1.0 / (dxL * dxL + 20.0);
                float wR = 1.0 / (dxR * dxR + 20.0);
                float wB = 1.0 / (dyB * dyB + 20.0);
                float wT = 1.0 / (dyT * dyT + 20.0);

                vec3 diffused = (leftAvg * wL + rightAvg * wR + botAvg * wB + topAvg * wT) / (wL + wR + wB + wT);
                float grain = (fract(sin(dot(uv * uTexSize, vec2(12.9898, 78.233))) * 43758.5453) - 0.5) * 0.014;
                return clamp(diffused + grain, 0.0, 1.0);
            }

            vec3 computeSubRemovedRgb(vec2 uv, vec4 orig) {
                vec4 activeBox = vec4(0.0);
                float bestMask = 0.0;
                float m;

                if (uBoxCount > 0)  { m = evalBoxMask(uv, uBox0);  if (m > bestMask) { bestMask = m; activeBox = uBox0;  } }
                if (uBoxCount > 1)  { m = evalBoxMask(uv, uBox1);  if (m > bestMask) { bestMask = m; activeBox = uBox1;  } }
                if (uBoxCount > 2)  { m = evalBoxMask(uv, uBox2);  if (m > bestMask) { bestMask = m; activeBox = uBox2;  } }
                if (uBoxCount > 3)  { m = evalBoxMask(uv, uBox3);  if (m > bestMask) { bestMask = m; activeBox = uBox3;  } }
                if (uBoxCount > 4)  { m = evalBoxMask(uv, uBox4);  if (m > bestMask) { bestMask = m; activeBox = uBox4;  } }
                if (uBoxCount > 5)  { m = evalBoxMask(uv, uBox5);  if (m > bestMask) { bestMask = m; activeBox = uBox5;  } }
                if (uBoxCount > 6)  { m = evalBoxMask(uv, uBox6);  if (m > bestMask) { bestMask = m; activeBox = uBox6;  } }
                if (uBoxCount > 7)  { m = evalBoxMask(uv, uBox7);  if (m > bestMask) { bestMask = m; activeBox = uBox7;  } }
                if (uBoxCount > 8)  { m = evalBoxMask(uv, uBox8);  if (m > bestMask) { bestMask = m; activeBox = uBox8;  } }
                if (uBoxCount > 9)  { m = evalBoxMask(uv, uBox9);  if (m > bestMask) { bestMask = m; activeBox = uBox9;  } }
                if (uBoxCount > 10) { m = evalBoxMask(uv, uBox10); if (m > bestMask) { bestMask = m; activeBox = uBox10; } }
                if (uBoxCount > 11) { m = evalBoxMask(uv, uBox11); if (m > bestMask) { bestMask = m; activeBox = uBox11; } }

                if (bestMask <= 0.001) return orig.rgb;
                vec3 replaced = (uSeamless == 1) ? sampleSeamlessFill(uv, activeBox) : sampleSoftBlur(uv);
                return mix(orig.rgb, replaced, bestMask);
            }
        """

        private const val FRAGMENT_SHADER = """
            #version 100
            precision highp float;
            uniform sampler2D uTexSampler;
            uniform vec2 uTexSize;
            uniform int uSeamless;
            uniform int uBoxCount;
            uniform vec4 uBox0;  uniform vec4 uBox1;  uniform vec4 uBox2;  uniform vec4 uBox3;
            uniform vec4 uBox4;  uniform vec4 uBox5;  uniform vec4 uBox6;  uniform vec4 uBox7;
            uniform vec4 uBox8;  uniform vec4 uBox9;  uniform vec4 uBox10; uniform vec4 uBox11;
            varying vec2 vTexSamplingCoord;
            $FRAGMENT_SHADER_BODY
            void main() {
                vec2 uv = vTexSamplingCoord;
                vec4 orig = texture2D(uTexSampler, uv);
                gl_FragColor = vec4(computeSubRemovedRgb(uv, orig), orig.a);
            }
        """

        private const val FRAGMENT_SHADER_WITH_TEXT = """
            #version 100
            precision highp float;
            uniform sampler2D uTexSampler;
            uniform sampler2D uNameSampler;
            uniform vec4 uNameRect;
            uniform float uNameAlpha;
            uniform vec2 uTexSize;
            uniform int uSeamless;
            uniform int uBoxCount;
            uniform vec4 uBox0;  uniform vec4 uBox1;  uniform vec4 uBox2;  uniform vec4 uBox3;
            uniform vec4 uBox4;  uniform vec4 uBox5;  uniform vec4 uBox6;  uniform vec4 uBox7;
            uniform vec4 uBox8;  uniform vec4 uBox9;  uniform vec4 uBox10; uniform vec4 uBox11;
            varying vec2 vTexSamplingCoord;
            $FRAGMENT_SHADER_BODY
            void main() {
                vec2 uv = vTexSamplingCoord;
                vec4 orig = texture2D(uTexSampler, uv);
                vec3 baseRgb = computeSubRemovedRgb(uv, orig);

                if (uNameAlpha > 0.001 &&
                    uv.x >= uNameRect.x && uv.x <= uNameRect.x + uNameRect.z &&
                    uv.y >= uNameRect.y && uv.y <= uNameRect.y + uNameRect.w) {
                    vec2 tUv = vec2(
                        (uv.x - uNameRect.x) / uNameRect.z,
                        1.0 - (uv.y - uNameRect.y) / uNameRect.w
                    );
                    vec4 tx = texture2D(uNameSampler, clamp(tUv, 0.0, 1.0));
                    baseRgb = baseRgb * (1.0 - tx.a * uNameAlpha) + tx.rgb * uNameAlpha;
                }

                gl_FragColor = vec4(baseRgb, orig.a);
            }
        """
    }
}