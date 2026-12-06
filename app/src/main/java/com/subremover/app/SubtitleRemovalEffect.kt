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
                glProgram.setFloatsUniform(
                    "uTexSize",
                    floatArrayOf(inputWidth.toFloat(), inputHeight.toFloat())
                )
                glProgram.setIntUniform("uSeamless", if (seamlessMode) 1 else 0)
                glProgram.setIntUniform("uBoxCount", activeBoxes.size.coerceAtMost(12))

                for (i in 0 until 12) {
                    val b = activeBoxes.getOrNull(i)
                    val arr = if (b != null) {
                        floatArrayOf(b.left, b.bottom, b.right, b.top)
                    } else {
                        floatArrayOf(0f, 0f, 0f, 0f)
                    }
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
            val combined = ArrayList<GlBox>(12)
            for (entry in timeline) {
                if (timeMs in entry.startMs..entry.endMs) {
                    for (b in entry.boxes) {
                        if (combined.size < 12 && !combined.contains(b)) {
                            combined.add(b)
                        }
                    }
                } else if (entry.startMs > timeMs) {
                    break
                }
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

            uniform vec4 uBox0;
            uniform vec4 uBox1;
            uniform vec4 uBox2;
            uniform vec4 uBox3;
            uniform vec4 uBox4;
            uniform vec4 uBox5;
            uniform vec4 uBox6;
            uniform vec4 uBox7;
            uniform vec4 uBox8;
            uniform vec4 uBox9;
            uniform vec4 uBox10;
            uniform vec4 uBox11;

            varying vec2 vTexSamplingCoord;

            float pixelGrain(vec2 uv) {
                vec2 p = uv * uTexSize;
                return fract(sin(dot(p, vec2(12.9898, 78.233))) * 43758.5453) - 0.5;
            }

            float computeStrokeMask(vec2 uv, vec3 centerCol) {
                vec2 px = 1.0 / uTexSize;
                vec3 minC = centerCol;
                vec3 maxC = centerCol;

                vec3 s1 = texture2D(uTexSampler, clamp(uv + vec2( px.x * 5.0,  0.0), 0.0, 1.0)).rgb;
                vec3 s2 = texture2D(uTexSampler, clamp(uv + vec2(-px.x * 5.0,  0.0), 0.0, 1.0)).rgb;
                vec3 s3 = texture2D(uTexSampler, clamp(uv + vec2( 0.0,  px.y * 5.0), 0.0, 1.0)).rgb;
                vec3 s4 = texture2D(uTexSampler, clamp(uv + vec2( 0.0, -px.y * 5.0), 0.0, 1.0)).rgb;

                vec3 s5 = texture2D(uTexSampler, clamp(uv + vec2( px.x * 9.0,  px.y * 9.0), 0.0, 1.0)).rgb;
                vec3 s6 = texture2D(uTexSampler, clamp(uv + vec2(-px.x * 9.0,  px.y * 9.0), 0.0, 1.0)).rgb;
                vec3 s7 = texture2D(uTexSampler, clamp(uv + vec2( px.x * 9.0, -px.y * 9.0), 0.0, 1.0)).rgb;
                vec3 s8 = texture2D(uTexSampler, clamp(uv + vec2(-px.x * 9.0, -px.y * 9.0), 0.0, 1.0)).rgb;

                minC = min(minC, min(min(s1, s2), min(s3, s4)));
                minC = min(minC, min(min(s5, s6), min(s7, s8)));
                maxC = max(maxC, max(max(s1, s2), max(s3, s4)));
                maxC = max(maxC, max(max(s5, s6), max(s7, s8)));

                float span = length(maxC - minC);
                return smoothstep(0.14, 0.30, span);
            }

            vec3 sampleSoftBlur(vec2 uv) {
                vec2 px = 8.0 / uTexSize;
                vec3 sum = texture2D(uTexSampler, uv).rgb * 0.16;
                sum += texture2D(uTexSampler, clamp(uv + vec2(px.x, 0.0), 0.0, 1.0)).rgb * 0.11;
                sum += texture2D(uTexSampler, clamp(uv - vec2(px.x, 0.0), 0.0, 1.0)).rgb * 0.11;
                sum += texture2D(uTexSampler, clamp(uv + vec2(0.0, px.y), 0.0, 1.0)).rgb * 0.11;
                sum += texture2D(uTexSampler, clamp(uv - vec2(0.0, px.y), 0.0, 1.0)).rgb * 0.11;
                sum += texture2D(uTexSampler, clamp(uv + vec2(px.x * 1.8, px.y * 1.8), 0.0, 1.0)).rgb * 0.10;
                sum += texture2D(uTexSampler, clamp(uv + vec2(-px.x * 1.8, px.y * 1.8), 0.0, 1.0)).rgb * 0.10;
                sum += texture2D(uTexSampler, clamp(uv + vec2(px.x * 1.8, -px.y * 1.8), 0.0, 1.0)).rgb * 0.10;
                sum += texture2D(uTexSampler, clamp(uv + vec2(-px.x * 1.8, -px.y * 1.8), 0.0, 1.0)).rgb * 0.10;
                return sum;
            }

            vec3 sampleSeamlessFill(vec2 uv, vec4 box) {
                vec2 px = 1.0 / uTexSize;
                float marginY = px.y * 10.0;
                float marginX = px.x * 10.0;

                float topY = min(1.0, box.w + marginY);
                float botY = max(0.0, box.y - marginY);
                float leftX = max(0.0, box.x - marginX);
                float rightX = min(1.0, box.z + marginX);

                // Wide 5-tap averages along each outer edge to prevent vertical barcode streaks
                vec3 topAvg = (
                    texture2D(uTexSampler, clamp(vec2(uv.x - px.x * 32.0, topY), 0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(uv.x - px.x * 16.0, topY), 0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(uv.x,               topY), 0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(uv.x + px.x * 16.0, topY), 0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(uv.x + px.x * 32.0, topY), 0.0, 1.0)).rgb
                ) * 0.20;

                vec3 botAvg = (
                    texture2D(uTexSampler, clamp(vec2(uv.x - px.x * 32.0, botY), 0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(uv.x - px.x * 16.0, botY), 0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(uv.x,               botY), 0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(uv.x + px.x * 16.0, botY), 0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(uv.x + px.x * 32.0, botY), 0.0, 1.0)).rgb
                ) * 0.20;

                vec3 leftAvg = (
                    texture2D(uTexSampler, clamp(vec2(leftX, uv.y - px.y * 16.0), 0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(leftX, uv.y - px.y * 8.0),  0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(leftX, uv.y),               0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(leftX, uv.y + px.y * 8.0),  0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(leftX, uv.y + px.y * 16.0), 0.0, 1.0)).rgb
                ) * 0.20;

                vec3 rightAvg = (
                    texture2D(uTexSampler, clamp(vec2(rightX, uv.y - px.y * 16.0), 0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(rightX, uv.y - px.y * 8.0),  0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(rightX, uv.y),               0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(rightX, uv.y + px.y * 8.0),  0.0, 1.0)).rgb +
                    texture2D(uTexSampler, clamp(vec2(rightX, uv.y + px.y * 16.0), 0.0, 1.0)).rgb
                ) * 0.20;

                // True 4-sided pixel-distance diffusion (no vertical wall or box edges)
                float dxL = max(uv.x - box.x, 0.0) * uTexSize.x;
                float dxR = max(box.z - uv.x, 0.0) * uTexSize.x;
                float dyB = max(uv.y - box.y, 0.0) * uTexSize.y;
                float dyT = max(box.w - uv.y, 0.0) * uTexSize.y;

                float wL = 1.0 / (dxL * dxL + 25.0);
                float wR = 1.0 / (dxR * dxR + 25.0);
                float wB = 1.0 / (dyB * dyB + 25.0);
                float wT = 1.0 / (dyT * dyT + 25.0);

                vec3 diffused = (leftAvg * wL + rightAvg * wR + botAvg * wB + topAvg * wT) / (wL + wR + wB + wT);
                return clamp(diffused + pixelGrain(uv) * 0.016, 0.0, 1.0);
            }

            vec3 processBox(vec2 uv, vec4 box, vec3 currentColor, vec3 origColor) {
                if (uv.x < box.x || uv.x > box.z || uv.y < box.y || uv.y > box.w) {
                    return currentColor;
                }
                vec2 feather = 16.0 / uTexSize;
                float mx = smoothstep(box.x, box.x + feather.x, uv.x) *
                           (1.0 - smoothstep(box.z - feather.x, box.z, uv.x));
                float my = smoothstep(box.y, box.y + feather.y, uv.y) *
                           (1.0 - smoothstep(box.w - feather.y, box.w, uv.y));
                float boxMask = clamp(mx * my, 0.0, 1.0);
                if (boxMask <= 0.001) return currentColor;

                float strokeMask = computeStrokeMask(uv, origColor);
                float mask = boxMask * strokeMask;
                if (mask <= 0.001) return currentColor;

                vec3 replaced = (uSeamless == 1)
                    ? sampleSeamlessFill(uv, box)
                    : sampleSoftBlur(uv);

                return mix(currentColor, replaced, mask);
            }

            void main() {
                vec4 orig = texture2D(uTexSampler, vTexSamplingCoord);
                vec3 color = orig.rgb;

                if (uBoxCount > 0)  color = processBox(vTexSamplingCoord, uBox0,  color, orig.rgb);
                if (uBoxCount > 1)  color = processBox(vTexSamplingCoord, uBox1,  color, orig.rgb);
                if (uBoxCount > 2)  color = processBox(vTexSamplingCoord, uBox2,  color, orig.rgb);
                if (uBoxCount > 3)  color = processBox(vTexSamplingCoord, uBox3,  color, orig.rgb);
                if (uBoxCount > 4)  color = processBox(vTexSamplingCoord, uBox4,  color, orig.rgb);
                if (uBoxCount > 5)  color = processBox(vTexSamplingCoord, uBox5,  color, orig.rgb);
                if (uBoxCount > 6)  color = processBox(vTexSamplingCoord, uBox6,  color, orig.rgb);
                if (uBoxCount > 7)  color = processBox(vTexSamplingCoord, uBox7,  color, orig.rgb);
                if (uBoxCount > 8)  color = processBox(vTexSamplingCoord, uBox8,  color, orig.rgb);
                if (uBoxCount > 9)  color = processBox(vTexSamplingCoord, uBox9,  color, orig.rgb);
                if (uBoxCount > 10) color = processBox(vTexSamplingCoord, uBox10, color, orig.rgb);
                if (uBoxCount > 11) color = processBox(vTexSamplingCoord, uBox11, color, orig.rgb);

                gl_FragColor = vec4(color, orig.a);
            }
        """
    }
}