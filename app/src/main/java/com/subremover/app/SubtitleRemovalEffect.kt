package com.subremover.app

import android.content.Context
import android.opengl.GLES20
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
    private val seamlessMode: Boolean
) : GlEffect {

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        return SubtitleShaderProgram(useHdr, timeline, seamlessMode)
    }

    private class SubtitleShaderProgram(
        useHdr: Boolean,
        private val timeline: List<TimedBoxes>,
        private val seamlessMode: Boolean
    ) : BaseGlShaderProgram(useHdr, 1) {

        private val glProgram: GlProgram
        private var inputWidth = 1
        private var inputHeight = 1
        private var hintIdx = 0

        init {
            try {
                glProgram = GlProgram(VERTEX_SHADER, FRAGMENT_SHADER)
            } catch (e: GlUtil.GlException) {
                throw VideoFrameProcessingException(e)
            }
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
                glProgram.setIntUniform("uBoxCount", activeBoxes.size.coerceAtMost(MAX_SHADER_BOXES))
                for (i in 0 until MAX_SHADER_BOXES) {
                    val b = activeBoxes.getOrNull(i)
                    val arr = if (b != null) floatArrayOf(b.left, b.bottom, b.right, b.top) else floatArrayOf(0f, 0f, 0f, 0f)
                    glProgram.setFloatsUniform("uBox$i", arr)
                }
                glProgram.setBufferAttribute(
                    "aFramePosition",
                    GlUtil.getNormalizedCoordinateBounds(),
                    GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE
                )
                glProgram.bindAttributesAndUniforms()
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            } catch (e: GlUtil.GlException) {
                throw VideoFrameProcessingException(e)
            }
        }

        private fun findBoxesForTime(timeMs: Long): List<GlBox> {
            if (timeline.isEmpty()) return emptyList()
            if (hintIdx >= timeline.size || timeMs < timeline[hintIdx].startMs) hintIdx = 0
            while (hintIdx < timeline.size && timeline[hintIdx].endMs < timeMs) hintIdx++
            val combined = ArrayList<GlBox>(MAX_SHADER_BOXES)
            var idx = hintIdx
            while (idx < timeline.size) {
                val entry = timeline[idx]
                if (entry.startMs > timeMs) break
                if (timeMs in entry.startMs..entry.endMs) {
                    for (b in entry.boxes) {
                        if (combined.size < MAX_SHADER_BOXES && !combined.contains(b)) combined.add(b)
                    }
                }
                idx++
            }
            return combined
        }

        override fun release() {
            super.release()
            try {
                glProgram.delete()
            } catch (e: GlUtil.GlException) {
                throw VideoFrameProcessingException(e)
            }
        }
    }

    companion object {
        private const val MAX_SHADER_BOXES = 20

        private const val VERTEX_SHADER = """
            #version 100
            attribute vec4 aFramePosition;
            varying vec2 vTexSamplingCoord;
            void main() {
                gl_Position = aFramePosition;
                vTexSamplingCoord = vec2(aFramePosition.x * 0.5 + 0.5, aFramePosition.y * 0.5 + 0.5);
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
            uniform vec4 uBox12; uniform vec4 uBox13; uniform vec4 uBox14; uniform vec4 uBox15;
            uniform vec4 uBox16; uniform vec4 uBox17; uniform vec4 uBox18; uniform vec4 uBox19;

            varying vec2 vTexSamplingCoord;

            float evalBoxMask(vec2 uv, vec4 box) {
                if (uv.x < box.x || uv.x > box.z || uv.y < box.y || uv.y > box.w) return 0.0;
                vec2 boxSize = max((box.zw - box.xy) * uTexSize, vec2(1.0));
                vec2 posPx = (uv - box.xy) * uTexSize;
                vec2 distEdge = min(posPx, boxSize - posPx);
                float radius = min(14.0, min(boxSize.x, boxSize.y) * 0.45);
                vec2 cornerDist = max(vec2(radius) - distEdge, vec2(0.0));
                float roundedEdge = radius - length(cornerDist);
                float feather = max(1.0, radius * 0.80);
                return smoothstep(0.0, feather, roundedEdge);
            }

            vec3 sampleSoftBlur(vec2 uv) {
                vec2 px = 14.0 / uTexSize;
                vec3 sum = texture2D(uTexSampler, uv).rgb * 0.12;
                sum += texture2D(uTexSampler, clamp(uv + vec2(px.x, 0.0), 0.0, 1.0)).rgb * 0.09;
                sum += texture2D(uTexSampler, clamp(uv - vec2(px.x, 0.0), 0.0, 1.0)).rgb * 0.09;
                sum += texture2D(uTexSampler, clamp(uv + vec2(0.0, px.y), 0.0, 1.0)).rgb * 0.09;
                sum += texture2D(uTexSampler, clamp(uv - vec2(0.0, px.y), 0.0, 1.0)).rgb * 0.09;
                sum += texture2D(uTexSampler, clamp(uv + vec2(px.x * 1.8, px.y * 1.8), 0.0, 1.0)).rgb * 0.08;
                sum += texture2D(uTexSampler, clamp(uv + vec2(-px.x * 1.8, px.y * 1.8), 0.0, 1.0)).rgb * 0.08;
                sum += texture2D(uTexSampler, clamp(uv + vec2(px.x * 1.8, -px.y * 1.8), 0.0, 1.0)).rgb * 0.08;
                sum += texture2D(uTexSampler, clamp(uv + vec2(-px.x * 1.8, -px.y * 1.8), 0.0, 1.0)).rgb * 0.08;
                sum += texture2D(uTexSampler, clamp(uv + vec2(px.x * 2.5, 0.0), 0.0, 1.0)).rgb * 0.05;
                sum += texture2D(uTexSampler, clamp(uv - vec2(px.x * 2.5, 0.0), 0.0, 1.0)).rgb * 0.05;
                sum += texture2D(uTexSampler, clamp(uv + vec2(0.0, px.y * 2.5), 0.0, 1.0)).rgb * 0.05;
                sum += texture2D(uTexSampler, clamp(uv - vec2(0.0, px.y * 2.5), 0.0, 1.0)).rgb * 0.05;
                return sum;
            }

            vec3 sampleSeamlessFill(vec2 uv, vec4 box) {
                vec2 px = 1.0 / uTexSize;
                float topY  = min(1.0, box.w + px.y * 6.0);
                float topY2 = min(1.0, box.w + px.y * 14.0);
                float botY  = max(0.0, box.y - px.y * 6.0);
                float botY2 = max(0.0, box.y - px.y * 14.0);
                float leftX = max(0.0, box.x - px.x * 8.0);
                float rightX = min(1.0, box.z + px.x * 8.0);

                vec3 topAvg = (
                    texture2D(uTexSampler, clamp(vec2(uv.x - px.x * 44.0, topY2), 0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(uv.x - px.x * 22.0, topY),  0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(uv.x,               topY),  0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(uv.x + px.x * 22.0, topY),  0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(uv.x + px.x * 44.0, topY2), 0.0, 1.0)).rgb
                ) * 0.20;

                vec3 botAvg = (
                    texture2D(uTexSampler, clamp(vec2(uv.x - px.x * 44.0, botY2), 0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(uv.x - px.x * 22.0, botY),  0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(uv.x,               botY),  0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(uv.x + px.x * 22.0, botY),  0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(uv.x + px.x * 44.0, botY2), 0.0, 1.0)).rgb
                ) * 0.20;

                vec3 leftAvg = (
                    texture2D(uTexSampler, clamp(vec2(leftX, uv.y - px.y * 14.0), 0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(leftX, uv.y),               0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(leftX, uv.y + px.y * 14.0), 0.0, 1.0)).rgb
                ) / 3.0;

                vec3 rightAvg = (
                    texture2D(uTexSampler, clamp(vec2(rightX, uv.y - px.y * 14.0), 0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(rightX, uv.y),               0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(rightX, uv.y + px.y * 14.0), 0.0, 1.0)).rgb
                ) / 3.0;

                float dxL = max(uv.x - box.x, 0.0) * uTexSize.x;
                float dxR = max(box.z - uv.x, 0.0) * uTexSize.x;
                float dyB = max(uv.y - box.y, 0.0) * uTexSize.y;
                float dyT = max(box.w - uv.y, 0.0) * uTexSize.y;

                float wL = 1.0 / (dxL + 10.0);
                float wR = 1.0 / (dxR + 10.0);
                float wB = 1.0 / (dyB + 10.0);
                float wT = 1.0 / (dyT + 10.0);

                vec3 diffused = (leftAvg * wL + rightAvg * wR + botAvg * wB + topAvg * wT) / (wL + wR + wB + wT);
                float grain = (fract(sin(dot(uv * uTexSize, vec2(12.9898, 78.233))) * 43758.5453) - 0.5) * 0.012;
                return clamp(diffused + grain, 0.0, 1.0);
            }

            void main() {
                vec2 uv = vTexSamplingCoord;
                vec4 orig = texture2D(uTexSampler, uv);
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
                if (uBoxCount > 12) { m = evalBoxMask(uv, uBox12); if (m > bestMask) { bestMask = m; activeBox = uBox12; } }
                if (uBoxCount > 13) { m = evalBoxMask(uv, uBox13); if (m > bestMask) { bestMask = m; activeBox = uBox13; } }
                if (uBoxCount > 14) { m = evalBoxMask(uv, uBox14); if (m > bestMask) { bestMask = m; activeBox = uBox14; } }
                if (uBoxCount > 15) { m = evalBoxMask(uv, uBox15); if (m > bestMask) { bestMask = m; activeBox = uBox15; } }
                if (uBoxCount > 16) { m = evalBoxMask(uv, uBox16); if (m > bestMask) { bestMask = m; activeBox = uBox16; } }
                if (uBoxCount > 17) { m = evalBoxMask(uv, uBox17); if (m > bestMask) { bestMask = m; activeBox = uBox17; } }
                if (uBoxCount > 18) { m = evalBoxMask(uv, uBox18); if (m > bestMask) { bestMask = m; activeBox = uBox18; } }
                if (uBoxCount > 19) { m = evalBoxMask(uv, uBox19); if (m > bestMask) { bestMask = m; activeBox = uBox19; } }

                if (bestMask <= 0.001) {
                    gl_FragColor = orig;
                    return;
                }

                vec3 replaced = (uSeamless == 1) ? sampleSeamlessFill(uv, activeBox) : sampleSoftBlur(uv);
                gl_FragColor = vec4(mix(orig.rgb, replaced, bestMask), orig.a);
            }
        """
    }
}