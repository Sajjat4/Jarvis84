package com.jarvis.assistant.automation.video.motion

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Build
import android.util.Log
import android.view.Surface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Hardware-accelerated H.264 (video/avc) + AAC (audio/mp4a-latm) MediaCodec + MediaMuxer Engine.
 * Supports 720p/1080p/4K hardware-verified resolutions, 24/30/60 FPS, and dual-track MP4 muxing.
 */
class LocalMediaCodecRenderEngine(
    private val context: Context,
    private val motionGraphicsEngine: MotionGraphicsEngine
) {

    companion object {
        private const val TAG = "LocalRenderEngine"
        private const val MIME_TYPE_AVC = "video/avc"
        private const val MIME_TYPE_AAC = "audio/mp4a-latm"
        private const val I_FRAME_INTERVAL = 1
    }

    interface RenderProgressListener {
        fun onProgress(percentage: Int, messageBn: String)
    }

    data class EncoderCapabilities(
        val supportsAvc: Boolean,
        val supportsAac: Boolean,
        val maxVideoWidth: Int,
        val maxVideoHeight: Int,
        val supports1080p: Boolean,
        val supports4k: Boolean
    )

    fun getSupportedCapabilities(): EncoderCapabilities {
        var maxW = 1920
        var maxH = 1080
        var hasAvc = false
        var hasAac = false

        try {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            for (info in list) {
                if (!info.isEncoder) continue
                if (info.supportedTypes.any { it.equals(MIME_TYPE_AVC, ignoreCase = true) }) {
                    hasAvc = true
                    val vCaps = info.getCapabilitiesForType(MIME_TYPE_AVC).videoCapabilities
                    if (vCaps != null) {
                        maxW = maxOf(maxW, vCaps.supportedWidths.upper)
                        maxH = maxOf(maxH, vCaps.supportedHeights.upper)
                    }
                }
                if (info.supportedTypes.any { it.equals(MIME_TYPE_AAC, ignoreCase = true) }) {
                    hasAac = true
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Codec capability probe warning: ${e.message}")
        }

        return EncoderCapabilities(
            supportsAvc = hasAvc,
            supportsAac = hasAac,
            maxVideoWidth = maxW,
            maxVideoHeight = maxH,
            supports1080p = maxW >= 1920 || maxH >= 1920,
            supports4k = maxW >= 3840 || maxH >= 3840
        )
    }

    suspend fun renderBundleVideo(
        bundle: MotionProjectBundle,
        outputFile: File,
        resolutionPreset: ResolutionPreset = bundle.metadata.resolutionPreset,
        frameRate: FrameRateOption = bundle.metadata.frameRate,
        masterAudioFile: File? = null,
        listener: RenderProgressListener? = null,
        awaitIfPaused: (suspend () -> Unit)? = null
    ): Boolean = withContext(Dispatchers.IO) {
        val scenes = bundle.scenes
        if (scenes.isEmpty()) return@withContext false

        val caps = getSupportedCapabilities()
        val effectivePreset = if (resolutionPreset == ResolutionPreset.UHD_4K && !caps.supports4k) {
            ResolutionPreset.FHD_1080P
        } else {
            resolutionPreset
        }

        val (rawW, rawH) = bundle.metadata.aspectRatio.dimensionsFor(effectivePreset)
        val width = (rawW and 1.inv()).coerceAtLeast(360)
        val height = (rawH and 1.inv()).coerceAtLeast(360)
        val fps = frameRate.fps.coerceIn(24, 60)

        val totalDurationMs = scenes.sumOf { it.durationMs }.coerceAtLeast(3000L)
        val totalFrames = ((totalDurationMs * fps) / 1000L).toInt().coerceAtLeast(fps * 2)

        outputFile.parentFile?.mkdirs()
        val tempVideoFile = File(outputFile.parentFile, "${outputFile.nameWithoutExtension}_vtmp.mp4")
        val tempAudioFile = File(outputFile.parentFile, "${outputFile.nameWithoutExtension}_atmp.m4a")

        listener?.onProgress(55, "হাই-কোয়ালিটি ${width}x${height} @ ${fps}fps বাফার তৈরি হচ্ছে...")

        try {
            val videoOk = encodeVideoTrack(bundle, width, height, fps, effectivePreset.bitrateBps, totalFrames, totalDurationMs, tempVideoFile, listener, awaitIfPaused)
            if (!videoOk || !tempVideoFile.exists() || tempVideoFile.length() < 1024L) {
                return@withContext false
            }

            awaitIfPaused?.invoke()
            coroutineContext.ensureActive()

            if (masterAudioFile != null && masterAudioFile.exists() && masterAudioFile.length() > 128L && caps.supportsAac) {
                listener?.onProgress(82, "৫-ট্র্যাক মাস্টার অডিও AAC-তে এনকোড হচ্ছে...")
                val aacOk = encodeWavToAacM4a(masterAudioFile, tempAudioFile)
                if (aacOk && tempAudioFile.exists() && tempAudioFile.length() > 128L) {
                    awaitIfPaused?.invoke()
                    coroutineContext.ensureActive()
                    listener?.onProgress(87, "ভিডিও ও অডিও একসাথে চূড়ান্ত MP4 কনটেইনারে মার্জ হচ্ছে...")
                    val muxOk = muxVideoAndAudio(tempVideoFile, tempAudioFile, outputFile)
                    if (muxOk && outputFile.exists() && outputFile.length() > 2048L) {
                        return@withContext true
                    }
                }
            }

            // Fallback copy if no audio provided or AAC track unavailable
            tempVideoFile.copyTo(outputFile, overwrite = true)
            outputFile.exists() && outputFile.length() > 2048L
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Hardware render failed: ${e.message}", e)
            false
        } finally {
            runCatching { tempVideoFile.delete() }
            runCatching { tempAudioFile.delete() }
        }
    }

    private suspend fun encodeVideoTrack(
        bundle: MotionProjectBundle,
        width: Int,
        height: Int,
        fps: Int,
        bitRate: Int,
        totalFrames: Int,
        totalDurationMs: Long,
        targetVideoFile: File,
        listener: RenderProgressListener?,
        awaitIfPaused: (suspend () -> Unit)? = null
    ): Boolean {
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var trackIndex = -1
        var muxerStarted = false
        var eglBlitter: EglSurfaceBlitter? = null
        var frameBitmap: Bitmap? = null

        return try {
            val format = MediaFormat.createVideoFormat(MIME_TYPE_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL)
            }

            encoder = MediaCodec.createEncoderByType(MIME_TYPE_AVC)
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val inputSurface = encoder.createInputSurface()
            encoder.start()

            eglBlitter = runCatching { EglSurfaceBlitter(inputSurface, width, height) }.getOrNull()
            if (eglBlitter != null) {
                frameBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            }

            muxer = MediaMuxer(targetVideoFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val bufferInfo = MediaCodec.BufferInfo()
            var lastSceneIdxMarked = -1

            for (frameIdx in 0 until totalFrames) {
                awaitIfPaused?.invoke()
                kotlin.coroutines.coroutineContext.ensureActive()
                val timelineMs = (frameIdx * 1000L) / fps
                val ptsNanos = (frameIdx.toLong() * 1_000_000_000L) / fps

                if (eglBlitter != null && frameBitmap != null) {
                    val c = Canvas(frameBitmap)
                    motionGraphicsEngine.renderCompositionAtMs(
                        canvas = c,
                        width = width,
                        height = height,
                        bundle = bundle,
                        timelineMs = timelineMs,
                        isDraftPreview = false
                    )
                    eglBlitter.drawBitmapWithPts(frameBitmap, ptsNanos)
                } else {
                    val surfaceCanvas = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        inputSurface.lockHardwareCanvas()
                    } else {
                        inputSurface.lockCanvas(null)
                    }
                    try {
                        motionGraphicsEngine.renderCompositionAtMs(
                            canvas = surfaceCanvas,
                            width = width,
                            height = height,
                            bundle = bundle,
                            timelineMs = timelineMs,
                            isDraftPreview = false
                        )
                    } finally {
                        inputSurface.unlockCanvasAndPost(surfaceCanvas)
                    }
                }

                // Update scene render checkpoints cleanly as encoding finishes each scene
                val curIdx = bundle.scenes.indexOfLast { timelineMs >= it.startMs }
                if (curIdx > lastSceneIdxMarked && lastSceneIdxMarked in bundle.scenes.indices) {
                    bundle.scenes[lastSceneIdxMarked].isRendered = true
                }
                lastSceneIdxMarked = curIdx

                drainEncoder(encoder, muxer, bufferInfo, false, trackIndex, muxerStarted) { newIdx ->
                    trackIndex = newIdx
                    muxerStarted = true
                }

                if (frameIdx % maxOf(10, fps / 2) == 0) {
                    val pct = 58 + ((frameIdx.toFloat() / totalFrames) * 24).toInt()
                    val sec = timelineMs / 1000L
                    listener?.onProgress(pct, "মোশন গ্রাফিক্স ও VFX রেন্ডার হচ্ছে ($sec/${totalDurationMs / 1000}s)...")
                }
            }
            if (lastSceneIdxMarked in bundle.scenes.indices) {
                bundle.scenes[lastSceneIdxMarked].isRendered = true
            }

            encoder.signalEndOfInputStream()
            drainEncoder(encoder, muxer, bufferInfo, true, trackIndex, muxerStarted) { newIdx ->
                trackIndex = newIdx
                muxerStarted = true
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "Video track encoding error: ${e.message}", e)
            false
        } finally {
            runCatching { frameBitmap?.recycle() }
            runCatching { eglBlitter?.release() }
            runCatching { encoder?.stop(); encoder?.release() }
            runCatching { if (muxerStarted) muxer?.stop(); muxer?.release() }
        }
    }

    /**
     * EGL14 + GLES20 textured quad blitter that stamps deterministic exact nanosecond PTS
     * on every encoded frame via EGLExt.eglPresentationTimeANDROID so output MP4 duration
     * matches TotalFrames / FPS cleanly with zero wall-clock drift.
     */
    private class EglSurfaceBlitter(inputSurface: Surface, private val w: Int, private val h: Int) {
        private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        private var programId = 0
        private var texId = 0

        private val quadCoords = floatArrayOf(
            -1f, -1f, 0f, 1f,
             1f, -1f, 1f, 1f,
            -1f,  1f, 0f, 0f,
             1f,  1f, 1f, 0f
        )
        private val vertexBuf: FloatBuffer = ByteBuffer.allocateDirect(quadCoords.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(quadCoords); position(0) }

        init {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            val version = IntArray(2)
            check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) { "eglInitialize failed" }

            val attribList = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                0x3142, 1, // EGL_RECORDABLE_ANDROID
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            check(EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0)) { "eglChooseConfig failed" }

            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            check(eglContext != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }

            val surfAttribs = intArrayOf(EGL14.EGL_NONE)
            eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], inputSurface, surfAttribs, 0)
            check(eglSurface != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface failed" }
            check(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) { "eglMakeCurrent failed" }

            val vShader = compileShader(
                GLES20.GL_VERTEX_SHADER,
                "attribute vec2 aPos; attribute vec2 aTex; varying vec2 vTex; void main(){ gl_Position = vec4(aPos,0.0,1.0); vTex = aTex; }"
            )
            val fShader = compileShader(
                GLES20.GL_FRAGMENT_SHADER,
                "precision mediump float; varying vec2 vTex; uniform sampler2D uTex; void main(){ gl_FragColor = texture2D(uTex, vTex); }"
            )
            programId = GLES20.glCreateProgram()
            GLES20.glAttachShader(programId, vShader)
            GLES20.glAttachShader(programId, fShader)
            GLES20.glLinkProgram(programId)

            val texArr = IntArray(1)
            GLES20.glGenTextures(1, texArr, 0)
            texId = texArr[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glViewport(0, 0, w, h)
        }

        fun drawBitmapWithPts(bmp: Bitmap, ptsNanos: Long) {
            GLES20.glUseProgram(programId)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)

            val aPos = GLES20.glGetAttribLocation(programId, "aPos")
            val aTex = GLES20.glGetAttribLocation(programId, "aTex")
            val uTex = GLES20.glGetUniformLocation(programId, "uTex")
            GLES20.glUniform1i(uTex, 0)

            vertexBuf.position(0)
            GLES20.glEnableVertexAttribArray(aPos)
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, vertexBuf)

            vertexBuf.position(2)
            GLES20.glEnableVertexAttribArray(aTex)
            GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, vertexBuf)

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, ptsNanos)
            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        }

        fun release() {
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglTerminate(eglDisplay)
            }
            eglDisplay = EGL14.EGL_NO_DISPLAY
            eglContext = EGL14.EGL_NO_CONTEXT
            eglSurface = EGL14.EGL_NO_SURFACE
        }

        private fun compileShader(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src)
            GLES20.glCompileShader(s)
            return s
        }
    }

    private fun encodeWavToAacM4a(wavFile: File, outputM4a: File): Boolean {
        val samples = SoundDesignEngine.readWavSamples(wavFile) ?: return false
        if (samples.isEmpty()) return false

        val pcmBytes = ByteArray(samples.size * 2)
        ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(samples)

        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var audioTrackIdx = -1
        var muxerStarted = false

        return try {
            val format = MediaFormat.createAudioFormat(MIME_TYPE_AAC, SoundDesignEngine.SAMPLE_RATE, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
            }

            encoder = MediaCodec.createEncoderByType(MIME_TYPE_AAC)
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()

            muxer = MediaMuxer(outputM4a.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val bufferInfo = MediaCodec.BufferInfo()

            var byteOffset = 0
            var totalSamplesFed = 0L
            var inputDone = false

            while (true) {
                if (!inputDone) {
                    val inIdx = encoder.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = encoder.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            inBuf.clear()
                            val chunkSize = minOf(inBuf.capacity(), pcmBytes.size - byteOffset)
                            val ptsUs = (totalSamplesFed * 1_000_000L) / SoundDesignEngine.SAMPLE_RATE
                            if (chunkSize <= 0) {
                                encoder.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                inBuf.put(pcmBytes, byteOffset, chunkSize)
                                encoder.queueInputBuffer(inIdx, 0, chunkSize, ptsUs, 0)
                                byteOffset += chunkSize
                                totalSamplesFed += (chunkSize / 2)
                            }
                        }
                    }
                }

                val outIdx = encoder.dequeueOutputBuffer(bufferInfo, 10_000L)
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (!muxerStarted) {
                        audioTrackIdx = muxer.addTrack(encoder.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                } else if (outIdx >= 0) {
                    val outBuf = encoder.getOutputBuffer(outIdx)
                    if (outBuf != null && (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && bufferInfo.size > 0) {
                        if (muxerStarted && audioTrackIdx >= 0) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            muxer.writeSampleData(audioTrackIdx, outBuf, bufferInfo)
                        }
                    }
                    encoder.releaseOutputBuffer(outIdx, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        break
                    }
                }
            }
            muxerStarted
        } catch (e: Exception) {
            Log.e(TAG, "AAC encoding error: ${e.message}", e)
            false
        } finally {
            runCatching { encoder?.stop(); encoder?.release() }
            runCatching { if (muxerStarted) muxer?.stop(); muxer?.release() }
        }
    }

    private fun muxVideoAndAudio(videoMp4: File, audioM4a: File, finalMp4: File): Boolean {
        val vExtractor = MediaExtractor()
        val aExtractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var muxerStarted = false

        return try {
            vExtractor.setDataSource(videoMp4.absolutePath)
            aExtractor.setDataSource(audioM4a.absolutePath)

            var vSrcTrack = -1
            for (i in 0 until vExtractor.trackCount) {
                val fmt = vExtractor.getTrackFormat(i)
                if (fmt.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                    vSrcTrack = i
                    vExtractor.selectTrack(i)
                    break
                }
            }

            var aSrcTrack = -1
            for (i in 0 until aExtractor.trackCount) {
                val fmt = aExtractor.getTrackFormat(i)
                if (fmt.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                    aSrcTrack = i
                    aExtractor.selectTrack(i)
                    break
                }
            }

            if (vSrcTrack < 0 || aSrcTrack < 0) return false

            muxer = MediaMuxer(finalMp4.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val vDstTrack = muxer.addTrack(vExtractor.getTrackFormat(vSrcTrack))
            val aDstTrack = muxer.addTrack(aExtractor.getTrackFormat(aSrcTrack))
            muxer.start()
            muxerStarted = true

            val buffer = ByteBuffer.allocate(512 * 1024)
            val info = MediaCodec.BufferInfo()

            // Copy Video Track
            while (true) {
                val sampleSize = vExtractor.readSampleData(buffer, 0)
                if (sampleSize < 0) break
                info.offset = 0
                info.size = sampleSize
                info.presentationTimeUs = vExtractor.sampleTime
                info.flags = mapExtractorFlags(vExtractor.sampleFlags)
                muxer.writeSampleData(vDstTrack, buffer, info)
                vExtractor.advance()
            }

            // Copy Audio Track
            while (true) {
                val sampleSize = aExtractor.readSampleData(buffer, 0)
                if (sampleSize < 0) break
                info.offset = 0
                info.size = sampleSize
                info.presentationTimeUs = aExtractor.sampleTime
                info.flags = mapExtractorFlags(aExtractor.sampleFlags)
                muxer.writeSampleData(aDstTrack, buffer, info)
                aExtractor.advance()
            }

            true
        } catch (e: Exception) {
            Log.e(TAG, "MP4 dual-track muxing error: ${e.message}", e)
            false
        } finally {
            runCatching { vExtractor.release() }
            runCatching { aExtractor.release() }
            runCatching { if (muxerStarted) muxer?.stop(); muxer?.release() }
        }
    }

    private fun mapExtractorFlags(extractorFlags: Int): Int {
        var flags = 0
        if ((extractorFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
            flags = flags or MediaCodec.BUFFER_FLAG_KEY_FRAME
        }
        return flags
    }

    private fun drainEncoder(
        encoder: MediaCodec,
        muxer: MediaMuxer?,
        bufferInfo: MediaCodec.BufferInfo,
        endOfStream: Boolean,
        currentTrackIndex: Int,
        initialMuxerStarted: Boolean,
        onMuxerStarted: (Int) -> Unit
    ) {
        val timeoutUs = 10_000L
        var activeTrackIndex = currentTrackIndex
        var muxerReady = initialMuxerStarted

        while (true) {
            val encoderStatus = encoder.dequeueOutputBuffer(bufferInfo, timeoutUs)
            if (encoderStatus == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!endOfStream) break
            } else if (encoderStatus == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (muxer != null && !muxerReady) {
                    val newFormat = encoder.outputFormat
                    activeTrackIndex = muxer.addTrack(newFormat)
                    muxer.start()
                    muxerReady = true
                    onMuxerStarted(activeTrackIndex)
                }
            } else if (encoderStatus >= 0) {
                val encodedData = encoder.getOutputBuffer(encoderStatus)
                if (encodedData != null && (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && bufferInfo.size != 0) {
                    if (muxerReady && activeTrackIndex >= 0) {
                        encodedData.position(bufferInfo.offset)
                        encodedData.limit(bufferInfo.offset + bufferInfo.size)
                        muxer?.writeSampleData(activeTrackIndex, encodedData, bufferInfo)
                    }
                }
                encoder.releaseOutputBuffer(encoderStatus, false)
                if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    break
                }
            }
        }
    }
}
