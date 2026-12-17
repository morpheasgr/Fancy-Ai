package com.mrj.fancyai.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.os.Build
import android.os.Debug
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.mrj.fancyai.R
import com.mrj.fancyai.sd.DitRuntime
import com.mrj.fancyai.sd.MnnSd15Runtime
import com.mrj.fancyai.sd.MnnSdxlRuntime
import com.mrj.fancyai.sd.QnnConvert
import com.mrj.fancyai.sd.SdEngine
import com.mrj.fancyai.sd.SdModel
import com.mrj.fancyai.sd.SdxlEngine
import com.mrj.fancyai.util.AppLog
import com.mrj.fancyai.util.SkelExtractor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlinx.coroutines.cancel as cancelScope

class ImageService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    internal lateinit var qnnSd15: SdEngine
        private set
    internal lateinit var mnnSd15: SdEngine
        private set
    internal lateinit var qnnSdxl: SdxlEngine
        private set
    internal lateinit var mnnSdxl: SdEngine
        private set
    internal lateinit var ditEngine: SdEngine
        private set
    @Volatile private var generation: Job? = null

    private val binder = object : IImageService.Stub() {
        override fun generate(
            modelDir: String?,
            outputPath: String?,
            sourcePath: String?,
            prompt: String?,
            negativePrompt: String?,
            width: Int,
            height: Int,
            steps: Int,
            cfg: Float,
            seed: Long,
            denoising: Float,
            sampler: String?,
            schedule: String?,
            vPred: Boolean,
            mnnBackend: String?,
            mnnMemoryPolicy: String?,
            ditCacheMode: String?,
            ditPower: String?,
            ditLowRam: Boolean,
            guidance: Float,
            maskPath: String?,
            referenceImagePaths: List<String>?,
            livePreview: Boolean,
            loraPaths: List<String>?,
            loraStrengths: FloatArray?,
            callback: IImageCallback?,
        ) {
            // LoRAs inside files/loras, plus the LoRA the model itself is made for (MOSS few-step).
            val ownLora = modelDir?.let { runCatching { com.mrj.fancyai.ui.aura.ownLoraFile(File(it))?.canonicalFile }.getOrNull() }
            val checked = loraPaths.orEmpty().mapIndexedNotNull { index, path ->
                runCatching {
                    val root = File(filesDir, "loras").canonicalFile
                    val target = File(path).canonicalFile
                    if (target.isFile && (target.path.startsWith(root.path + File.separator) || target == ownLora)) {
                        target.path to (loraStrengths?.getOrNull(index) ?: 1f)
                    } else null
                }.getOrNull()
            }
            val validLoras = checked.map { it.first }
            startOperation(callback, steps, cfg, "generation", livePreview) { onProgress, onPreview ->
                generateImage(
                    modelDir = requireNotNull(modelDir),
                    outputPath = requireNotNull(outputPath),
                    sourcePath = sourcePath.orEmpty(),
                    prompt = requireNotNull(prompt),
                    negativePrompt = negativePrompt.orEmpty(),
                    width = width,
                    height = height,
                    steps = steps,
                    cfg = cfg,
                    seed = seed,
                    denoising = denoising,
                    sampler = sampler.orEmpty(),
                    schedule = schedule.orEmpty(),
                    vPred = vPred,
                    backend = mnnBackend.orEmpty(),
                    memoryPolicy = mnnMemoryPolicy.orEmpty(),
                    ditCacheMode = ditCacheMode.orEmpty(),
                    ditPower = ditPower.orEmpty(),
                    ditLowRam = ditLowRam,
                    guidance = guidance,
                    maskPath = maskPath.orEmpty(),
                    referenceImagePaths = referenceImagePaths.orEmpty(),
                    loraPaths = validLoras,
                    loraStrengths = checked.map { it.second }.toFloatArray(),
                    onProgress = onProgress,
                    onPreview = onPreview,
                )
            }
        }

        override fun generateVideo(
            modelDir: String?,
            outputPath: String?,
            startImagePath: String?,
            prompt: String?,
            negativePrompt: String?,
            width: Int,
            height: Int,
            frames: Int,
            fps: Int,
            steps: Int,
            cfg: Float,
            flowShift: Float,
            seed: Long,
            withAudio: Boolean,
            ditBackend: String?,
            ditPower: String?,
            livePreview: Boolean,
            loraPaths: List<String>?,
            loraStrengths: FloatArray?,
            callback: IImageCallback?,
        ) {
            // Only LoRAs inside files/loras; "|high_noise|" picks the Wan 2.2 A14B high-noise expert.
            val validLoras = loraPaths.orEmpty().mapIndexedNotNull { index, entry ->
                runCatching {
                    val high = entry.startsWith(HIGH_NOISE_LORA)
                    val root = File(filesDir, "loras").canonicalFile
                    val target = File(entry.removePrefix(HIGH_NOISE_LORA)).canonicalFile
                    if (target.isFile && target.path.startsWith(root.path + File.separator)) {
                        (if (high) HIGH_NOISE_LORA + target.path else target.path) to (loraStrengths?.getOrNull(index) ?: 1f)
                    } else null
                }.getOrNull()
            }
            startOperation(callback, steps, cfg, "video frames=$frames loras=${validLoras.size}", livePreview) { onProgress, onPreview ->
                renderVideo(
                    modelDir = requireNotNull(modelDir),
                    outputPath = requireNotNull(outputPath),
                    startImagePath = startImagePath.orEmpty(),
                    prompt = prompt.orEmpty(),
                    negativePrompt = negativePrompt.orEmpty(),
                    width = width,
                    height = height,
                    frames = frames,
                    fps = fps,
                    steps = steps,
                    cfg = cfg,
                    flowShift = flowShift,
                    seed = seed,
                    withAudio = withAudio,
                    ditBackend = ditBackend.orEmpty(),
                    ditPower = ditPower.orEmpty(),
                    onProgress = onProgress,
                    onPreview = onPreview,
                    loraPaths = validLoras.map { it.first },
                    loraStrengths = validLoras.map { it.second }.toFloatArray(),
                )
            }
        }

        override fun upscale(
            upscalerModelPath: String?,
            inputImagePath: String?,
            outputPath: String?,
            callback: IImageCallback?,
        ) {
            startOperation(callback, steps = 1, cfg = 0f, "upscale") { onProgress, _ ->
                upscaleImage(
                    upscalerModelPath = requireNotNull(upscalerModelPath),
                    inputImagePath = requireNotNull(inputImagePath),
                    outputPath = requireNotNull(outputPath),
                    onProgress = onProgress,
                )
            }
        }

        override fun convertToQnn(
            stagingDir: String?,
            safetensorsName: String?,
            isSdxl: Boolean,
            clipSkip2: Boolean,
            loraNames: List<String>?,
            loraStrengths: FloatArray?,
            callback: IConvertCallback?,
        ) {
            callback ?: return
            var resultDir: String? = null
            launchForegroundOperation(
                operation = "qnn conversion",
                notificationText = getString(R.string.aura_converter_converting_qnn),
                busyMessage = "Image operation is already running.",
                onFailureDeliver = { err -> callback.onError(err) },
                onSuccessDeliver = { callback.onComplete(resultDir ?: "") },
                run = {
                    val modelsRoot = File(filesDir, "sd_models")
                    val dir = privateInput(modelsRoot, requireNotNull(stagingDir))
                    val ckptName = requireNotNull(safetensorsName)
                    unload()
                    val errorMsg = QnnConvert.convert(
                        context = this@ImageService,
                        dir = dir.path,
                        safetensorsName = ckptName,
                        isSdxl = isSdxl,
                        clipSkip2 = clipSkip2,
                        loraNames = loraNames.orEmpty().toTypedArray(),
                        loraStrengths = loraStrengths ?: FloatArray(0),
                        callback = { percent, message ->
                            runCatching { callback.onProgress(percent.coerceIn(0, 100), message) }
                        },
                    )
                    if (errorMsg != null) error(errorMsg)
                    resultDir = dir.path
                    false
                },
            )
        }

        override fun countTokens(modelDir: String?, text: String?): Int {
            val model = privateInput(
                File(filesDir, "sd_models"),
                requireNotNull(modelDir),
            )
            return SdModel.countTokens(model, text.orEmpty())
        }

        override fun calibrateImatrix(
            modelDir: String?,
            width: Int,
            height: Int,
            steps: Int,
            prompt: String?,
            outFile: String?,
            callback: IConvertCallback?,
        ) {
            callback ?: return
            launchForegroundOperation(
                operation = "imatrix calibration steps=$steps ${width}x$height",
                notificationText = getString(R.string.aura_converter_calibrating_imatrix),
                busyMessage = "Image operation is already running.",
                onFailureDeliver = { err -> callback.onError(err) },
                onSuccessDeliver = { callback.onComplete(outFile ?: "") },
                run = {
                    calibrateImatrix(
                        modelDir = requireNotNull(modelDir),
                        width = width,
                        height = height,
                        steps = steps,
                        prompt = requireNotNull(prompt),
                        outFile = requireNotNull(outFile),
                        onProgress = { percent ->
                            runCatching { callback.onProgress(percent.coerceIn(0, 100), null) }
                        },
                    )
                    false
                },
            )
        }

        override fun unloadModels() {
            synchronized(this@ImageService) {
                runBlocking { generation?.join() }
                unload()
            }
        }

        override fun kill() {
            // Stop ends this process at once, so keep what the engine logged so far (step times,
            // ops that ran on the CPU) before it goes.
            if (generation?.isActive == true) logEngineTimeline()
            android.os.Process.killProcess(android.os.Process.myPid())
        }
    }

    internal fun startOperation(
        callback: IImageCallback?,
        steps: Int,
        cfg: Float,
        operation: String,
        livePreview: Boolean = false,
        render: suspend ((Int) -> Unit, ((Bitmap) -> Unit)?) -> Output,
    ) {
        callback ?: return
        var output: Output? = null
        launchForegroundOperation(
            operation = "$operation steps=$steps cfg=$cfg",
            notificationText = if (operation.startsWith("video")) "Generating Video..." else "Generating Image...",
            busyMessage = "Image generation is already running.",
            onFailureDeliver = { err -> callback.onError(err) },
            onSuccessDeliver = {
                val completed = requireNotNull(output)
                callback.onComplete(completed.path, completed.width, completed.height)
            },
            run = {
                val onProgress: (Int) -> Unit = { percent ->
                    runCatching { callback.onProgress(percent.coerceIn(0, 100)) }
                }
                var previewLogged = false
                val onPreview: ((Bitmap) -> Unit)? = if (livePreview) {
                    { preview ->
                        try {
                            if (!previewLogged) {
                                previewLogged = true
                                AppLog.write(android.util.Log.INFO, TAG, "Live image preview received ${preview.width}x${preview.height}")
                            }
                            callback.onPreview(preview)
                        } catch (failure: Exception) {
                            AppLog.write(android.util.Log.WARN, TAG, "Image preview delivery failed", failure)
                        } finally {
                            preview.recycle()
                        }
                    }
                } else null
                val rendered = render(onProgress, onPreview)
                output = rendered
                rendered.retainModels
            },
        )
    }

    internal fun launchForegroundOperation(
        operation: String,
        notificationText: String,
        busyMessage: String,
        onFailureDeliver: (String?) -> Unit,
        onSuccessDeliver: () -> Unit,
        run: suspend () -> Boolean,
    ) {
        synchronized(this) {
            val previous = generation
            if (previous?.isActive == true) {
                // A client that stopped its generation may already be asking for the next one
                // while the previous run is still winding down; wait for it instead of failing.
                scope.launch {
                    val finished = withTimeoutOrNull(PREVIOUS_OPERATION_WAIT_MS) { previous.join() } != null
                    if (finished) {
                        launchForegroundOperation(operation, notificationText, busyMessage, onFailureDeliver, onSuccessDeliver, run)
                    } else {
                        AppLog.write(android.util.Log.WARN, TAG, "Image operation rejected; previous one still running: $operation")
                        runCatching { onFailureDeliver(busyMessage) }
                    }
                }
                return
            }
            generation = scope.launch {
                val started = SystemClock.elapsedRealtime()
                AppLog.write(android.util.Log.INFO, TAG, "Image operation started $operation")
                val wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FancyAI:ImageOperation")
                var retainModels = false
                var succeeded = false
                var error: String? = null
                try {
                    wakeLock.acquire(30 * 60_000L)
                    val manager = getSystemService(NotificationManager::class.java)
                    if (manager.getNotificationChannel("image_service") == null) {
                        manager.createNotificationChannel(
                            NotificationChannel(
                                "image_service",
                                getString(R.string.notification_active_session_channel),
                                NotificationManager.IMPORTANCE_LOW,
                            ),
                        )
                    }
                    val notification = NotificationCompat.Builder(this@ImageService, "image_service")
                        .setContentTitle(getString(R.string.notification_active_session_title))
                        .setContentText(notificationText)
                        .setSmallIcon(R.drawable.ic_foreground)
                        .setPriority(NotificationCompat.PRIORITY_LOW)
                        .setOngoing(true)
                        .setOnlyAlertOnce(true)
                        .build()
                    ServiceCompat.startForeground(
                        this@ImageService,
                        200,
                        notification,
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                        } else {
                            0
                        },
                    )
                    retainModels = run()
                    succeeded = true
                } catch (_: CancellationException) {
                    AppLog.write(android.util.Log.INFO, TAG, "Image $operation cancelled")
                    error = "Image $operation cancelled."
                } catch (failure: Throwable) {
                    val mem = runCatching {
                        var total = -1L
                        var avail = -1L
                        var swapTotal = -1L
                        var swapFree = -1L
                        File("/proc/meminfo").forEachLine { line ->
                            val parts = line.split(Regex("\\s+"))
                            when (parts.firstOrNull()) {
                                "MemTotal:" -> total = parts.getOrNull(1)?.toLongOrNull() ?: total
                                "MemAvailable:" -> avail = parts.getOrNull(1)?.toLongOrNull() ?: avail
                                "SwapTotal:" -> swapTotal = parts.getOrNull(1)?.toLongOrNull() ?: swapTotal
                                "SwapFree:" -> swapFree = parts.getOrNull(1)?.toLongOrNull() ?: swapFree
                            }
                        }
                        val processMemory = Debug.MemoryInfo().also(Debug::getMemoryInfo)
                        " memTotal=${total / 1024}MiB memAvail=${avail / 1024}MiB " +
                            "swapTotal=${swapTotal / 1024}MiB swapFree=${swapFree / 1024}MiB " +
                            "processPssKiB=${processMemory.totalPss} nativePssKiB=${processMemory.nativePss} " +
                            "dalvikPssKiB=${processMemory.dalvikPss}"
                    }.getOrElse { " memorySnapshotFailed=${it.javaClass.name}:${it.message}" }
                    val reason = failure.message ?: failure.javaClass.simpleName
                    AppLog.write(android.util.Log.ERROR, TAG, "Image $operation failed: $reason$mem", failure)
                    // The engines report the exact cause natively (QNN, MNN, stable-diffusion.cpp);
                    // copy this process's recent native warnings into the app log.
                    runCatching {
                        val logcat = ProcessBuilder(
                            "logcat", "-d", "-t", "300", "--pid=${android.os.Process.myPid()}", "*:W",
                        ).redirectErrorStream(true).start()
                        val lines = logcat.inputStream.bufferedReader().readLines().takeLast(120)
                        logcat.waitFor()
                        if (lines.isNotEmpty()) {
                            AppLog.write(android.util.Log.ERROR, TAG, "Native log before the failure:\n" + lines.joinToString("\n"))
                        }
                    }
                    error = reason
                } finally {
                    if (wakeLock.isHeld) runCatching { wakeLock.release() }
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    if (!retainModels) unload()
                    generation = null
                    AppLog.write(android.util.Log.INFO, TAG, "Image operation ended completed=$succeeded retained=$retainModels elapsedMs=${SystemClock.elapsedRealtime() - started}")
                    runCatching {
                        if (!succeeded) onFailureDeliver(error) else onSuccessDeliver()
                    }.onFailure {
                        AppLog.write(android.util.Log.ERROR, TAG, "Image callback delivery failed operation=$operation", it)
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        SkelExtractor.extractAll(this)
        qnnSd15 = SdEngine(this)
        mnnSd15 = SdEngine { MnnSd15Runtime(this) }
        qnnSdxl = SdxlEngine(this)
        mnnSdxl = SdEngine { MnnSdxlRuntime(this) }
        ditEngine = SdEngine { DitRuntime(this) }
    }

    override fun onBind(intent: Intent?): IBinder {
        AppLog.write(android.util.Log.INFO, TAG, "Image service bound")
        return binder
    }

    override fun onUnbind(intent: Intent?): Boolean {
        val active = generation
        AppLog.write(
            android.util.Log.INFO,
            TAG,
            "Last image client unbound generationActive=${active?.isActive == true}; canceling and releasing runtimes",
        )
        cancelRuntimes()
        scope.launch {
            active?.cancelAndJoin()
            unload()
        }
        return false
    }

    override fun onDestroy() {
        AppLog.write(android.util.Log.INFO, TAG, "Image service destroyed")
        cancelGeneration("Image service stopped.")
        unload()
        scope.cancelScope()
        super.onDestroy()
    }

    internal fun privateInput(root: File, path: String): File {
        val base = root.canonicalFile
        val target = File(path).canonicalFile
        require(target.path.startsWith(base.path + File.separator)) { "Input is outside private storage." }
        return target
    }

    internal fun privateOutput(path: String): File {
        val root = File(cacheDir, OUTPUT_DIRECTORY).apply { mkdirs() }.canonicalFile
        val output = File(path).canonicalFile
        require(output.parentFile?.canonicalFile == root) { "Output is outside private cache." }
        require(output.extension.equals("jpg", ignoreCase = true)) { "Output must be JPEG." }
        return output
    }

    internal fun unload() {
        AppLog.write(android.util.Log.INFO, TAG, "Releasing image runtimes")
        runCatching { qnnSd15.unload() }
            .onFailure { AppLog.write(android.util.Log.ERROR, TAG, "QNN SD 1.5 runtime release failed", it) }
        runCatching { mnnSd15.unload() }
            .onFailure { AppLog.write(android.util.Log.ERROR, TAG, "MNN SD 1.5 runtime release failed", it) }
        runCatching { qnnSdxl.unload() }
            .onFailure { AppLog.write(android.util.Log.ERROR, TAG, "QNN SDXL runtime release failed", it) }
        runCatching { mnnSdxl.unload() }
            .onFailure { AppLog.write(android.util.Log.ERROR, TAG, "MNN SDXL runtime release failed", it) }
        runCatching { ditEngine.unload() }
            .onFailure { AppLog.write(android.util.Log.ERROR, TAG, "DiT runtime release failed", it) }
    }

    internal fun cancelGeneration(reason: String) {
        cancelRuntimes()
        generation?.cancel(CancellationException(reason))
    }

    private fun cancelRuntimes() {
        QnnConvert.cancel()
        qnnSd15.cancel()
        mnnSd15.cancel()
        qnnSdxl.cancel()
        mnnSdxl.cancel()
        ditEngine.cancel()
    }

    internal data class Output(
        val path: String,
        val width: Int,
        val height: Int,
        val retainModels: Boolean,
    )

    internal companion object {
        const val TAG = "ImageService"
        const val OUTPUT_DIRECTORY = "image_service"
        const val PREVIOUS_OPERATION_WAIT_MS = 90_000L
    }
}
