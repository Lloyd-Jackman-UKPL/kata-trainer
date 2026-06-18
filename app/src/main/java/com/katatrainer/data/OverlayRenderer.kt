package com.katatrainer.data

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.opengl.*
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLContext
import javax.microedition.khronos.egl.EGLDisplay
import javax.microedition.khronos.egl.EGLSurface

/**
 * Renders the skeleton overlay onto a recorded video using MediaCodec + OpenGL ES.
 *
 * Pipeline: Decoder (Surface) → SurfaceTexture → GL texture → Shader (frame + skeleton overlay) → Encoder (Surface) → MediaMuxer
 *
 * Much faster than software bitmap approach — GPU compositing with no YUV round-trip.
 * A typical kata video (~30s at FHD) processes in near realtime on S24+.
 */
class OverlayRenderer(
    private val inputUri: Uri,
    private val landmarks: List<PoseSnapshot>,
    private val outputPath: String
) {
    private var cancelled = false

    fun cancel() { cancelled = true }

    fun render(
        context: android.content.Context,
        onProgress: (Float) -> Unit = {}
    ): File? {
        cancelled = false

        var extractor: MediaExtractor? = null
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var outputFile: File? = null
        var muxerStarted = false
        var muxerTrackIndex = -1
        var egl: EGLContext14? = null
        var sawInputEOS = false
        var lastFrameTimeUs = 0L

        try {
            // ── 1. Open input video ────────────────────────────────
            extractor = MediaExtractor()
            val uriStr = inputUri.toString()
            val fd = if (uriStr.startsWith("content://")) {
                context.contentResolver.openFileDescriptor(inputUri, "r")
            } else if (uriStr.startsWith("file://") || uriStr.startsWith("/")) {
                val path = if (uriStr.startsWith("file://")) uriStr.removePrefix("file://") else uriStr
                android.os.ParcelFileDescriptor.open(File(path), android.os.ParcelFileDescriptor.MODE_READ_ONLY)
            } else {
                Log.e(TAG, "Unsupported URI: $uriStr"); return null
            }
            ?: run { Log.e(TAG, "Failed to open input"); return null }

            extractor.setDataSource(fd!!.fileDescriptor)

            var videoTrackIndex = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                if (format.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                    videoTrackIndex = i
                    trackFormat = format
                }
            }
            if (videoTrackIndex < 0) { Log.e(TAG, "No video track"); return null }
            extractor.selectTrack(videoTrackIndex)

            val inFormat = trackFormat!!
            val videoWidth = inFormat.getInteger(MediaFormat.KEY_WIDTH)
            val videoHeight = inFormat.getInteger(MediaFormat.KEY_HEIGHT)
            val frameRate = if (inFormat.containsKey(MediaFormat.KEY_FRAME_RATE))
                inFormat.getInteger(MediaFormat.KEY_FRAME_RATE) else 30
            val durationUs = inFormat.getLong(MediaFormat.KEY_DURATION)
            Log.i(TAG, "Video: ${videoWidth}x$videoHeight @ ${frameRate}fps")

            // ── 2. Set up encoder (Surface input) ──────────────────
            val outputMime = MediaFormat.MIMETYPE_VIDEO_AVC
            encoder = MediaCodec.createEncoderByType(outputMime)

            val outFormat = MediaFormat.createVideoFormat(outputMime, videoWidth, videoHeight).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE,
                    if (videoWidth * videoHeight > 1280 * 720) 8_000_000 else 4_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            encoder.configure(outFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val encoderInputSurface = encoder.createInputSurface()
            encoder.start()

            // ── 3. Set up muxer ─────────────────────────────────────
            outputFile = File(outputPath)
            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            // ── 4. Set up decoder (Surface output → SurfaceTexture) ─
            val textureId = createOESTexture()
            val surfaceTexture = SurfaceTexture(textureId)
            surfaceTexture.setDefaultBufferSize(videoWidth, videoHeight)
            val decoderInputSurface = android.view.Surface(surfaceTexture)

            val inMime = inFormat.getString(MediaFormat.KEY_MIME) ?: MediaFormat.MIMETYPE_VIDEO_AVC
            decoder = MediaCodec.createDecoderByType(inMime)
            decoder.configure(inFormat, decoderInputSurface, null, 0)
            decoder.start()

            // ── 5. Set up EGL ───────────────────────────────────────
            val egl2 = EGLContext14()
            egl = egl2
            egl!!.initialize(encoderInputSurface, videoWidth, videoHeight)

            // ── 6. GL program for rendering camera frame ─────────────
            val frameProgram = createFrameProgram()

            // ── 7. Rendering loop ────────────────────────────────────
            var decoderOutputCount = 0
            var encoderDone = false
            val decoderInputBuffers = decoder.inputBuffers
            val bufferInfo = MediaCodec.BufferInfo()

            // Texture transform matrix from SurfaceTexture
            val texMatrix = FloatArray(16)

            while (!sawInputEOS || !encoderDone) {
                // Feed decoder
                if (!sawInputEOS) {
                    val inputIndex = decoder.dequeueInputBuffer(10_000L)
                    if (inputIndex >= 0) {
                        val inputBuf = decoderInputBuffers[inputIndex]!!
                        val sampleSize = extractor.readSampleData(inputBuf, 0)
                        if (sampleSize < 0) {
                            decoder.queueInputBuffer(inputIndex, 0, 0, 0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            sawInputEOS = true
                        } else {
                            decoder.queueInputBuffer(inputIndex, 0, sampleSize,
                                extractor.sampleTime, extractor.sampleFlags)
                            lastFrameTimeUs = extractor.sampleTime
                            extractor.advance()
                        }
                    }
                }

                // Poll decoder output
                val outIndex = decoder.dequeueOutputBuffer(bufferInfo, 10_000L)
                when {
                    outIndex >= 0 -> {
                        // Frame rendered to SurfaceTexture — release immediately
                        decoder.releaseOutputBuffer(outIndex, true) // true = render
                        decoderOutputCount++

                        // Actually render — wait for texture update
                        surfaceTexture.updateTexImage()
                        surfaceTexture.getTransformMatrix(texMatrix)

                        // Render frame + overlay to encoder surface
                        egl!!.makeCurrent()
                        GLES20.glViewport(0, 0, videoWidth, videoHeight)
                        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

                        // Draw video frame
                        drawFrame(frameProgram, textureId, texMatrix)

                        // Draw skeleton overlay
                        drawSkeletonGL(landmarks, lastFrameTimeUs, videoWidth, videoHeight)

                        // Swap → encoder gets the composited frame
                        egl!!.swapBuffers()

                        // Progress
                        if (durationUs > 0) {
                            onProgress(lastFrameTimeUs.toFloat() / durationUs)
                        }
                    }
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        // No output yet — may need to feed more input
                    }
                }

                // Poll encoder output
                val encoderBufferInfo = MediaCodec.BufferInfo()
                val encIndex = encoder.dequeueOutputBuffer(encoderBufferInfo, 10_000L)
                when {
                    encIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (!muxerStarted) {
                            muxerTrackIndex = muxer.addTrack(encoder.outputFormat)
                            muxer.start()
                            muxerStarted = true
                        }
                    }
                    encIndex >= 0 -> {
                        val encodedData = encoder.getOutputBuffer(encIndex)!!
                        if ((encoderBufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                            encoderBufferInfo.size = 0
                        }
                        if (encoderBufferInfo.size > 0 && muxerStarted) {
                            encodedData.position(encoderBufferInfo.offset)
                            encodedData.limit(encoderBufferInfo.offset + encoderBufferInfo.size)
                            muxer.writeSampleData(muxerTrackIndex, encodedData, encoderBufferInfo)
                        }
                        encoder.releaseOutputBuffer(encIndex, false)
                        if ((encoderBufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            encoderDone = true
                        }
                    }
                }

                // If decoder has no more frames, signal encoder EOS
                if (sawInputEOS && decoderOutputCount > 0 && !egl!!.signalEndOfStream) {
                    // Wait for decoder to drain all frames
                    // After last decode frame, send EOS to encoder
                    var drained = false
                    var drainAttempts = 0
                    while (!drained && drainAttempts < 10) {
                        val idx = decoder.dequeueOutputBuffer(bufferInfo, 50_000L)
                        when {
                            idx >= 0 -> {
                                decoder.releaseOutputBuffer(idx, true)
                                decoderOutputCount++
                                surfaceTexture.updateTexImage()
                                surfaceTexture.getTransformMatrix(texMatrix)
                                egl!!.makeCurrent()
                                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                                drawFrame(frameProgram, textureId, texMatrix)
                                drawSkeletonGL(landmarks, lastFrameTimeUs, videoWidth, videoHeight)
                                egl!!.swapBuffers()
                                drainAttempts = 0
                            }
                            idx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                                drainAttempts++
                                Thread.sleep(10)
                            }
                            else -> { drained = true }
                        }
                    }
                    egl!!.signalEndOfStream = true
                    encoder.signalEndOfInputStream()
                }
            }

            Log.i(TAG, "Rendered $decoderOutputCount frames")
            onProgress(1f)
            fd?.close()

        } catch (e: Exception) {
            Log.e(TAG, "Render failed", e)
            outputFile?.delete()
            return null
        } finally {
            try { decoder?.stop(); decoder?.release() } catch (_: Exception) {}
            try { encoder?.stop(); encoder?.release() } catch (_: Exception) {}
            try { extractor?.release() } catch (_: Exception) {}
            try { muxer?.apply { if (muxerStarted) stop(); release() } } catch (_: Exception) {}
            try { egl?.release() } catch (_: Exception) {}
        }

        return if (!cancelled && outputFile?.exists() == true && outputFile.length() > 0) outputFile else null
    }

    // ── OpenGL Helpers ──────────────────────────────────────────────

    private fun createOESTexture(): Int {
        val texIds = IntArray(1)
        GLES20.glGenTextures(1, texIds, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texIds[0])
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return texIds[0]
    }

    private val VERTEX_SHADER = """
        attribute vec4 aPosition;
        attribute vec2 aTexCoord;
        varying vec2 vTexCoord;
        uniform mat4 uTexMatrix;
        void main() {
            gl_Position = aPosition;
            vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
        }
    """.trimIndent()

    private val FRAGMENT_SHADER = """
        #extension GL_OES_EGL_image_external : require
        precision mediump float;
        varying vec2 vTexCoord;
        uniform samplerExternalOES uTexture;
        void main() {
            gl_FragColor = texture2D(uTexture, vTexCoord);
        }
    """.trimIndent()

    private data class FrameProgram(val program: Int, val aPosition: Int, val aTexCoord: Int, val uTexture: Int, val uTexMatrix: Int)

    private fun createFrameProgram(): FrameProgram {
        val program = GLES20.glCreateProgram()
        val vertex = loadShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fragment = loadShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        GLES20.glAttachShader(program, vertex)
        GLES20.glAttachShader(program, fragment)
        GLES20.glLinkProgram(program)

        return FrameProgram(
            program = program,
            aPosition = GLES20.glGetAttribLocation(program, "aPosition"),
            aTexCoord = GLES20.glGetAttribLocation(program, "aTexCoord"),
            uTexture = GLES20.glGetUniformLocation(program, "uTexture"),
            uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix")
        )
    }

    private val QUAD_VERTICES = floatArrayOf(
        -1f, -1f, 0f, 0f, 0f,
         1f, -1f, 0f, 1f, 0f,
        -1f,  1f, 0f, 0f, 1f,
         1f,  1f, 0f, 1f, 1f
    )

    private fun drawFrame(prog: FrameProgram, textureId: Int, texMatrix: FloatArray) {
        GLES20.glUseProgram(prog.program)

        val quad = ByteBuffer.allocateDirect(QUAD_VERTICES.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()
        quad.put(QUAD_VERTICES).position(0)

        quad.position(0)
        GLES20.glVertexAttribPointer(prog.aPosition, 3, GLES20.GL_FLOAT, false, 20, quad)
        GLES20.glEnableVertexAttribArray(prog.aPosition)

        quad.position(3)
        GLES20.glVertexAttribPointer(prog.aTexCoord, 2, GLES20.GL_FLOAT, false, 20, quad)
        GLES20.glEnableVertexAttribArray(prog.aTexCoord)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glUniform1i(prog.uTexture, 0)

        GLES20.glUniformMatrix4fv(prog.uTexMatrix, 1, false, texMatrix, 0)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(prog.aPosition)
        GLES20.glDisableVertexAttribArray(prog.aTexCoord)
        GLES20.glUseProgram(0)
    }

    // ── Skeleton overlay in GL ──────────────────────────────────────

    private val OVERLAY_VERTEX = """
        attribute vec2 aVertex;
        uniform vec2 uScale;
        uniform vec2 uOffset;
        uniform float uPointSize;
        void main() {
            vec2 pos = aVertex * uScale + uOffset;
            gl_Position = vec4(pos, 0.0, 1.0);
            gl_PointSize = uPointSize;
        }
    """.trimIndent()

    private val OVERLAY_FRAGMENT = """
        precision mediump float;
        uniform vec4 uColor;
        void main() {
            gl_FragColor = uColor;
        }
    """.trimIndent()

    private var overlayProgram: Int = 0
    private var overlayAVertex: Int = 0
    private var overlayUScale: Int = 0
    private var overlayUOffset: Int = 0
    private var overlayUColor: Int = 0
    private var overlayUPointSize: Int = 0
    private var overlayInitialized = false

    private fun ensureOverlayProgram() {
        if (overlayInitialized) return
        overlayProgram = GLES20.glCreateProgram()
        val v = loadShader(GLES20.GL_VERTEX_SHADER, OVERLAY_VERTEX)
        val f = loadShader(GLES20.GL_FRAGMENT_SHADER, OVERLAY_FRAGMENT)
        GLES20.glAttachShader(overlayProgram, v)
        GLES20.glAttachShader(overlayProgram, f)
        GLES20.glLinkProgram(overlayProgram)

        overlayAVertex = GLES20.glGetAttribLocation(overlayProgram, "aVertex")
        overlayUScale = GLES20.glGetUniformLocation(overlayProgram, "uScale")
        overlayUOffset = GLES20.glGetUniformLocation(overlayProgram, "uOffset")
        overlayUColor = GLES20.glGetUniformLocation(overlayProgram, "uColor")
        overlayUPointSize = GLES20.glGetUniformLocation(overlayProgram, "uPointSize")
        overlayInitialized = true
    }

    private fun drawSkeletonGL(
        landmarks: List<PoseSnapshot>,
        timeUs: Long,
        videoWidth: Int,
        videoHeight: Int
    ) {
        val timeMs = timeUs / 1000
        val snapshot = findClosestFrame(landmarks, timeMs) ?: return

        val lmMap = snapshot.landmarks.associate { it.type to (it.x to it.y) }
        if (lmMap.isEmpty()) return

        ensureOverlayProgram()
        GLES20.glUseProgram(overlayProgram)

        // Scale from 640x480 preview space → GL NDC (-1..1)
        // Also mirror x for front camera
        val scaleFactorX = 2f / 640f
        val scaleFactorY = 2f / 480f
        GLES20.glUniform2f(overlayUScale, scaleFactorX, -scaleFactorY)  // flip Y because GL y-up
        GLES20.glUniform2f(overlayUOffset, -1f, 1f)  // offset to top-left

        // Helper: get landmark position in GL NDC
        fun glPos(type: Int): Pair<Float, Float>? {
            val pair = lmMap[type] ?: return null
            val glX = (pair.first * scaleFactorX) - 1f
            val glY = 1f - (pair.second * scaleFactorY)  // GL y-up vs screen y-down
            return glX to glY
        }

        // ── Draw connections (lines) ──
        GLES20.glUniform4f(overlayUColor, 0f, 1f, 0f, 1f)  // green

        val lineBuffer = ByteBuffer.allocateDirect(CONNECTIONS_OVERLAY.size * 4 * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()

        for ((a, b) in CONNECTIONS_OVERLAY) {
            val p1 = glPos(a) ?: continue
            val p2 = glPos(b) ?: continue
            lineBuffer.put(p1.first).put(p1.second)
            lineBuffer.put(p2.first).put(p2.second)
        }
        lineBuffer.position(0)

        if (lineBuffer.remaining() >= 4) {
            GLES20.glVertexAttribPointer(overlayAVertex, 2, GLES20.GL_FLOAT, false, 0, lineBuffer)
            GLES20.glEnableVertexAttribArray(overlayAVertex)
            GLES20.glLineWidth(8f)
            GLES20.glDrawArrays(GLES20.GL_LINES, 0, lineBuffer.remaining() / 2)
            GLES20.glDisableVertexAttribArray(overlayAVertex)
        }

        // ── Draw joints (points) ──
        GLES20.glUniform4f(overlayUColor, 0f, 1f, 1f, 1f)  // cyan

        val pointBuffer = ByteBuffer.allocateDirect(lmMap.size * 2 * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()

        for (pair in lmMap.values) {
            val glX = (pair.first * scaleFactorX) - 1f
            val glY = 1f - (pair.second * scaleFactorY)
            pointBuffer.put(glX).put(glY)
        }
        pointBuffer.position(0)

        if (pointBuffer.remaining() >= 2) {
            GLES20.glVertexAttribPointer(overlayAVertex, 2, GLES20.GL_FLOAT, false, 0, pointBuffer)
            GLES20.glEnableVertexAttribArray(overlayAVertex)
            GLES20.glUniform1f(overlayUPointSize, 16f)
            GLES20.glDrawArrays(GLES20.GL_POINTS, 0, pointBuffer.remaining() / 2)
            GLES20.glDisableVertexAttribArray(overlayAVertex)
        }

        GLES20.glUseProgram(0)
    }

    // ── Utility ─────────────────────────────────────────────────────

    private fun loadShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            Log.e(TAG, "Shader compile: ${GLES20.glGetShaderInfoLog(shader)}")
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    private fun findClosestFrame(frames: List<PoseSnapshot>, timeMs: Long): PoseSnapshot? {
        if (frames.isEmpty()) return null
        var best = frames[0]
        var bestDist = kotlin.math.abs(best.elapsedMs - timeMs)
        for (i in 1 until frames.size) {
            val dist = kotlin.math.abs(frames[i].elapsedMs - timeMs)
            if (dist < bestDist) {
                best = frames[i]
                bestDist = dist
            }
        }
        return best
    }

    companion object {
        private const val TAG = "OverlayRenderer"

        /** Same connection pairs as SkeletonOverlay.kt (landmark type constants). */
        private val CONNECTIONS_OVERLAY = listOf(
            11 to 12, 11 to 23, 12 to 24, 23 to 24,
            11 to 13, 13 to 15, 12 to 14, 14 to 16,
            23 to 25, 25 to 27, 27 to 29, 27 to 31,
            24 to 26, 26 to 28, 28 to 30, 28 to 32,
            0 to 1, 0 to 2, 1 to 3, 2 to 4
        )
    }
}

/**
 * Helper to manage EGL context for offscreen rendering to encoder surface.
 */
private class EGLContext14 {
    private val egl = EGLContext.getEGL() as EGL10
    private var eglDisplay: EGLDisplay? = null
    private var eglContext: EGLContext? = null
    private var eglSurface: EGLSurface? = null
    var signalEndOfStream = false

    fun initialize(targetSurface: android.view.Surface, width: Int, height: Int) {
        eglDisplay = egl.eglGetDisplay(EGL10.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        egl.eglInitialize(eglDisplay, version)

        val configAttr = intArrayOf(
            EGL10.EGL_SURFACE_TYPE, EGL10.EGL_WINDOW_BIT,
            EGL10.EGL_RENDERABLE_TYPE, 4,  // EGL_OPENGL_ES2_BIT
            EGL10.EGL_RED_SIZE, 8,
            EGL10.EGL_GREEN_SIZE, 8,
            EGL10.EGL_BLUE_SIZE, 8,
            EGL10.EGL_ALPHA_SIZE, 8,
            EGL10.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        egl.eglChooseConfig(eglDisplay, configAttr, configs, 1, numConfigs)
        if (numConfigs[0] == 0) throw RuntimeException("No EGL config found")

        val ctxAttr = intArrayOf(
            0x3098, 2,  // EGL_CONTEXT_CLIENT_VERSION 2
            EGL10.EGL_NONE
        )
        eglContext = egl.eglCreateContext(eglDisplay, configs[0], EGL10.EGL_NO_CONTEXT, ctxAttr)

        eglSurface = egl.eglCreateWindowSurface(eglDisplay, configs[0], targetSurface, null)
        makeCurrent()
    }

    fun makeCurrent() {
        egl.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
    }

    fun swapBuffers(): Boolean {
        val result = egl.eglSwapBuffers(eglDisplay, eglSurface)
        // After swap, signal encoder
        return result
    }

    fun release() {
        try {
            egl.eglMakeCurrent(eglDisplay, EGL10.EGL_NO_SURFACE, EGL10.EGL_NO_SURFACE, EGL10.EGL_NO_CONTEXT)
            egl.eglDestroySurface(eglDisplay, eglSurface)
            egl.eglDestroyContext(eglDisplay, eglContext)
            egl.eglTerminate(eglDisplay)
        } catch (_: Exception) {}
    }
}