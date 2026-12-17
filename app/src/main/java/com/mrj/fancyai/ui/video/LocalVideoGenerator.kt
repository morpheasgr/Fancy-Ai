package com.mrj.fancyai.ui.video

import android.content.Context
import android.graphics.Bitmap
import com.mrj.fancyai.sd.DitPower
import com.mrj.fancyai.service.IImageCallback
import com.mrj.fancyai.ui.aura.AuraImages
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal data class LocalVideoRequest(
    val model: LocalVideoModel,
    val prompt: String,
    val negativePrompt: String,
    val width: Int,
    val height: Int,
    val seconds: Int,
    val steps: Int,
    val cfg: Float,
    val seed: Long,
    val withAudio: Boolean,
    val backend: String,
    val startImage: File?,
    /** Paths in files/loras, "|high_noise|"-prefixed for the Wan 2.2 A14B high-noise expert. */
    val loraPaths: List<String> = emptyList(),
    val loraStrengths: List<Float> = emptyList(),
)

internal data class LocalVideoResult(val width: Int, val height: Int, val frames: Int, val fps: Int)

/** Runs an on-device video generation in the image service and moves the MP4 to [target]. */
internal object LocalVideoGenerator {
    private const val SERVICE_DIRECTORY = "image_service"

    fun snap(value: Int, step: Int): Int = ((value + step / 2) / step * step).coerceIn(step * 4, 1920)

    suspend fun generate(
        context: Context,
        request: LocalVideoRequest,
        target: File,
        onProgress: (Int) -> Unit,
        onPreview: ((Bitmap) -> Unit)?,
    ): LocalVideoResult {
        val app = context.applicationContext
        val model = request.model
        val width = snap(request.width, model.sizeStep)
        val height = snap(request.height, model.sizeStep)
        val frames = model.frameCount(request.seconds)
        val work = File(app.cacheDir, SERVICE_DIRECTORY).apply { mkdirs() }
        val output = File(work, "video-${UUID.randomUUID()}.mp4")
        val start = request.startImage?.takeIf { model.supportsStartImage }?.let { source ->
            File(work, "video-start-${UUID.randomUUID()}.${source.extension.ifBlank { "jpg" }}").also { copy ->
                withContext(Dispatchers.IO) { source.copyTo(copy, overwrite = true) }
            }
        }
        try {
            val produced = AuraImages.withBoundImageService(app) { service ->
                suspendCancellableCoroutine<File> { continuation ->
                    val completed = AtomicBoolean()
                    val callback = object : IImageCallback.Stub() {
                        override fun onProgress(percent: Int) {
                            if (!completed.get()) onProgress(percent.coerceIn(0, 100))
                        }

                        override fun onPreview(preview: Bitmap?) {
                            if (preview == null) return
                            if (completed.get() || onPreview == null) preview.recycle() else onPreview(preview)
                        }

                        override fun onComplete(outputPath: String?, width: Int, height: Int) {
                            if (!completed.compareAndSet(false, true)) return
                            val file = outputPath?.takeIf(String::isNotBlank)?.let(::File)
                            if (file == null || !file.isFile) {
                                continuation.resumeWithException(IllegalStateException("No video was returned."))
                            } else {
                                continuation.resume(file)
                            }
                        }

                        override fun onError(detail: String?) {
                            if (!completed.compareAndSet(false, true)) return
                            continuation.resumeWithException(IllegalStateException(detail ?: "Video generation failed."))
                        }
                    }
                    continuation.invokeOnCancellation {
                        // Stopping must end the native run at once; the service process restarts clean.
                        if (completed.compareAndSet(false, true)) runCatching { service.kill() }
                    }
                    runCatching {
                        service.generateVideo(
                            model.dir.path,
                            output.path,
                            start?.path.orEmpty(),
                            request.prompt,
                            request.negativePrompt,
                            width,
                            height,
                            frames,
                            model.fps,
                            request.steps.coerceIn(1, 100),
                            request.cfg,
                            model.flowShift,
                            request.seed,
                            request.withAudio,
                            request.backend,
                            DitPower.MAX.name,
                            onPreview != null,
                            request.loraPaths,
                            request.loraStrengths.toFloatArray(),
                            callback,
                        )
                    }.onFailure { failure ->
                        if (completed.compareAndSet(false, true)) continuation.resumeWithException(failure)
                    }
                }
            }
            withContext(Dispatchers.IO) {
                target.parentFile?.mkdirs()
                if (!produced.renameTo(target)) {
                    produced.copyTo(target, overwrite = true)
                    produced.delete()
                }
            }
            return LocalVideoResult(width, height, frames, model.fps)
        } finally {
            output.delete()
            start?.delete()
        }
    }
}
