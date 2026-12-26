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
        private var inputWidth = 1; private var inputHeight = 1
        private var hintIdx = 0; private var watermarkTexId = 0

        private val activeBoxes = ArrayList<GlBox>(12)
        private val texSizeArr = FloatArray(2)
        private val bandYArr = FloatArray(2)
        private val boxArrs = Array(12) { FloatArray(4) }

        init {
            try {
                glProgram = GlProgram(VERTEX_SHADER, FRAGMENT_SHADER)
                if (channelName.isNotEmpty()) watermarkTexId = createWatermarkTexture(channelName)
            } catch (e: GlUtil.GlException) { throw VideoFrameProcessingException(e) }
        }

        private fun createWatermarkTexture(text: String): Int {
            val bmp = Bitmap.createBitmap(2048, 256, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG).apply {
                color = Color.argb(242, 255, 255, 255)
                typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
                textAlign = Paint.Align.CENTER; textSize = 180f
                setShadowLayer(10f, 0f, 4f, Color.argb(180, 0, 0, 0))
            }
            while (fillPaint.measureText(text) > 1820f && fillPaint.textSize > 48f) fillPaint.textSize -= 6f
            val strokePaint = Paint(fillPaint).apply {
                style = Paint.Style.STROKE; strokeWidth = (fillPaint.textSize * 0.14f).coerceIn(10f, 24f)
                strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND
                color = Color.argb(235, 0, 0, 0); clearShadowLayer()
            }
            val fm = fillPaint.fontMetrics; val cy = 128f - (fm.ascent + fm.descent) * 0.5f
            canvas.drawText(text, 1024f, cy, strokePaint); canvas.drawText(text, 1024f, cy, fillPaint)
            val texIds = IntArray(1)
            GLES20.glGenTextures(1, texIds, 0); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texIds[0])
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0); GLES20.glGenerateMipmap(GLES20.GL_TEXTURE_2D)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR_MIPMAP_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            bmp.recycle(); return texIds[0]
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
            val padY = 21f / inputHeight.coerceAtLeast(1)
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
            } catch (e: GlUtil.GlException) { throw VideoFrameProcessingException(e) }
        }

        private fun fillBoxesForTime(timeMs: Long) {
            activeBoxes.clear()
            if (timeline.isEmpty()) return
            if (hintIdx >= timeline.size || timeMs < timeline[hintIdx].startMs) hintIdx = 0
            while (hintIdx < timeline.size && timeline[hintIdx].endMs < timeMs) hintIdx++
            var idx = hintIdx
            while (idx < timeline.size) {
                val e = timeline[idx]; if (e.startMs > timeMs) break
                if (timeMs in e.startMs..e.endMs) {
                    for (b in e.boxes) if (activeBoxes.size < 12 && !activeBoxes.contains(b)) activeBoxes.add(b)
                }
                idx++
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
            attribute vec4 aFramePosition; varying vec2 vTexSamplingCoord;
            void main() { gl_Position = aFramePosition; vTexSamplingCoord = vec2(aFramePosition.x * 0.5 + 0.5, aFramePosition.y * 0.5 + 0.5); }
        """

        private const val FRAGMENT_SHADER = """
            #version 100
            precision highp float;
            uniform sampler2D uTexSampler; uniform sampler2D uWmSampler;
            uniform int uHasWm; uniform float uTimeSec; uniform float uTotalSec;
            uniform vec2 uTexSize; uniform vec2 uBandY; uniform int uSeamless; uniform int uBoxCount;
            uniform vec4 uBox0; uniform vec4 uBox1; uniform vec4 uBox2; uniform vec4 uBox3;
            uniform vec4 uBox4; uniform vec4 uBox5; uniform vec4 uBox6; uniform vec4 uBox7;
            uniform vec4 uBox8; uniform vec4 uBox9; uniform vec4 uBox10; uniform vec4 uBox11;
            varying vec2 vTexSamplingCoord;

            float evalBoxMask(vec2 uv, vec4 box) {
                vec2 pad = 20.0 / uTexSize;
                if (uv.x < box.x - pad.x || uv.x > box.z + pad.x || uv.y < box.y - pad.y || uv.y > box.w + pad.y) return 0.0;
                vec2 center = vec2((box.x + box.z) * 0.5, (box.y + box.w) * 0.5);
                vec2 halfSize = vec2((box.z - box.x) * 0.5, (box.w - box.y) * 0.5) * uTexSize;
                float r = clamp(min(halfSize.y * 0.90, halfSize.x * 0.45), 10.0, 40.0);
                vec2 inner = max(halfSize - vec2(r), vec2(1.0));
                float dist = length(max(abs((uv - center) * uTexSize) - inner, 0.0)) - r;
                return clamp(1.0 - smoothstep(0.0, 18.0, dist), 0.0, 1.0);
            }

            vec3 sampleCleanBg(vec2 uv, vec4 box) {
                vec2 px = 1.0 / uTexSize;
                float bw = max(box.z - box.x, 0.001);
                float bh = max(box.w - box.y, 0.001);
                float x1 = box.x + bw * 0.25; float x2 = box.x + bw * 0.50; float x3 = box.x + bw * 0.75;
                float yTop = box.w + px.y * 8.0; float yBot = box.y - px.y * 8.0;
                vec3 t1 = texture2D(uTexSampler, clamp(vec2(x1, yTop), 0.0, 1.0)).rgb;
                vec3 t2 = texture2D(uTexSampler, clamp(vec2(x2, yTop), 0.0, 1.0)).rgb;
                vec3 t3 = texture2D(uTexSampler, clamp(vec2(x3, yTop), 0.0, 1.0)).rgb;
                vec3 b1 = texture2D(uTexSampler, clamp(vec2(x1, yBot), 0.0, 1.0)).rgb;
                vec3 b2 = texture2D(uTexSampler, clamp(vec2(x2, yBot), 0.0, 1.0)).rgb;
                vec3 b3 = texture2D(uTexSampler, clamp(vec2(x3, yBot), 0.0, 1.0)).rgb;
                float rx = clamp((uv.x - box.x) / bw, 0.0, 1.0);
                vec3 topCol = (rx < 0.5) ? mix(t1, t2, smoothstep(0.0, 0.5, rx)) : mix(t2, t3, smoothstep(0.5, 1.0, rx));
                vec3 botCol = (rx < 0.5) ? mix(b1, b2, smoothstep(0.0, 0.5, rx)) : mix(b2, b3, smoothstep(0.5, 1.0, rx));
                vec3 leftCol = texture2D(uTexSampler, clamp(vec2(box.x - px.x * 8.0, box.y + bh * 0.5), 0.0, 1.0)).rgb;
                vec3 rightCol = texture2D(uTexSampler, clamp(vec2(box.z + px.x * 8.0, box.y + bh * 0.5), 0.0, 1.0)).rgb;

                float lTop = dot(topCol, vec3(0.299, 0.587, 0.114));
                float lBot = dot(botCol, vec3(0.299, 0.587, 0.114));
                float lLeft = dot(leftCol, vec3(0.299, 0.587, 0.114));
                float lRight = dot(rightCol, vec3(0.299, 0.587, 0.114));
                vec3 refCol = topCol; float refL = lTop;
                if (lLeft > refL) { refL = lLeft; refCol = leftCol; }
                if (lRight > refL) { refL = lRight; refCol = rightCol; }
                if (refL > 0.28) {
                    topCol = mix(topCol, refCol, smoothstep(0.18, 0.38, refL - lTop) * 0.85);
                    botCol = mix(botCol, refCol, smoothstep(0.14, 0.32, refL - lBot) * 0.92);
                    leftCol = mix(leftCol, refCol, smoothstep(0.20, 0.42, refL - lLeft) * 0.82);
                    rightCol = mix(rightCol, refCol, smoothstep(0.20, 0.42, refL - lRight) * 0.82);
                }

                float ry = clamp((uv.y - box.y) / bh, 0.0, 1.0);
                return mix(mix(botCol, topCol, ry), mix(leftCol, rightCol, rx), 0.30);
            }

            vec3 tapClean(vec2 p, vec3 bgAvg, float bgL) {
                vec3 c = texture2D(uTexSampler, clamp(p, 0.0, 1.0)).rgb;
                float l = dot(c, vec3(0.299, 0.587, 0.114));
                float darkOut = smoothstep(0.03, 0.14, bgL - l);
                float brightOut = smoothstep(0.06, 0.18, l - bgL);
                return mix(c, bgAvg, clamp(max(darkOut * 0.96, brightOut * 0.92), 0.0, 0.96));
            }

            vec3 sampleFrostedBlur(vec2 uv, vec3 bgAvg) {
                vec2 px = 1.0 / uTexSize;
                float bgL = dot(bgAvg, vec3(0.299, 0.587, 0.114));
                vec3 s = vec3(0.0);
                s += tapClean(uv + px * vec2(  7.5,   3.0), bgAvg, bgL);
                s += tapClean(uv + px * vec2( -3.0,   7.5), bgAvg, bgL);
                s += tapClean(uv + px * vec2( -7.5,  -3.0), bgAvg, bgL);
                s += tapClean(uv + px * vec2(  3.0,  -7.5), bgAvg, bgL);
                s += tapClean(uv + px * vec2( 13.0,  11.0), bgAvg, bgL);
                s += tapClean(uv + px * vec2(-11.0,  13.0), bgAvg, bgL);
                s += tapClean(uv + px * vec2(-13.0, -11.0), bgAvg, bgL);
                s += tapClean(uv + px * vec2( 11.0, -13.0), bgAvg, bgL);
                s += tapClean(uv + px * vec2( 23.0,   9.0), bgAvg, bgL);
                s += tapClean(uv + px * vec2( -9.0,  23.0), bgAvg, bgL);
                s += tapClean(uv + px * vec2(-23.0,  -9.0), bgAvg, bgL);
                s += tapClean(uv + px * vec2(  9.0, -23.0), bgAvg, bgL);
                return s / 12.0;
            }

            void main() {
                vec2 uv = vTexSamplingCoord; vec4 orig = texture2D(uTexSampler, uv); vec3 outCol = orig.rgb;
                if (uBoxCount > 0 && uv.y >= uBandY.x && uv.y <= uBandY.y) {
                    vec4 box = vec4(0.0); float best = 0.0; float m;
                    if (uBoxCount > 0)  { m = evalBoxMask(uv, uBox0);  if (m > best) { best = m; box = uBox0;  } }
                    if (uBoxCount > 1)  { m = evalBoxMask(uv, uBox1);  if (m > best) { best = m; box = uBox1;  } }
                    if (uBoxCount > 2)  { m = evalBoxMask(uv, uBox2);  if (m > best) { best = m; box = uBox2;  } }
                    if (uBoxCount > 3)  { m = evalBoxMask(uv, uBox3);  if (m > best) { best = m; box = uBox3;  } }
                    if (uBoxCount > 4)  { m = evalBoxMask(uv, uBox4);  if (m > best) { best = m; box = uBox4;  } }
                    if (uBoxCount > 5)  { m = evalBoxMask(uv, uBox5);  if (m > best) { best = m; box = uBox5;  } }
                    if (uBoxCount > 6)  { m = evalBoxMask(uv, uBox6);  if (m > best) { best = m; box = uBox6;  } }
                    if (uBoxCount > 7)  { m = evalBoxMask(uv, uBox7);  if (m > best) { best = m; box = uBox7;  } }
                    if (uBoxCount > 8)  { m = evalBoxMask(uv, uBox8);  if (m > best) { best = m; box = uBox8;  } }
                    if (uBoxCount > 9)  { m = evalBoxMask(uv, uBox9);  if (m > best) { best = m; box = uBox9;  } }
                    if (uBoxCount > 10) { m = evalBoxMask(uv, uBox10); if (m > best) { best = m; box = uBox10; } }
                    if (uBoxCount > 11) { m = evalBoxMask(uv, uBox11); if (m > best) { best = m; box = uBox11; } }
                    if (best > 0.001) {
                        vec3 bgAvg = sampleCleanBg(uv, box);
                        vec3 frosted = sampleFrostedBlur(uv, bgAvg);
                        vec3 replaced = (uSeamless == 1) ? mix(frosted, bgAvg, 0.30) : frosted;
                        outCol = mix(outCol, replaced, best);
                    }
                }
                if (uHasWm == 1) {
                    float startSec = (uTotalSec > 4.0) ? 3.0 : 0.0;
                    float p = clamp((uTimeSec - startSec) / max(uTotalSec - startSec, 0.5), 0.0, 1.0);
                    float wmW = 0.34; float wmH = wmW * ((uTexSize.x / max(uTexSize.y, 1.0)) / 8.0);
                    float wmL = mix(0.03, 0.97 - wmW, p); float wmB = mix(0.95 - wmH, 0.05, p);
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