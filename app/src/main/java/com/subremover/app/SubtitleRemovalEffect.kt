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
            return Size(inputWidth, inputHeight)
        }

        override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
            val activeBoxes = findBoxesForTime(presentationTimeUs / 1000L)
            try {
                glProgram.use()
                glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                glProgram.setSamplerTexIdUniform("uWmSampler", if (watermarkTexId != 0) watermarkTexId else inputTexId, 1)
                glProgram.setIntUniform("uHasWm", if (watermarkTexId != 0) 1 else 0)
                glProgram.setFloatUniform("uTimeSec", presentationTimeUs / 1_000_000.0f)
                glProgram.setFloatUniform("uTotalSec", totalDurationSec.coerceAtLeast(1f))
                glProgram.setFloatsUniform("uTexSize", floatArrayOf(inputWidth.toFloat(), inputHeight.toFloat()))
                glProgram.setIntUniform("uSeamless", if (seamlessMode) 1 else 0)
                glProgram.setIntUniform("uBoxCount", activeBoxes.size.coerceAtMost(12))
                for (i in 0 until 12) {
                    val b = activeBoxes.getOrNull(i)
                    glProgram.setFloatsUniform("uBox$i", if (b != null) floatArrayOf(b.left, b.bottom, b.right, b.top) else floatArrayOf(0f, 0f, 0f, 0f))
                }
                glProgram.setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
                glProgram.bindAttributesAndUniforms()
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            } catch (e: GlUtil.GlException) { throw VideoFrameProcessingException(e) }
        }

        private fun findBoxesForTime(timeMs: Long): List<GlBox> {
            if (timeline.isEmpty()) return emptyList()
            if (hintIdx >= timeline.size || timeMs < timeline[hintIdx].startMs) hintIdx = 0
            while (hintIdx < timeline.size && timeline[hintIdx].endMs < timeMs) hintIdx++
            val combined = ArrayList<GlBox>(12); var idx = hintIdx
            while (idx < timeline.size) {
                val e = timeline[idx]; if (e.startMs > timeMs) break
                if (timeMs in e.startMs..e.endMs) for (b in e.boxes) if (combined.size < 12 && !combined.contains(b)) combined.add(b)
                idx++
            }
            return combined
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
            uniform vec2 uTexSize; uniform int uSeamless; uniform int uBoxCount;
            uniform vec4 uBox0; uniform vec4 uBox1; uniform vec4 uBox2; uniform vec4 uBox3;
            uniform vec4 uBox4; uniform vec4 uBox5; uniform vec4 uBox6; uniform vec4 uBox7;
            uniform vec4 uBox8; uniform vec4 uBox9; uniform vec4 uBox10; uniform vec4 uBox11;
            varying vec2 vTexSamplingCoord;

            float evalBoxMask(vec2 uv, vec4 box) {
                if (uv.x < box.x || uv.x > box.z || uv.y < box.y || uv.y > box.w) return 0.0;
                vec2 center = vec2((box.x + box.z) * 0.5, (box.y + box.w) * 0.5);
                vec2 halfSize = vec2((box.z - box.x) * 0.5, (box.w - box.y) * 0.5) * uTexSize;
                float r = clamp(min(halfSize.y * 0.80, halfSize.x * 0.42), 8.0, 36.0);
                vec2 outer = max(halfSize - vec2(6.0, 6.0), vec2(r + 1.0));
                vec2 inner = max(outer - vec2(r), vec2(1.0));
                float dist = length(max(abs((uv - center) * uTexSize) - inner, 0.0)) - r;
                return clamp(1.0 - smoothstep(-6.0, 6.0, dist), 0.0, 1.0);
            }

            vec3 sampleSoftBlur(vec2 uv) {
                vec2 px = 11.0 / uTexSize;
                vec3 s = texture2D(uTexSampler, uv).rgb * 0.14;
                s += texture2D(uTexSampler, clamp(uv + vec2(px.x, 0.0), 0.0, 1.0)).rgb * 0.09;
                s += texture2D(uTexSampler, clamp(uv - vec2(px.x, 0.0), 0.0, 1.0)).rgb * 0.09;
                s += texture2D(uTexSampler, clamp(uv + vec2(0.0, px.y), 0.0, 1.0)).rgb * 0.09;
                s += texture2D(uTexSampler, clamp(uv - vec2(0.0, px.y), 0.0, 1.0)).rgb * 0.09;
                s += texture2D(uTexSampler, clamp(uv + vec2(px.x*0.7, px.y*0.7), 0.0, 1.0)).rgb * 0.08;
                s += texture2D(uTexSampler, clamp(uv + vec2(-px.x*0.7, px.y*0.7), 0.0, 1.0)).rgb * 0.08;
                s += texture2D(uTexSampler, clamp(uv + vec2(px.x*0.7, -px.y*0.7), 0.0, 1.0)).rgb * 0.08;
                s += texture2D(uTexSampler, clamp(uv + vec2(-px.x*0.7, -px.y*0.7), 0.0, 1.0)).rgb * 0.08;
                s += texture2D(uTexSampler, clamp(uv + vec2(px.x*1.6, 0.0), 0.0, 1.0)).rgb * 0.045;
                s += texture2D(uTexSampler, clamp(uv - vec2(px.x*1.6, 0.0), 0.0, 1.0)).rgb * 0.045;
                s += texture2D(uTexSampler, clamp(uv + vec2(0.0, px.y*1.6), 0.0, 1.0)).rgb * 0.045;
                s += texture2D(uTexSampler, clamp(uv - vec2(0.0, px.y*1.6), 0.0, 1.0)).rgb * 0.045;
                return s;
            }

            vec3 localRow6(float cx, float y1, float y2, float dx) {
                vec3 a = (texture2D(uTexSampler, clamp(vec2(cx-dx,y1),0.0,1.0)).rgb + texture2D(uTexSampler, clamp(vec2(cx,y1),0.0,1.0)).rgb + texture2D(uTexSampler, clamp(vec2(cx+dx,y1),0.0,1.0)).rgb) / 3.0;
                vec3 b = (texture2D(uTexSampler, clamp(vec2(cx-dx,y2),0.0,1.0)).rgb + texture2D(uTexSampler, clamp(vec2(cx,y2),0.0,1.0)).rgb + texture2D(uTexSampler, clamp(vec2(cx+dx,y2),0.0,1.0)).rgb) / 3.0;
                return mix(a, b, smoothstep(0.06, 0.20, dot(b, vec3(0.299,0.587,0.114)) - dot(a, vec3(0.299,0.587,0.114))));
            }

            vec3 localCol6(float x1, float x2, float cy, float dy) {
                vec3 a = (texture2D(uTexSampler, clamp(vec2(x1,cy-dy),0.0,1.0)).rgb + texture2D(uTexSampler, clamp(vec2(x1,cy),0.0,1.0)).rgb + texture2D(uTexSampler, clamp(vec2(x1,cy+dy),0.0,1.0)).rgb) / 3.0;
                vec3 b = (texture2D(uTexSampler, clamp(vec2(x2,cy-dy),0.0,1.0)).rgb + texture2D(uTexSampler, clamp(vec2(x2,cy),0.0,1.0)).rgb + texture2D(uTexSampler, clamp(vec2(x2,cy+dy),0.0,1.0)).rgb) / 3.0;
                return mix(a, b, smoothstep(0.06, 0.20, dot(b, vec3(0.299,0.587,0.114)) - dot(a, vec3(0.299,0.587,0.114))));
            }

            vec3 sampleSeamlessFill(vec2 uv, vec4 box) {
                vec2 px = 1.0 / uTexSize;
                float bw = max(box.z - box.x, 0.001);
                float rx = clamp((uv.x - box.x) / bw, 0.0, 1.0);
                float ty1 = box.w + px.y * 5.0; float ty2 = box.w + px.y * 12.0;
                float by1 = box.y - px.y * 5.0; float by2 = box.y - px.y * 12.0;
                float dx = px.x * 28.0;

                vec3 tLocal = localRow6(uv.x, ty1, ty2, dx);
                vec3 bLocal = localRow6(uv.x, by1, by2, dx);
                vec3 tA1 = localRow6(box.x + bw * 0.18, ty1, ty2, dx);
                vec3 tA2 = localRow6(box.x + bw * 0.50, ty1, ty2, dx);
                vec3 tA3 = localRow6(box.x + bw * 0.82, ty1, ty2, dx);
                vec3 tSmooth = (rx < 0.5) ? mix(tA1, tA2, smoothstep(0.15, 0.50, rx)) : mix(tA2, tA3, smoothstep(0.50, 0.85, rx));
                vec3 bA1 = localRow6(box.x + bw * 0.18, by1, by2, dx);
                vec3 bA2 = localRow6(box.x + bw * 0.50, by1, by2, dx);
                vec3 bA3 = localRow6(box.x + bw * 0.82, by1, by2, dx);
                vec3 bSmooth = (rx < 0.5) ? mix(bA1, bA2, smoothstep(0.15, 0.50, rx)) : mix(bA2, bA3, smoothstep(0.50, 0.85, rx));

                vec3 topCol = mix(tLocal, tSmooth, 0.90);
                vec3 botCol = mix(bLocal, bSmooth, 0.90);
                vec3 leftCol = localCol6(box.x - px.x*5.0, box.x - px.x*12.0, uv.y, px.y*16.0);
                vec3 rightCol = localCol6(box.z + px.x*5.0, box.z + px.x*12.0, uv.y, px.y*16.0);

                float lTop = dot(topCol, vec3(0.299,0.587,0.114));
                float lBot = dot(botCol, vec3(0.299,0.587,0.114));
                float lSide = dot((leftCol + rightCol) * 0.5, vec3(0.299,0.587,0.114));
                botCol = mix(botCol, mix(topCol, (leftCol + rightCol)*0.5, 0.4), smoothstep(0.10, 0.28, min(lTop, lSide) - lBot));

                float dxL = max(uv.x - box.x, 0.0) * uTexSize.x; float dxR = max(box.z - uv.x, 0.0) * uTexSize.x;
                float dyB = max(uv.y - box.y, 0.0) * uTexSize.y; float dyT = max(box.w - uv.y, 0.0) * uTexSize.y;
                float wL = 1.0/(dxL*dxL+40.0); float wR = 1.0/(dxR*dxR+40.0); float wB = 1.0/(dyB*dyB+40.0); float wT = 1.0/(dyT*dyT+40.0);
                vec3 d = (leftCol*wL + rightCol*wR + botCol*wB + topCol*wT) / (wL + wR + wB + wT);
                vec3 avg4 = (leftCol + rightCol + botCol + topCol) * 0.25;
                d = mix(d, avg4, 0.25);
                float g = (fract(sin(dot(uv * uTexSize, vec2(12.9898, 78.233))) * 43758.5453) - 0.5) * 0.014;
                return clamp(d + g, 0.0, 1.0);
            }

            void main() {
                vec2 uv = vTexSamplingCoord; vec4 orig = texture2D(uTexSampler, uv); vec3 outCol = orig.rgb;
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
                if (best > 0.001) outCol = mix(outCol, (uSeamless == 1) ? sampleSeamlessFill(uv, box) : sampleSoftBlur(uv), best);
                float startSec = (uTotalSec > 4.0) ? 3.0 : 0.0;
                if (uHasWm == 1 && uTimeSec >= startSec) {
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