package com.subremover.app

import android.content.Context
import android.graphics.*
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

@androidx.annotation.OptIn(UnstableApi::class)
class SubtitleRemovalEffect(
    private val timeline: List<TimedBoxes>,
    private val seamlessMode: Boolean,
    private val channelName: String = "",
    private val totalDurationSec: Float = 10f
) : GlEffect {

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        return SubtitleShaderProgram(useHdr, timeline, seamlessMode, channelName.trim(), totalDurationSec)
    }

    private class SubtitleShaderProgram(
        useHdr: Boolean,
        private val timeline: List<TimedBoxes>,
        private val seamlessMode: Boolean,
        private val channelName: String,
        private val totalDurationSec: Float
    ) : BaseGlShaderProgram(useHdr, 1) {

        private val glProgram: GlProgram
        private var inputWidth = 1
        private var inputHeight = 1
        private var hintIdx = 0
        private var watermarkTexId = 0

        private val activeBoxes = ArrayList<GlBox>(12)
        private val texSizeArr = FloatArray(2)
        private val bandYArr = FloatArray(2)
        private val boxArrs = Array(12) { FloatArray(4) }

        init {
            try {
                glProgram = GlProgram(VERTEX_SHADER, FRAGMENT_SHADER)
                if (channelName.isNotEmpty()) watermarkTexId = createWatermarkTexture(channelName)
            } catch (e: GlUtil.GlException) {
                throw VideoFrameProcessingException(e)
            }
        }

        private fun createWatermarkTexture(text: String): Int {
            val bmp = Bitmap.createBitmap(2048, 256, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            val flags = Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG
            val fillPaint = Paint(flags).apply {
                color = Color.argb(242, 255, 255, 255)
                typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
                textAlign = Paint.Align.CENTER
                textSize = 180f
                setShadowLayer(10f, 0f, 4f, Color.argb(180, 0, 0, 0))
            }
            while (fillPaint.measureText(text) > 1820f && fillPaint.textSize > 48f) fillPaint.textSize -= 6f
            val strokePaint = Paint(fillPaint).apply {
                style = Paint.Style.STROKE
                strokeWidth = (fillPaint.textSize * 0.14f).coerceIn(10f, 24f)
                strokeJoin = Paint.Join.ROUND
                strokeCap = Paint.Cap.ROUND
                color = Color.argb(235, 0, 0, 0)
                clearShadowLayer()
            }
            val fm = fillPaint.fontMetrics
            val cy = 128f - (fm.ascent + fm.descent) * 0.5f
            canvas.drawText(text, 1024f, cy, strokePaint)
            canvas.drawText(text, 1024f, cy, fillPaint)

            val texIds = IntArray(1)
            GLES20.glGenTextures(1, texIds, 0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texIds[0])
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
            GLES20.glGenerateMipmap(GLES20.GL_TEXTURE_2D)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR_MIPMAP_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            bmp.recycle()
            return texIds[0]
        }

        override fun configure(inputWidth: Int, inputHeight: Int): Size {
            this.inputWidth = inputWidth; this.inputHeight = inputHeight
            texSizeArr[0] = inputWidth.toFloat(); texSizeArr[1] = inputHeight.toFloat()
            return Size(inputWidth, inputHeight)
        }

        override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
            fillBoxesForTime(presentationTimeUs / 1000L)
            val count = activeBoxes.size.coerceAtMost(12)
            var minY = 1f; var maxY = 0f
            for (i in 0 until count) {
                val b = activeBoxes[i]
                if (b.bottom < minY) minY = b.bottom
                if (b.top > maxY) maxY = b.top
                val arr = boxArrs[i]
                arr[0] = b.left; arr[1] = b.bottom; arr[2] = b.right; arr[3] = b.top
            }
            val padY = 18f / inputHeight.coerceAtLeast(1)
            bandYArr[0] = (minY - padY).coerceIn(0f, 1f)
            bandYArr[1] = (maxY + padY).coerceIn(0f, 1f)

            val timeSec = presentationTimeUs / 1_000_000.0f
            val startSec = if (totalDurationSec > 4f) 3f else 0f
            val wmActive = watermarkTexId != 0 && timeSec >= startSec

            try {
                glProgram.use()
                glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                glProgram.setSamplerTexIdUniform("uWmSampler", if (watermarkTexId != 0) watermarkTexId else inputTexId, 1)
                glProgram.setIntUniform("uHasWm", if (wmActive) 1 else 0)
                glProgram.setFloatUniform("uTimeSec", timeSec)
                glProgram.setFloatUniform("uTotalSec", totalDurationSec.coerceAtLeast(1f))
                glProgram.setFloatsUniform("uTexSize", texSizeArr)
                glProgram.setFloatsUniform("uBandY", bandYArr)
                glProgram.setIntUniform("uSeamless", if (seamlessMode) 1 else 0)
                glProgram.setIntUniform("uBoxCount", count)
                for (i in 0 until count) glProgram.setFloatsUniform("uBox$i", boxArrs[i])
                glProgram.setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
                glProgram.bindAttributesAndUniforms()
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            } catch (e: GlUtil.GlException) {
                throw VideoFrameProcessingException(e)
            }
        }

        private fun fillBoxesForTime(timeMs: Long) {
            activeBoxes.clear()
            if (timeline.isEmpty()) return
            if (hintIdx >= timeline.size || timeMs < timeline[hintIdx].startMs) hintIdx = 0
            while (hintIdx < timeline.size && timeline[hintIdx].endMs <= timeMs) hintIdx++
            if (hintIdx < timeline.size) {
                val entry = timeline[hintIdx]
                if (timeMs >= entry.startMs && timeMs < entry.endMs) {
                    for (b in entry.boxes) if (activeBoxes.size < 12) activeBoxes.add(b)
                }
            }
        }

        override fun release() {
            super.release()
            if (watermarkTexId != 0) { GLES20.glDeleteTextures(1, intArrayOf(watermarkTexId), 0); watermarkTexId = 0 }
            try { glProgram.delete() } catch (e: GlUtil.GlException) { throw VideoFrameProcessingException(e) }
        }
    }

    companion object {
        private const val VERTEX_SHADER = """
            #version 100
            attribute vec4 aFramePosition;
            varying vec2 vTexSamplingCoord;
            void main() { gl_Position = aFramePosition; vTexSamplingCoord = vec2(aFramePosition.x * 0.5 + 0.5, aFramePosition.y * 0.5 + 0.5); }
        """

        private const val FRAGMENT_SHADER = """
            #version 100
            precision highp float;
            uniform sampler2D uTexSampler;
            uniform sampler2D uWmSampler;
            uniform int uHasWm;
            uniform float uTimeSec;
            uniform float uTotalSec;
            uniform vec2 uTexSize;
            uniform vec2 uBandY;
            uniform int uSeamless;
            uniform int uBoxCount;
            uniform vec4 uBox0; uniform vec4 uBox1; uniform vec4 uBox2; uniform vec4 uBox3;
            uniform vec4 uBox4; uniform vec4 uBox5; uniform vec4 uBox6; uniform vec4 uBox7;
            uniform vec4 uBox8; uniform vec4 uBox9; uniform vec4 uBox10; uniform vec4 uBox11;
            varying vec2 vTexSamplingCoord;

            float evalBoxMask(vec2 uv, vec4 box) {
                vec2 pad = 16.0 / uTexSize;
                if (uv.x < box.x - pad.x || uv.x > box.z + pad.x || uv.y < box.y - pad.y || uv.y > box.w + pad.y) return 0.0;
                vec2 center = vec2((box.x + box.z) * 0.5, (box.y + box.w) * 0.5);
                vec2 halfSize = vec2((box.z - box.x) * 0.5, (box.w - box.y) * 0.5) * uTexSize;
                float r = clamp(min(halfSize.y, halfSize.x) * 0.45, 8.0, 20.0);
                vec2 inner = max(halfSize - vec2(r), vec2(1.0));
                float dist = length(max(abs((uv - center) * uTexSize) - inner, 0.0)) - r;
                return clamp(1.0 - smoothstep(-2.0, 15.5, dist), 0.0, 1.0);
            }

            vec3 sampleSoftBlur(vec2 uv) {
                vec2 px = 8.0 / uTexSize;
                vec3 s = texture2D(uTexSampler, uv).rgb * 0.20;
                s += texture2D(uTexSampler, clamp(uv + vec2(px.x, 0.0), 0.0, 1.0)).rgb * 0.12;
                s += texture2D(uTexSampler, clamp(uv - vec2(px.x, 0.0), 0.0, 1.0)).rgb * 0.12;
                s += texture2D(uTexSampler, clamp(uv + vec2(0.0, px.y), 0.0, 1.0)).rgb * 0.12;
                s += texture2D(uTexSampler, clamp(uv - vec2(0.0, px.y), 0.0, 1.0)).rgb * 0.12;
                s += texture2D(uTexSampler, clamp(uv + vec2(px.x*1.8, px.y*1.8), 0.0, 1.0)).rgb * 0.08;
                s += texture2D(uTexSampler, clamp(uv + vec2(-px.x*1.8, px.y*1.8), 0.0, 1.0)).rgb * 0.08;
                s += texture2D(uTexSampler, clamp(uv + vec2(px.x*1.8, -px.y*1.8), 0.0, 1.0)).rgb * 0.08;
                s += texture2D(uTexSampler, clamp(uv + vec2(-px.x*1.8, -px.y*1.8), 0.0, 1.0)).rgb * 0.08;
                return s;
            }

            vec3 tapClean(vec2 p, vec3 bgAvg, float bgL) {
                vec3 c = texture2D(uTexSampler, clamp(p, 0.0, 1.0)).rgb;
                float l = dot(c, vec3(0.299, 0.587, 0.114));
                float darkOut = smoothstep(0.04, 0.14, bgL - l);
                float brightOut = smoothstep(0.06, 0.18, l - bgL);
                return mix(c, bgAvg, clamp(max(darkOut * 0.96, brightOut * 0.94), 0.0, 0.96));
            }

            vec3 sampleSeamlessFill(vec2 uv, vec4 box) {
                vec2 px = 1.0 / uTexSize;
                float tY = min(1.0, box.w + px.y * 8.0);
                float bY = max(0.0, box.y - px.y * 8.0);
                float lX = max(0.0, box.x - px.x * 8.0);
                float rX = min(1.0, box.z + px.x * 8.0);

                vec3 tA = (
                    texture2D(uTexSampler, clamp(vec2(uv.x - px.x * 22.0, tY), 0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(uv.x - px.x * 7.0,  tY), 0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(uv.x + px.x * 7.0,  tY), 0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(uv.x + px.x * 22.0, tY), 0.0, 1.0)).rgb
                ) * 0.25;
                vec3 bA = (
                    texture2D(uTexSampler, clamp(vec2(uv.x - px.x * 22.0, bY), 0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(uv.x - px.x * 7.0,  bY), 0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(uv.x + px.x * 7.0,  bY), 0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(uv.x + px.x * 22.0, bY), 0.0, 1.0)).rgb
                ) * 0.25;
                vec3 lA = (
                    texture2D(uTexSampler, clamp(vec2(lX, uv.y - px.y * 12.0), 0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(lX, uv.y), 0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(lX, uv.y + px.y * 12.0), 0.0, 1.0)).rgb
                ) / 3.0;
                vec3 rA = (
                    texture2D(uTexSampler, clamp(vec2(rX, uv.y - px.y * 12.0), 0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(rX, uv.y), 0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(rX, uv.y + px.y * 12.0), 0.0, 1.0)).rgb
                ) / 3.0;

                float lTop = dot(tA, vec3(0.299, 0.587, 0.114));
                float lBot = dot(bA, vec3(0.299, 0.587, 0.114));
                bA = mix(bA, tA, smoothstep(0.14, 0.04, lBot) * smoothstep(0.25, 0.42, lTop) * 0.85);

                float dxL = max(uv.x - box.x, 0.0) * uTexSize.x; float dxR = max(box.z - uv.x, 0.0) * uTexSize.x;
                float dyB = max(uv.y - box.y, 0.0) * uTexSize.y; float dyT = max(box.w - uv.y, 0.0) * uTexSize.y;
                float wL = 1.0 / (dxL*dxL + 24.0); float wR = 1.0 / (dxR*dxR + 24.0);
                float wB = 1.0 / (dyB*dyB + 24.0); float wT = 1.0 / (dyT*dyT + 24.0);
                vec3 fillCol = (lA*wL + rA*wR + bA*wB + tA*wT) / (wL + wR + wB + wT);

                float bgL = dot(fillCol, vec3(0.299, 0.587, 0.114));
                vec3 texMix = (
                    tapClean(uv + px * vec2( 12.0,  6.0), fillCol, bgL) +
                    tapClean(uv + px * vec2(-12.0,  6.0), fillCol, bgL) +
                    tapClean(uv + px * vec2(  6.0,-12.0), fillCol, bgL) +
                    tapClean(uv + px * vec2( -6.0, 12.0), fillCol, bgL)
                ) * 0.25;
                vec3 d = mix(fillCol, texMix, 0.18);
                float g = (fract(sin(dot(uv * uTexSize, vec2(12.9898, 78.233))) * 43758.5453) - 0.5) * 0.016;
                return clamp(d + g, 0.0, 1.0);
            }

            vec3 evalBoxColor(vec2 uv, vec4 box) {
                return (uSeamless == 1) ? sampleSeamlessFill(uv, box) : sampleSoftBlur(uv);
            }

            void main() {
                vec2 uv = vTexSamplingCoord;
                vec4 orig = texture2D(uTexSampler, uv);
                vec3 outCol = orig.rgb;
                if (uBoxCount > 0 && uv.y >= uBandY.x && uv.y <= uBandY.y) {
                    vec3 accCol = vec3(0.0); float accW = 0.0; float best = 0.0; float m;
                    if (uBoxCount > 0)  { m = evalBoxMask(uv, uBox0);  if (m > 0.001) { accCol += evalBoxColor(uv, uBox0)  * m; accW += m; if (m > best) best = m; } }
                    if (uBoxCount > 1)  { m = evalBoxMask(uv, uBox1);  if (m > 0.001) { accCol += evalBoxColor(uv, uBox1)  * m; accW += m; if (m > best) best = m; } }
                    if (uBoxCount > 2)  { m = evalBoxMask(uv, uBox2);  if (m > 0.001) { accCol += evalBoxColor(uv, uBox2)  * m; accW += m; if (m > best) best = m; } }
                    if (uBoxCount > 3)  { m = evalBoxMask(uv, uBox3);  if (m > 0.001) { accCol += evalBoxColor(uv, uBox3)  * m; accW += m; if (m > best) best = m; } }
                    if (uBoxCount > 4)  { m = evalBoxMask(uv, uBox4);  if (m > 0.001) { accCol += evalBoxColor(uv, uBox4)  * m; accW += m; if (m > best) best = m; } }
                    if (uBoxCount > 5)  { m = evalBoxMask(uv, uBox5);  if (m > 0.001) { accCol += evalBoxColor(uv, uBox5)  * m; accW += m; if (m > best) best = m; } }
                    if (uBoxCount > 6)  { m = evalBoxMask(uv, uBox6);  if (m > 0.001) { accCol += evalBoxColor(uv, uBox6)  * m; accW += m; if (m > best) best = m; } }
                    if (uBoxCount > 7)  { m = evalBoxMask(uv, uBox7);  if (m > 0.001) { accCol += evalBoxColor(uv, uBox7)  * m; accW += m; if (m > best) best = m; } }
                    if (uBoxCount > 8)  { m = evalBoxMask(uv, uBox8);  if (m > 0.001) { accCol += evalBoxColor(uv, uBox8)  * m; accW += m; if (m > best) best = m; } }
                    if (uBoxCount > 9)  { m = evalBoxMask(uv, uBox9);  if (m > 0.001) { accCol += evalBoxColor(uv, uBox9)  * m; accW += m; if (m > best) best = m; } }
                    if (uBoxCount > 10) { m = evalBoxMask(uv, uBox10); if (m > 0.001) { accCol += evalBoxColor(uv, uBox10) * m; accW += m; if (m > best) best = m; } }
                    if (uBoxCount > 11) { m = evalBoxMask(uv, uBox11); if (m > 0.001) { accCol += evalBoxColor(uv, uBox11) * m; accW += m; if (m > best) best = m; } }
                    if (best > 0.001 && accW > 0.001) outCol = mix(outCol, accCol / accW, best);
                }
                if (uHasWm == 1) {
                    float startSec = (uTotalSec > 4.0) ? 3.0 : 0.0;
                    float p = clamp((uTimeSec - startSec) / max(uTotalSec - startSec, 0.5), 0.0, 1.0);
                    float wmW = 0.34;
                    float wmH = wmW * ((uTexSize.x / max(uTexSize.y, 1.0)) / 8.0);
                    float wmL = mix(0.03, 0.97 - wmW, p);
                    float wmB = mix(0.95 - wmH, 0.05, p);
                    if (uv.x >= wmL && uv.x <= wmL + wmW && uv.y >= wmB && uv.y <= wmB + wmH) {
                        vec4 wm = texture2D(uWmSampler, vec2((uv.x - wmL) / wmW, 1.0 - (uv.y - wmB) / wmH));
                        outCol = outCol * (1.0 - wm.a) + wm.rgb;
                    }
                }
                gl_FragColor = vec4(outCol, orig.a);
            }
        """
    }
}