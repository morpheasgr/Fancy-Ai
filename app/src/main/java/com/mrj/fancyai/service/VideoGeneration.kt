package com.mrj.fancyai.service

import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.SystemClock
import com.mrj.fancyai.sd.DitBackend
import com.mrj.fancyai.sd.DitPower
import com.mrj.fancyai.sd.detectVideoModelKind
import com.mrj.fancyai.service.ImageService.Companion.OUTPUT_DIRECTORY
import com.mrj.fancyai.service.ImageService.Companion.TAG
import com.mrj.fancyai.service.ImageService.Output
import com.mrj.fancyai.util.AppLog
import com.mrj.fancyai.util.decodeImage
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/** Private folder holding the on-device video models (or stubs linking to them). */
internal const val VIDEO_MODELS_DIRECTORY = "video_models"

internal suspend fun ImageService.renderVideo(
    modelDir: String,
    outputPath: String,
    startImagePath: String,
    prompt: String,
    negativePrompt: String,
    width: Int,
    height: Int,
    frames: Int,
    fps: Int,
    steps: Int,
    cfg: Float,
    flowShift: Float,
    seed: Long,
    withAudio: Boolean,
    ditBackend: String,
    ditPower: String,
    onProgress: (Int) -> Unit,
    onPreview: ((Bitmap) -> Unit)?,
    loraPaths: List<String> = emptyList(),
    loraStrengths: FloatArray = FloatArray(0),
): Output {
    val model = privateInput(File(filesDir, VIDEO_MODELS_DIRECTORY), modelDir)
    checkNotNull(detectVideoModelKind(model)) { "${model.name} is not a video model." }
    val workDir = File(cacheDir, OUTPUT_DIRECTORY).apply { mkdirs() }
    val output = File(outputPath).canonicalFile
    require(output.parentFile?.canonicalFile == workDir.canonicalFile && output.extension.equals("mp4", ignoreCase = true)) {
        "Video output is outside private cache."
    }
    val start = startImagePath.takeIf(String::isNotBlank)?.let {
        val file = privateInput(workDir, it)
        decodeImage(this, Uri.fromFile(file)).asArgb8888().scaledTo(width, height)
    }
    AppLog.write(
        android.util.Log.INFO, TAG,
        "Preparing video model=${model.name} ${width}x$height frames=$frames fps=$fps steps=$steps cfg=$cfg " +
            "shift=$flowShift seed=$seed i2v=${start != null} audio=$withAudio backend=$ditBackend",
    )
    val stamp = SystemClock.elapsedRealtimeNanos()
    val framesFile = File(workDir, "video-$stamp.rgb")
    val audioFile = File(workDir, "video-$stamp.pcm")
    try {
        listOf(qnnSd15, mnnSd15, mnnSdxl).forEach { it.unload() }
        qnnSdxl.unload()
        currentCoroutineContext().ensureActive()
        check(
            ditEngine.ensureLoaded(
                model.path, width, height,
                ditBackend = DitBackend.fromName(ditBackend),
                ditPower = DitPower.fromName(ditPower),
                ditLowRam = true,
            ),
        ) { "Video model load failed." }
        currentCoroutineContext().ensureActive()
        // Sampling is most of the work; keep the last tenth for decoding and encoding.
        val samplingProgress: (Int) -> Unit = { percent -> onProgress((percent * 9) / 10) }
        val rendered = ditEngine.videoRuntime().generateVideo(
            prompt = prompt,
            negative = negativePrompt,
            width = width,
            height = height,
            frames = frames,
            fps = fps,
            steps = steps,
            cfg = cfg,
            flowShift = flowShift,
            seed = seed,
            startImage = start,
            sampler = "euler",
            scheduler = "",
            framesFile = framesFile,
            audioFile = audioFile,
            onProgress = samplingProgress,
            onPreview = onPreview,
            loraPaths = loraPaths,
            loraStrengths = loraStrengths,
        )
        currentCoroutineContext().ensureActive()
        onProgress(92)
        val audio = rendered.audioFile?.takeIf { withAudio }?.let {
            PcmAudio(it, rendered.audioSamplesPerChannel, rendered.audioChannels, rendered.audioSampleRate)
        }
        Mp4Writer.write(framesFile, rendered.width, rendered.height, rendered.frameCount, fps, audio, output)
        onProgress(100)
        AppLog.write(
            android.util.Log.INFO, TAG,
            "Video written ${rendered.width}x${rendered.height} frames=${rendered.frameCount} " +
                "audio=${audio != null} bytes=${output.length()}",
        )
        // Video models are large; never keep them resident next to the image models.
        return Output(output.path, rendered.width, rendered.height, retainModels = false)
    } catch (failure: Throwable) {
        output.delete()
        throw failure
    } finally {
        start?.recycle()
        framesFile.delete()
        audioFile.delete()
        logEngineTimeline()
    }
}

/** Copies the video engine's own log (stages and per-step timing) into the app log. */
internal fun logEngineTimeline() {
    runCatching {
        val logcat = ProcessBuilder(
            "logcat", "-d", "-t", "60000", "--pid=${android.os.Process.myPid()}", "DitDiffusionJni:I", "*:S",
        ).redirectErrorStream(true).start()
        val all = logcat.inputStream.bufferedReader().readLines()
        logcat.waitFor()
        // Low-RAM runs log every weight segment; keep the stage and timing lines.
        val lines = dropRepeats(all.filter { isTimelineLine(it) }).takeLast(250)
        if (lines.isNotEmpty()) {
            AppLog.write(android.util.Log.INFO, TAG, "Video engine log:\n" + lines.joinToString("\n"))
        }
    }
}

private fun Bitmap.scaledTo(width: Int, height: Int): Bitmap {
    if (this.width == width && this.height == height) return this
    // Cover the target frame, then crop the centre, so the start image keeps its proportions.
    val scale = maxOf(width / this.width.toFloat(), height / this.height.toFloat())
    val scaledWidth = (this.width * scale).roundToInt().coerceAtLeast(width)
    val scaledHeight = (this.height * scale).roundToInt().coerceAtLeast(height)
    val scaled = Bitmap.createScaledBitmap(this, scaledWidth, scaledHeight, true)
    val cropped = Bitmap.createBitmap(scaled, (scaledWidth - width) / 2, (scaledHeight - height) / 2, width, height)
    if (scaled !== this && scaled !== cropped) scaled.recycle()
    if (cropped !== this) recycle()
    return cropped
}

internal class PcmAudio(val file: File, val samplesPerChannel: Int, val channels: Int, val sampleRate: Int)

/** Encodes raw RGB frames (and optional float PCM) into an H.264 / AAC MP4. */
internal object Mp4Writer {
    private const val TIMEOUT_US = 10_000L

    fun write(framesFile: File, width: Int, height: Int, frameCount: Int, fps: Int, audio: PcmAudio?, output: File) {
        require(width > 0 && height > 0 && frameCount > 0 && fps > 0) { "Invalid video size." }
        val encodedAudio = audio?.let { runCatching { encodeAudio(it) }.onFailure { failure ->
            AppLog.write(android.util.Log.WARN, TAG, "Audio encoding failed; writing a silent video", failure)
        }.getOrNull() }
        val muxer = MediaMuxer(output.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var muxerStarted = false
        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                setInteger(MediaFormat.KEY_BIT_RATE, (width.toLong() * height * fps / 6).coerceIn(2_000_000L, 40_000_000L).toInt())
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            try {
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()
                val frameBytes = width * height * 3
                val rgb = ByteArray(frameBytes)
                val info = MediaCodec.BufferInfo()
                var videoTrack = -1
                var submitted = 0
                var inputDone = false
                var outputDone = false
                FileInputStream(framesFile).use { input ->
                    while (!outputDone) {
                        if (!inputDone) {
                            val index = codec.dequeueInputBuffer(TIMEOUT_US)
                            if (index >= 0) {
                                if (submitted >= frameCount) {
                                    codec.queueInputBuffer(index, 0, 0, presentationUs(submitted, fps), MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    inputDone = true
                                } else {
                                    readFully(input, rgb)
                                    val image = checkNotNull(codec.getInputImage(index)) { "Encoder gave no input image." }
                                    writeYuv(rgb, width, height, image)
                                    codec.queueInputBuffer(index, 0, width * height * 3 / 2, presentationUs(submitted, fps), 0)
                                    submitted++
                                }
                            }
                        }
                        var outIndex = codec.dequeueOutputBuffer(info, TIMEOUT_US)
                        while (outIndex != MediaCodec.INFO_TRY_AGAIN_LATER) {
                            when {
                                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                    videoTrack = muxer.addTrack(codec.outputFormat)
                                    val audioTrack = encodedAudio?.let { muxer.addTrack(it.format) }
                                    muxer.start()
                                    muxerStarted = true
                                    if (encodedAudio != null && audioTrack != null) {
                                        encodedAudio.samples.forEach { sample ->
                                            muxer.writeSampleData(audioTrack, ByteBuffer.wrap(sample.data), sample.info)
                                        }
                                    }
                                }
                                outIndex >= 0 -> {
                                    val buffer = codec.getOutputBuffer(outIndex)
                                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                                    if (buffer != null && info.size > 0 && muxerStarted) {
                                        buffer.position(info.offset)
                                        buffer.limit(info.offset + info.size)
                                        muxer.writeSampleData(videoTrack, buffer, info)
                                    }
                                    codec.releaseOutputBuffer(outIndex, false)
                                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                                        outputDone = true
                                        break
                                    }
                                }
                            }
                            outIndex = codec.dequeueOutputBuffer(info, 0)
                        }
                    }
                }
                check(muxerStarted) { "The video encoder produced no output." }
            } finally {
                runCatching { codec.stop() }
                codec.release()
            }
        } finally {
            if (muxerStarted) runCatching { muxer.stop() }
            muxer.release()
        }
    }

    private fun presentationUs(frame: Int, fps: Int): Long = frame * 1_000_000L / fps

    private fun readFully(input: FileInputStream, target: ByteArray) {
        var read = 0
        while (read < target.size) {
            val n = input.read(target, read, target.size - read)
            if (n < 0) throw IOException("Video frames ended early.")
            read += n
        }
    }

    /** BT.601 limited-range RGB to the encoder's YUV 4:2:0 layout, whatever its strides. */
    private fun writeYuv(rgb: ByteArray, width: Int, height: Int, image: android.media.Image) {
        val planes = image.planes
        val yPlane = planes[0]
        val uPlane = planes[1]
        val vPlane = planes[2]
        val yBuffer = yPlane.buffer
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer
        val yRow = yPlane.rowStride
        val yPixel = yPlane.pixelStride
        for (y in 0 until height) {
            var source = y * width * 3
            var target = y * yRow
            for (x in 0 until width) {
                val r = rgb[source].toInt() and 0xFF
                val g = rgb[source + 1].toInt() and 0xFF
                val b = rgb[source + 2].toInt() and 0xFF
                yBuffer.put(target, (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).toByte())
                source += 3
                target += yPixel
            }
        }
        val uRow = uPlane.rowStride
        val uPixel = uPlane.pixelStride
        val vRow = vPlane.rowStride
        val vPixel = vPlane.pixelStride
        for (cy in 0 until height / 2) {
            for (cx in 0 until width / 2) {
                // Average the 2x2 block the chroma sample covers.
                var r = 0
                var g = 0
                var b = 0
                for (dy in 0..1) for (dx in 0..1) {
                    val i = ((cy * 2 + dy) * width + cx * 2 + dx) * 3
                    r += rgb[i].toInt() and 0xFF
                    g += rgb[i + 1].toInt() and 0xFF
                    b += rgb[i + 2].toInt() and 0xFF
                }
                r = r shr 2
                g = g shr 2
                b = b shr 2
                val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                uBuffer.put(cy * uRow + cx * uPixel, u.coerceIn(0, 255).toByte())
                vBuffer.put(cy * vRow + cx * vPixel, v.coerceIn(0, 255).toByte())
            }
        }
    }

    private class EncodedSample(val data: ByteArray, val info: MediaCodec.BufferInfo)
    private class EncodedAudio(val format: MediaFormat, val samples: List<EncodedSample>)

    private fun encodeAudio(audio: PcmAudio): EncodedAudio? {
        if (audio.samplesPerChannel <= 0 || audio.channels !in 1..2 || audio.sampleRate <= 0) return null
        val totalSamples = audio.samplesPerChannel.toLong() * audio.channels
        val floats = ByteBuffer.wrap(audio.file.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        if (floats.remaining() < totalSamples) return null
        val pcm = ByteBuffer.allocate((totalSamples * 2).toInt()).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until totalSamples.toInt()) {
            pcm.putShort((floats.get(i).coerceIn(-1f, 1f) * 32767f).roundToInt().toShort())
        }
        pcm.flip()

        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, audio.sampleRate, audio.channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 96_000 * audio.channels)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        val samples = mutableListOf<EncodedSample>()
        var outputFormat: MediaFormat? = null
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val bytesPerFrame = 2 * audio.channels
            var framesQueued = 0L
            var inputDone = false
            var outputDone = false
            val info = MediaCodec.BufferInfo()
            while (!outputDone) {
                if (!inputDone) {
                    val index = codec.dequeueInputBuffer(TIMEOUT_US)
                    if (index >= 0) {
                        val buffer = checkNotNull(codec.getInputBuffer(index))
                        buffer.clear()
                        val pts = framesQueued * 1_000_000L / audio.sampleRate
                        if (!pcm.hasRemaining()) {
                            codec.queueInputBuffer(index, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val chunk = minOf(buffer.remaining(), pcm.remaining()) / bytesPerFrame * bytesPerFrame
                            val slice = pcm.duplicate()
                            slice.limit(pcm.position() + chunk)
                            buffer.put(slice)
                            pcm.position(pcm.position() + chunk)
                            codec.queueInputBuffer(index, 0, chunk, pts, 0)
                            framesQueued += chunk / bytesPerFrame
                        }
                    }
                }
                var outIndex = codec.dequeueOutputBuffer(info, TIMEOUT_US)
                while (outIndex != MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        outputFormat = codec.outputFormat
                    } else if (outIndex >= 0) {
                        val buffer = codec.getOutputBuffer(outIndex)
                        if (buffer != null && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            val bytes = ByteArray(info.size)
                            buffer.position(info.offset)
                            buffer.get(bytes)
                            val copy = MediaCodec.BufferInfo().apply {
                                set(0, info.size, info.presentationTimeUs, info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM.inv())
                            }
                            samples += EncodedSample(bytes, copy)
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            outputDone = true
                            break
                        }
                    }
                    outIndex = codec.dequeueOutputBuffer(info, 0)
                }
            }
        } finally {
            runCatching { codec.stop() }
            codec.release()
        }
        val finalFormat = outputFormat ?: return null
        return if (samples.isEmpty()) null else EncodedAudio(finalFormat, samples)
    }
}

/** LoRA path prefix that targets the high-noise expert of Wan 2.2 A14B (the sd.cpp convention). */
internal const val HIGH_NOISE_LORA = "|high_noise|"

/** Stage, timing and error lines of the video engine log (not the per-segment weight loads). */
/** The NPU queue logs each 1 s wait that ends before its op is done as an error (0xc); it is not one. */
internal fun isNpuWaitNoise(line: String): Boolean =
    line.contains("dspqueue_cpu.c") && (line.contains("0xc:") || line.contains("Error 0xc"))

internal fun isTimelineLine(line: String): Boolean =
    !isNpuWaitNoise(line) && !line.contains("model_loader.cpp") && !line.contains("model_manager.cpp") && !line.contains("rpcmem") &&
        !line.contains("executing segment") &&
        (line.contains(" E ") || line.contains(" W ") ||
        listOf("Progress", "completed", "taking", "generate_video", "sample ", "sampling step", "Video components",
            "decod", "encod", "hwinfo", "budget").any { line.contains(it) })

/** Keeps the first line of each error or warning message (timestamps aside), so one noisy op can't fill the log. */
internal fun dropRepeats(lines: List<String>): List<String> {
    fun message(line: String) = line.substringAfter("] ", line).substringAfter(" - ", line)
    val seen = HashSet<String>()
    return lines.filterIndexed { index, line ->
        val text = message(line)
        val warning = line.contains(" E ") || line.contains(" W ")
        if (warning) seen.add(text) else index == 0 || text != message(lines[index - 1])
    }
}
