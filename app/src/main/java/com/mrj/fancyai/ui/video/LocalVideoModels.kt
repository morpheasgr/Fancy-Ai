package com.mrj.fancyai.ui.video

import android.content.Context
import com.mrj.fancyai.service.VIDEO_MODELS_DIRECTORY
import com.mrj.fancyai.util.downloadFile
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

/** Families of on-device video models the DiT engine can run. */
internal enum class LocalVideoFamily(val marker: String) {
    WAN("WAN"),
    MINIMAX_H3("H3"),
}

/**
 * An on-device video model: a folder under files/video_models, either holding the weights
 * or linking (".linkdir") to a folder elsewhere, such as Nightmare's model folders.
 */
internal data class LocalVideoModel(
    val dir: File,
    val contents: File,
    val family: LocalVideoFamily,
    val name: String,
    val linked: Boolean,
) {
    private val lowerName = name.lowercase(Locale.ROOT)

    /** Wan 2.2 A14B ships a separate high-noise expert. */
    val isA14b: Boolean get() = family == LocalVideoFamily.WAN && File(contents, LocalVideoModels.WAN_HIGH_DIT).isFile

    /** Distilled checkpoints (Turbo, Lightning, FastWan, FastH3) want few steps and no CFG. */
    val isDistilled: Boolean
        get() = family == LocalVideoFamily.MINIMAX_H3 ||
            listOf("turbo", "lightning", "lightx2v", "fast", "distill", "causvid").any(lowerName::contains) ||
            contents.listFiles()?.any { file ->
                val n = file.name.lowercase(Locale.ROOT)
                n.endsWith(".gguf") && listOf("turbo", "lightning", "fast").any(n::contains)
            } == true

    val fps: Int get() = if (isA14b) 16 else 24
    val defaultSteps: Int get() = if (isDistilled) 4 else 20
    val defaultCfg: Float get() = when {
        isDistilled -> 1f
        isA14b -> 3.5f
        else -> 5f
    }

    /** 0 keeps the engine's per-model default. */
    val flowShift: Float get() = if (family == LocalVideoFamily.WAN && !isA14b && !isDistilled) 3f else 0f

    /** Wan 2.2 A14B comes as separate text-to-video and image-to-video models. */
    val isA14bI2v: Boolean get() = isA14b && lowerName.contains("i2v")

    /** Wan 5B and H3 take a start image in the same model (H3 encodes it as the frame-0 keyframe). */
    val supportsStartImage: Boolean
        get() = family == LocalVideoFamily.MINIMAX_H3 || !isA14b || isA14bI2v

    /** Spatial multiple the latent grid needs. */
    val sizeStep: Int get() = if (family == LocalVideoFamily.MINIMAX_H3) 64 else 32

    val sizes: List<String>
        get() = when {
            family == LocalVideoFamily.MINIMAX_H3 -> listOf("1152x640", "640x1152", "832x448", "448x832", "768x768")
            isA14b -> listOf("832x480", "480x832", "640x640")
            else -> listOf("832x480", "480x832", "704x704", "1280x704", "704x1280")
        }

    /** Frame count for [seconds] on the model's frame grid (Wan 4k+1, H3 17k+5). */
    fun frameCount(seconds: Int): Int {
        val wanted = (seconds.coerceIn(1, 10) * fps).coerceAtLeast(1)
        return if (family == LocalVideoFamily.MINIMAX_H3) {
            ((wanted - 5) / 17f).roundToInt().coerceAtLeast(1) * 17 + 5
        } else {
            (wanted / 4f).roundToInt().coerceAtLeast(1) * 4 + 1
        }
    }

    fun toInfo(): VideoModelInfo = VideoModelInfo(
        id = dir.name,
        name = name,
        description = contents.path,
        provider = VideoProvider.ON_DEVICE,
        supportedDurations = listOf(1, 2, 3, 4, 5),
        defaultDuration = if (family == LocalVideoFamily.MINIMAX_H3) 3 else 2,
        supportedSizes = sizes,
        supportsTextToVideo = true,
        supportsImageToVideo = supportsStartImage,
        supportsAudio = family == LocalVideoFamily.MINIMAX_H3,
        supportsSeed = true,
        supportsNegativePrompt = family == LocalVideoFamily.WAN && !isDistilled,
    )
}

/** A model the app can download for on-device video. */
internal data class LocalVideoDownload(
    val id: String,
    val name: String,
    val family: LocalVideoFamily,
    val summary: String,
    val licenseUrl: String?,
    val files: List<Pair<String, Pair<String, Long>>>,
) {
    val totalBytes: Long get() = files.sumOf { it.second.second }
}

internal object LocalVideoModels {
    const val WAN_HIGH_DIT = "dit_high.gguf"
    private const val LINK_FILE = ".linkdir"
    private const val HF = "https://huggingface.co/"

    val downloads = listOf(
        LocalVideoDownload(
            id = "wan22_ti2v_turbo",
            name = "Wan 2.2 5B Turbo",
            family = LocalVideoFamily.WAN,
            summary = "Text or image to video, 4 steps, 24 fps",
            licenseUrl = "https://huggingface.co/Wan-AI/Wan2.2-TI2V-5B",
            files = listOf(
                "dit.gguf" to (HF + "hum-ma/Wan2.2-TI2V-5B-Turbo-GGUF/resolve/main/Wan2_2-TI2V-5B-Turbo-Q4_0.gguf" to 3_033_897_696L),
                "umt5.gguf" to (HF + "city96/umt5-xxl-encoder-gguf/resolve/main/umt5-xxl-encoder-Q4_K_M.gguf" to 3_655_145_312L),
                "tae.safetensors" to ("https://raw.githubusercontent.com/madebyollin/taehv/fa579a9a726b0a55951998d73e309bfdf0abd342/safetensors/taew2_2.safetensors" to 22_848_048L),
            ),
        ),
        LocalVideoDownload(
            id = "minimax_h3_fast",
            name = "MiniMax H3",
            family = LocalVideoFamily.MINIMAX_H3,
            summary = "Video with sound from text, 4 steps, 24 fps. Needs a 12 GB phone.",
            licenseUrl = "https://huggingface.co/MiniMaxAI/MiniMax-H3/blob/main/LICENSE",
            files = listOf(
                "dit.gguf" to (HF + "AbrahamPJ/fasth3-dense-v1-q4_0-gguf/resolve/main/fasth3_dense_v1_euler4_q4_0.gguf" to 11_583_540_608L),
                "vae.gguf" to (HF + "ZawShiShawn/Gestura-MiniMax-H3-VAE-GGUF/resolve/main/split/vae/minimax_h3_video_vae_Q8_0.gguf" to 2_936_962_688L),
                "audio_vae.safetensors" to (HF + "Comfy-Org/MiniMax-H3/resolve/main/vae/minimax_h3_audio_vae_fp32.safetensors" to 605_254_808L),
                "clipproj.safetensors" to (HF + "NicoLab28/ClipProj-MiniMax-H3/resolve/main/mmh3-4b-ClipProj-v3.1.safetensors" to 26_256_128L),
                "llm.gguf" to (HF + "bartowski/Qwen_Qwen3-VL-4B-Instruct-GGUF/resolve/main/Qwen_Qwen3-VL-4B-Instruct-Q4_0.gguf" to 2_375_774_112L),
            ),
        ),
    )

    fun root(context: Context): File = File(context.filesDir, VIDEO_MODELS_DIRECTORY)

    fun list(context: Context): List<LocalVideoModel> =
        root(context).listFiles().orEmpty()
            .filter(File::isDirectory)
            .mapNotNull(::read)
            .sortedBy { it.name.lowercase(Locale.ROOT) }

    fun find(context: Context, id: String): LocalVideoModel? =
        File(root(context), id).takeIf(File::isDirectory)?.let(::read)

    private fun read(dir: File): LocalVideoModel? {
        val family = LocalVideoFamily.entries.firstOrNull { File(dir, it.marker).exists() } ?: return null
        val target = runCatching { File(dir, LINK_FILE).readText().trim() }.getOrNull()?.takeIf(String::isNotBlank)
        val contents = target?.let(::File) ?: dir
        val name = runCatching { File(dir, "NAME").readText().trim() }.getOrNull()?.takeIf(String::isNotBlank)
            ?: downloads.firstOrNull { it.id == dir.name }?.name
            ?: dir.name
        return LocalVideoModel(dir, contents, family, name, linked = target != null)
    }

    /** Recognises a folder of video weights, or null when it is not one. */
    fun familyOf(folder: File): LocalVideoFamily? {
        val names = folder.list()?.map { it.lowercase(Locale.ROOT) }.orEmpty()
        val folderName = folder.name.lowercase(Locale.ROOT)
        return when {
            "clipproj.safetensors" in names || "audio_vae.safetensors" in names ||
                folderName.contains("minimax") || Regex("(^|[^a-z0-9])h3([^a-z0-9]|$)").containsMatchIn(folderName) ->
                LocalVideoFamily.MINIMAX_H3
            names.any { it.contains("umt5") } || folderName.contains("wan") -> LocalVideoFamily.WAN
            else -> null
        }
    }

    /** What a folder still lacks to run, or null when it is complete. */
    fun missingParts(folder: File, family: LocalVideoFamily): String? {
        val names = folder.list()?.map { it.lowercase(Locale.ROOT) }.orEmpty().toSet()
        val missing = buildList {
            if ("dit.gguf" !in names && "dit.safetensors" !in names) add("dit.gguf")
            val hasDecoder = names.any { it == "vae.safetensors" || it == "vae.gguf" || it == "tae.safetensors" || it.contains("_vae") || it.startsWith("taew") }
            if (!hasDecoder) add("vae.safetensors / tae.safetensors")
            when (family) {
                LocalVideoFamily.WAN -> if (names.none { it.contains("umt5") }) add("umt5.gguf")
                // H3's llm.gguf may be borrowed from an installed Krea 2, so only the adapter is required here.
                LocalVideoFamily.MINIMAX_H3 -> if ("clipproj.safetensors" !in names) add("clipproj.safetensors")
            }
        }
        return missing.takeIf { it.isNotEmpty() }?.joinToString()
    }

    /** Links [folder] in place, using its name as the model name. */
    fun link(context: Context, folder: File): Result<LocalVideoModel> = runCatching {
        require(folder.isDirectory) { "Not a folder: ${folder.path}" }
        val family = requireNotNull(familyOf(folder)) {
            "${folder.name} does not look like a Wan or MiniMax H3 folder."
        }
        missingParts(folder, family)?.let { missing -> error("${folder.name} is missing $missing.") }
        val base = folder.name.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "video" }
        val root = root(context).apply { mkdirs() }
        var stub = File(root, base)
        var n = 2
        while (stub.exists()) stub = File(root, "$base($n)").also { n++ }
        check(stub.mkdirs()) { "Could not create ${stub.path}" }
        File(stub, LINK_FILE).writeText(folder.absolutePath)
        File(stub, "NAME").writeText(folder.name)
        File(stub, family.marker).writeText("")
        checkNotNull(read(stub))
    }

    /** Removes a linked model's stub, or a downloaded model with its weights. */
    fun remove(model: LocalVideoModel) {
        model.dir.deleteRecursively()
    }

    fun isDownloaded(context: Context, download: LocalVideoDownload): Boolean {
        val dir = File(root(context), download.id)
        return File(dir, download.family.marker).exists() && download.files.all { File(dir, it.first).isFile }
    }

    suspend fun download(
        context: Context,
        download: LocalVideoDownload,
        onProgress: (Float) -> Unit,
    ): LocalVideoModel {
        val dir = File(root(context), download.id).apply { mkdirs() }
        File(dir, "NAME").writeText(download.name)
        var completed = 0L
        val total = download.totalBytes.coerceAtLeast(1L)
        for ((name, source) in download.files) {
            val (url, size) = source
            val target = File(dir, name)
            if (!(target.isFile && target.length() == size)) {
                downloadFile(context, url, target, expectedSize = size) { done, _ ->
                    onProgress(((completed + done).toFloat() / total).coerceIn(0f, 1f))
                }
            }
            completed += size
            onProgress((completed.toFloat() / total).coerceIn(0f, 1f))
        }
        File(dir, download.family.marker).writeText("")
        return checkNotNull(read(dir))
    }
}
