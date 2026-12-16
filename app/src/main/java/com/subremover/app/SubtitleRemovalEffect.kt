package com.subremover.app

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import java.io.File
import kotlin.math.max
import kotlin.math.min

@androidx.annotation.OptIn(UnstableApi::class)
class SubtitleRemovalEffect(
    private val timeline: List<TimedBoxes>,
    private val seamlessMode: Boolean,
    private val overlayFile: File? = null,
    private val moveFourCorners: Boolean = true
) : GlEffect {

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        return SubtitleShaderProgram(useHdr, timeline, seamlessMode, overlayFile, moveFourCorners)
    }

    private class SubtitleShaderProgram(
        useHdr: Boolean,
        private val timeline: List<TimedBoxes>,
        private val seamlessMode: Boolean,
        overlayFile: File?,
        private val moveFourCorners: Boolean
    ) : BaseGlShaderProgram(useHdr, 1) {

        private val glProgram: GlProgram
        private val overlayDecoder: OverlayVideoDecoder?
        private var inputWidth = 1
        private var inputHeight = 1
        private var hintIdx = 0

        init {
            overlayDecoder = if (overlayFile != null && overlayFile.exists() && overlayFile.length() > 0L) {
                runCatching { OverlayVideoDecoder(overlayFile) }.getOrNull()
            } else null

            try {
                glProgram = if (overlayDecoder != null) {
                    GlProgram(VERTEX_SHADER, FRAGMENT_SHADER_WITH_OVERLAY)
                } else {
                    GlProgram(VERTEX_SHADER, FRAGMENT_SHADER)
                }
            } catch (e: GlUtil.GlException) {
                overlayDecoder?.release()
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
                glProgram.setIntUniform("uBoxCount", activeBoxes.size.coerceAtMost(12))
                for (i in 0 until 12) {
                    val b = activeBoxes.getOrNull(i)
                    val arr = if (b != null) floatArrayOf(b.left, b.bottom, b.right, b.top) else floatArrayOf(0f, 0f, 0f, 0f)
                    glProgram.setFloatsUniform("uBox$i", arr)
                }

                if (overlayDecoder != null) {
                    overlayDecoder.advanceTo(presentationTimeUs)
                    val texAspect = inputWidth.toFloat() / max(1, inputHeight).toFloat()
                    glProgram.setSamplerTexIdUniform("uOverlaySampler", overlayDecoder.texId, 1)
                    glProgram.setFloatsUniform("uOverlayMatrix", overlayDecoder.stMatrix)
                    glProgram.setFloatUniform("uTimeSec", presentationTimeUs / 1_000_000f)
                    glProgram.setFloatUniform("uTexAspect", texAspect)
                    glProgram.setFloatUniform("uOverlayAspect", overlayDecoder.aspectRatio)
                    glProgram.setIntUniform("uMoveCorners", if (moveFourCorners) 1 else 0)
                }

                glProgram.setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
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
            overlayDecoder?.release()
            try { glProgram.delete() } catch (e: GlUtil.GlException) { throw VideoFrameProcessingException(e) }
        }
    }

    private class OverlayVideoDecoder(file: File) {
        val texId: Int = GlUtil.createExternalTexture()
        val stMatrix = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
        val aspectRatio: Float

        private val thread = HandlerThread("OverlayVideoThread").apply { start() }
        private val frameLock = Object()
        @Volatile private var frameAvailable = false
        private val surfaceTexture: SurfaceTexture
        private val surface: Surface
        private val extractor = MediaExtractor()
        private val codec: MediaCodec
        private val info = MediaCodec.BufferInfo()
        private var inputDone = false
        private var loopBaseUs = 0L
        private var lastLocalPtsUs = -1L

        init {
            extractor.setDataSource(file.absolutePath)
            var trackIdx = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                    trackIdx = i; format = f; break
                }
            }
            require(trackIdx >= 0 && format != null) { "No video track in overlay" }
            extractor.selectTrack(trackIdx)

            val rawW = format.getInteger(MediaFormat.KEY_WIDTH)
            val rawH = format.getInteger(MediaFormat.KEY_HEIGHT)
            val rot = if (format.containsKey(MediaFormat.KEY_ROTATION)) format.getInteger(MediaFormat.KEY_ROTATION) else 0
            val uw = if (rot == 90 || rot == 270) rawH else rawW
            val uh = if (rot == 90 || rot == 270) rawW else rawH
            aspectRatio = uw.toFloat() / max(1, uh).toFloat()

            surfaceTexture = SurfaceTexture(texId).apply {
                setOnFrameAvailableListener({
                    synchronized(frameLock) {
                        frameAvailable = true
                        frameLock.notifyAll()
                    }
                }, Handler(thread.looper))
            }
            surface = Surface(surfaceTexture)
            codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec.configure(format, surface, null, 0)
            codec.start()
        }

        fun advanceTo(targetTimeUs: Long) {
            var localTargetUs = max(0L, targetTimeUs - loopBaseUs)
            var guard = 0
            while (lastLocalPtsUs < localTargetUs && guard < 120) {
                guard++
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(2_000L)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!
                        val size = extractor.readSampleData(buf, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 2_000L)
                if (outIdx >= 0) {
                    val isEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    val pts = info.presentationTimeUs
                    val shouldRender = info.size > 0 && (pts >= localTargetUs - 25_000L || lastLocalPtsUs < 0L)
                    if (shouldRender) {
                        synchronized(frameLock) { frameAvailable = false }
                        codec.releaseOutputBuffer(outIdx, true)
                        synchronized(frameLock) {
                            val deadline = System.currentTimeMillis() + 120L
                            while (!frameAvailable && System.currentTimeMillis() < deadline) {
                                frameLock.wait(15L)
                            }
                        }
                        runCatching {
                            surfaceTexture.updateTexImage()
                            surfaceTexture.getTransformMatrix(stMatrix)
                        }
                        lastLocalPtsUs = pts
                    } else {
                        codec.releaseOutputBuffer(outIdx, false)
                        if (info.size > 0) lastLocalPtsUs = pts
                    }
                    if (isEos) {
                        extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                        codec.flush()
                        inputDone = false
                        loopBaseUs = targetTimeUs
                        lastLocalPtsUs = -1L
                        localTargetUs = 0L
                        break
                    }
                }
            }
        }

        fun release() {
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { extractor.release() }
            runCatching { surface.release() }
            runCatching { surfaceTexture.release() }
            runCatching { thread.quitSafely() }
            runCatching { GLES20.glDeleteTextures(1, intArrayOf(texId), 0) }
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

        private const val FRAGMENT_SHADER_WITH_OVERLAY = """
            #version 100
            #extension GL_OES_EGL_image_external : require
            precision highp float;
            uniform sampler2D uTexSampler;
            uniform samplerExternalOES uOverlaySampler;
            uniform mat4 uOverlayMatrix;
            uniform float uTimeSec;
            uniform float uTexAspect;
            uniform float uOverlayAspect;
            uniform int uMoveCorners;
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

                float boxW = 1.0;
                float boxH = 1.0;
                float boxX = 0.0;
                float boxY = 0.0;

                if (uMoveCorners == 1) {
                    boxW = 0.36;
                    boxH = boxW * (uTexAspect / max(uOverlayAspect, 0.1));
                    if (boxH > 0.32) {
                        boxH = 0.32;
                        boxW = boxH * (uOverlayAspect / max(uTexAspect, 0.1));
                    }
                    float m = 0.04;
                    float maxX = max(m, 1.0 - m - boxW);
                    float maxY = max(m, 1.0 - m - boxH);
                    float p = fract(uTimeSec / 16.0) * 4.0;
                    if (p < 1.0) {
                        float t = smoothstep(0.55, 0.95, p);
                        boxX = mix(m, maxX, t);
                        boxY = maxY;
                    } else if (p < 2.0) {
                        float t = smoothstep(1.55, 1.95, p);
                        boxX = maxX;
                        boxY = mix(maxY, m, t);
                    } else if (p < 3.0) {
                        float t = smoothstep(2.55, 2.95, p);
                        boxX = mix(maxX, m, t);
                        boxY = m;
                    } else {
                        float t = smoothstep(3.55, 3.95, p);
                        boxX = m;
                        boxY = mix(m, maxY, t);
                    }
                }

                if (uv.x >= boxX && uv.x <= boxX + boxW && uv.y >= boxY && uv.y <= boxY + boxH) {
                    vec2 localUv = vec2((uv.x - boxX) / boxW, (uv.y - boxY) / boxH);
                    vec4 mappedUv = uOverlayMatrix * vec4(localUv, 0.0, 1.0);
                    vec4 ov = texture2D(uOverlaySampler, clamp(mappedUv.xy, 0.0, 1.0));
                    float ovLuma = max(ov.r, max(ov.g, ov.b));
                    float ovAlpha = smoothstep(0.08, 0.26, ovLuma);
                    baseRgb = mix(baseRgb, ov.rgb, ovAlpha);
                }

                gl_FragColor = vec4(baseRgb, orig.a);
            }
        """
    }
}