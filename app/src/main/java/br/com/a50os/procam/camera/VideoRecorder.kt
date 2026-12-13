package br.com.a50os.procam.camera

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.view.Surface
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class VideoRecorder(
    private val context: Context,
    val width: Int = 1080,
    val height: Int = 1920,
    private val hasAudioPermission: Boolean
) {
    private var videoCodec: MediaCodec? = null
    private var audioCodec: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var audioThread: Thread? = null
    private var muxer: MediaMuxer? = null
    private var pfd: ParcelFileDescriptor? = null
    private var mediaUri: Uri? = null
    var outputDisplayName: String = ""
        private set

    var inputSurface: Surface? = null
        private set

    private val muxerLock = Any()
    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var audioEnabled = false
    @Volatile private var muxerStarted = false
    @Volatile private var isRecording = false

    private val videoBufferInfo = MediaCodec.BufferInfo()
    private val audioBufferInfo = MediaCodec.BufferInfo()
    var startBootNs: Long = 0L
        private set
    private var startElapsedUs = 0L
    private var firstVideoPtsUs = -1L
    private var lastVideoPtsUs = -1L
    private var lastAudioPtsUs = -1L

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        return runCatching {
            val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            outputDisplayName = "A50_VID_$ts.mp4"

            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, outputDisplayName)
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/A50ProCam")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: return false
            mediaUri = uri
            val fd = context.contentResolver.openFileDescriptor(uri, "rw") ?: return false
            pfd = fd
            muxer = MediaMuxer(fd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            val vFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, 14_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            val vCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
                configure(vFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                inputSurface = createInputSurface()
                start()
            }
            videoCodec = vCodec

            if (hasAudioPermission) {
                setupAudio()
            }

            startBootNs = SystemClock.elapsedRealtimeNanos()
            startElapsedUs = startBootNs / 1000L
            firstVideoPtsUs = -1L
            lastVideoPtsUs = -1L
            lastAudioPtsUs = -1L
            isRecording = true

            if (audioEnabled) {
                audioRecord?.startRecording()
                audioThread = Thread({ runAudioLoop() }, "AudioRecThread").apply { start() }
            }
            true
        }.getOrElse {
            cleanupOnFailure()
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun setupAudio() {
        runCatching {
            val sampleRate = 48_000
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) return
            val rec = AudioRecord(
                MediaRecorder.AudioSource.CAMCORDER,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                return
            }

            val aFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
            }
            val aCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                configure(aFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }
            audioRecord = rec
            audioCodec = aCodec
            audioEnabled = true
        }
    }

    fun drainVideoEncoder(endOfStream: Boolean = false) {
        val codec = videoCodec ?: return
        if (endOfStream) {
            runCatching { codec.signalEndOfInputStream() }
        }
        val timeoutUs = if (endOfStream) 10_000L else 0L
        while (true) {
            val idx = try {
                codec.dequeueOutputBuffer(videoBufferInfo, timeoutUs)
            } catch (_: Exception) {
                break
            }
            when {
                idx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) break
                }
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    synchronized(muxerLock) {
                        if (videoTrackIndex < 0) {
                            videoTrackIndex = muxer?.addTrack(codec.outputFormat) ?: -1
                            maybeStartMuxerLocked()
                        }
                    }
                }
                idx >= 0 -> {
                    val buf = codec.getOutputBuffer(idx)
                    if (buf != null && (videoBufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && videoBufferInfo.size > 0) {
                        synchronized(muxerLock) {
                            if (muxerStarted && videoTrackIndex >= 0) {
                                if (firstVideoPtsUs < 0L) {
                                    firstVideoPtsUs = videoBufferInfo.presentationTimeUs
                                }
                                if (firstVideoPtsUs > 1_000_000L) {
                                    videoBufferInfo.presentationTimeUs = (videoBufferInfo.presentationTimeUs - firstVideoPtsUs).coerceAtLeast(0L)
                                }
                                if (videoBufferInfo.presentationTimeUs > lastVideoPtsUs) {
                                    lastVideoPtsUs = videoBufferInfo.presentationTimeUs
                                    buf.position(videoBufferInfo.offset)
                                    buf.limit(videoBufferInfo.offset + videoBufferInfo.size)
                                    muxer?.writeSampleData(videoTrackIndex, buf, videoBufferInfo)
                                }
                            }
                        }
                    }
                    codec.releaseOutputBuffer(idx, false)
                    if ((videoBufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                }
            }
        }
    }

    private fun runAudioLoop() {
        val rec = audioRecord ?: return
        val codec = audioCodec ?: return
        val pcmBuf = ByteArray(2048)

        while (isRecording) {
            val read = rec.read(pcmBuf, 0, pcmBuf.size)
            if (read > 0) {
                val inIdx = runCatching { codec.dequeueInputBuffer(10_000L) }.getOrElse { -1 }
                if (inIdx >= 0) {
                    val inBuf: ByteBuffer? = codec.getInputBuffer(inIdx)
                    if (inBuf != null) {
                        inBuf.clear()
                        inBuf.put(pcmBuf, 0, read)
                        val ptsUs = (SystemClock.elapsedRealtimeNanos() / 1000L) - startElapsedUs
                        codec.queueInputBuffer(inIdx, 0, read, ptsUs.coerceAtLeast(0L), 0)
                    }
                }
            }
            drainAudioEncoder(false)
        }

        val inIdx = runCatching { codec.dequeueInputBuffer(10_000L) }.getOrElse { -1 }
        if (inIdx >= 0) {
            val ptsUs = (SystemClock.elapsedRealtimeNanos() / 1000L) - startElapsedUs
            codec.queueInputBuffer(inIdx, 0, 0, ptsUs.coerceAtLeast(0L), MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        }
        drainAudioEncoder(true)
    }

    private fun drainAudioEncoder(endOfStream: Boolean) {
        val codec = audioCodec ?: return
        val timeoutUs = if (endOfStream) 10_000L else 0L
        while (true) {
            val idx = try {
                codec.dequeueOutputBuffer(audioBufferInfo, timeoutUs)
            } catch (_: Exception) {
                break
            }
            when {
                idx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) break
                }
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    synchronized(muxerLock) {
                        if (audioTrackIndex < 0) {
                            audioTrackIndex = muxer?.addTrack(codec.outputFormat) ?: -1
                            maybeStartMuxerLocked()
                        }
                    }
                }
                idx >= 0 -> {
                    val buf = codec.getOutputBuffer(idx)
                    if (buf != null && (audioBufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && audioBufferInfo.size > 0) {
                        synchronized(muxerLock) {
                            if (muxerStarted && audioTrackIndex >= 0 && audioBufferInfo.presentationTimeUs > lastAudioPtsUs) {
                                lastAudioPtsUs = audioBufferInfo.presentationTimeUs
                                buf.position(audioBufferInfo.offset)
                                buf.limit(audioBufferInfo.offset + audioBufferInfo.size)
                                muxer?.writeSampleData(audioTrackIndex, buf, audioBufferInfo)
                            }
                        }
                    }
                    codec.releaseOutputBuffer(idx, false)
                    if ((audioBufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                }
            }
        }
    }

    private fun maybeStartMuxerLocked() {
        if (muxerStarted) return
        val ready = videoTrackIndex >= 0 && (!audioEnabled || audioTrackIndex >= 0)
        if (ready) {
            muxer?.start()
            muxerStarted = true
        }
    }

    fun stop(): String {
        isRecording = false
        runCatching { audioThread?.join(1200) }
        audioThread = null

        drainVideoEncoder(endOfStream = true)

        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null

        runCatching { audioCodec?.stop() }
        runCatching { audioCodec?.release() }
        audioCodec = null

        runCatching { videoCodec?.stop() }
        runCatching { videoCodec?.release() }
        videoCodec = null

        runCatching { inputSurface?.release() }
        inputSurface = null

        synchronized(muxerLock) {
            if (muxerStarted) {
                runCatching { muxer?.stop() }
            }
            runCatching { muxer?.release() }
            muxer = null
            muxerStarted = false
        }

        runCatching { pfd?.close() }
        pfd = null

        mediaUri?.let { uri ->
            val done = ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 0)
            }
            runCatching { context.contentResolver.update(uri, done, null, null) }
        }
        return outputDisplayName
    }

    private fun cleanupOnFailure() {
        isRecording = false
        runCatching { audioRecord?.release() }
        runCatching { audioCodec?.release() }
        runCatching { videoCodec?.release() }
        runCatching { inputSurface?.release() }
        runCatching { muxer?.release() }
        runCatching { pfd?.close() }
        mediaUri?.let { runCatching { context.contentResolver.delete(it, null, null) } }
    }
}
