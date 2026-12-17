package com.mrj.fancyai.ui.video

import android.content.Context
import com.mrj.fancyai.service.VIDEO_MODELS_DIRECTORY
import com.mrj.fancyai.util.downloadFile
import java.io.File
import java.util.Locale
import kotlinx.coroutines.ensureActive
import kotlin.math.roundToInt

/** Families of on-device video models the DiT engine can run. */
internal enum class LocalVideoFamily(val marker: String) {
    WAN("WAN"),
    MINIMAX_H3("H3"),
    LINGBOT("LINGBOT"),
    HUNYUAN("HUNYUAN"),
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

    /** CFG-distilled checkpoints (HunyuanVideo 1.5) skip CFG but still want full step counts. */
    val isCfgDistilled: Boolean
        get() = (lowerName.contains("cfg") && lowerName.contains("distill")) ||
            contents.listFiles()?.any { it.name.lowercase(Locale.ROOT).contains("cfg_distill") } == true

    /** Step-distilled checkpoints (Turbo, Lightning, FastWan, FastH3) want few steps and no CFG. */
    val isDistilled: Boolean
        get() = family == LocalVideoFamily.MINIMAX_H3 ||
            listOf("turbo", "lightning", "lightx2v", "fast", "causvid", "4step").any(lowerName::contains) ||
            (lowerName.contains("distill") && !isCfgDistilled) ||
            contents.listFiles()?.any { file ->
                val n = file.name.lowercase(Locale.ROOT)
                n.endsWith(".gguf") && listOf("turbo", "lightning", "fast").any(n::contains)
            } == true

    val fps: Int get() = if (isA14b || family == LocalVideoFamily.LINGBOT) 16 else 24
    val defaultSteps: Int get() = when {
        isDistilled -> 4
        family == LocalVideoFamily.LINGBOT || family == LocalVideoFamily.HUNYUAN -> 30
        else -> 20
    }
    val defaultCfg: Float get() = when {
        isDistilled || isCfgDistilled -> 1f
        isA14b -> 3.5f
        family == LocalVideoFamily.LINGBOT -> 3f
        family == LocalVideoFamily.HUNYUAN -> 6f
        else -> 5f
    }

    /** 0 keeps the engine's per-model default. */
    val flowShift: Float get() = if (family == LocalVideoFamily.WAN && !isA14b && !isDistilled) 3f else 0f

    /** Families whose text encoder is Qwen3-VL 4B, which the unredacted fine-tune can replace. */
    val supportsUnredacted: Boolean
        get() = family == LocalVideoFamily.MINIMAX_H3 || family == LocalVideoFamily.LINGBOT

    val usesUnredacted: Boolean get() = File(dir, LocalVideoModels.UNREDACTED_MARKER).exists()

    /** MiniMax H3 Reference (Ref2VA): the picture is a subject reference, not the first frame. */
    val isH3Reference: Boolean
        get() = family == LocalVideoFamily.MINIMAX_H3 && (
            File(dir, LocalVideoModels.H3_REFERENCE_MARKER).exists() ||
                File(contents, "llm_vision.gguf").isFile ||
                contents.listFiles()?.any { it.name.lowercase(Locale.ROOT).contains("ref2v") } == true
            )

    /** Wan 2.2 A14B comes as separate text-to-video and image-to-video models. */
    val isA14bI2v: Boolean get() = isA14b && lowerName.contains("i2v")

    /** Image-to-video-only models: from text alone their first frame comes from the image model. */
    val needsFirstFrame: Boolean
        get() = isA14bI2v || (family == LocalVideoFamily.HUNYUAN && supportsStartImage)

    /** Wan 5B and H3 take a start image in the same model (H3 encodes it as the frame-0 keyframe). */
    val supportsStartImage: Boolean
        get() = when (family) {
            LocalVideoFamily.MINIMAX_H3, LocalVideoFamily.LINGBOT -> true
            LocalVideoFamily.HUNYUAN -> lowerName.contains("i2v") ||
                contents.listFiles()?.any { it.name.lowercase(Locale.ROOT).contains("i2v") } == true
            LocalVideoFamily.WAN -> !isA14b || isA14bI2v
        }

    /** Spatial multiple the latent grid needs. */
    val sizeStep: Int get() = when (family) {
        LocalVideoFamily.MINIMAX_H3 -> 64
        LocalVideoFamily.HUNYUAN -> 16
        else -> 32
    }

    val sizes: List<String>
        get() = when {
            family == LocalVideoFamily.MINIMAX_H3 -> listOf("1152x640", "640x1152", "1024x576", "576x1024", "832x448", "448x832", "768x768")
            family == LocalVideoFamily.HUNYUAN -> listOf("848x480", "480x848", "624x624")
            family == LocalVideoFamily.LINGBOT -> listOf("832x480", "480x832", "1024x576", "576x1024", "640x640")
            isA14b -> listOf("832x480", "480x832", "1024x576", "576x1024", "640x640")
            else -> listOf("832x480", "480x832", "1024x576", "576x1024", "704x704", "1280x704", "704x1280")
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
        supportsNegativePrompt = family != LocalVideoFamily.MINIMAX_H3 && !isDistilled && !isCfgDistilled,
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
    /** LoRAs installed (and switched on) in the model's LoRA folder, e.g. Lightning for 4 steps. */
    val loras: List<LocalVideoLoraFile> = emptyList(),
    val loraFamily: VideoLoraFamily? = null,
    /** Extra marker files written into the model folder. */
    val markers: List<String> = emptyList(),
) {
    val totalBytes: Long get() = files.sumOf { it.second.second } + loras.sumOf { it.bytes }
}

internal data class LocalVideoLoraFile(
    val fileName: String,
    val url: String,
    val bytes: Long,
    val expert: LoraExpert,
)

internal object LocalVideoModels {
    const val WAN_HIGH_DIT = "dit_high.gguf"
    const val H3_REFERENCE_MARKER = "H3REF"
    const val UNREDACTED_MARKER = "UNREDACTED"
    const val UNREDACTED_BYTES = 2_369_548_000L
    private const val UNREDACTED_URL = "https://huggingface.co/AbrahamPJ/qwen3-vl-4b-unredacted-max-q4_0-gguf/resolve/" +
        "cbb71fe03b897d11e552318d743357dfdc00d59e/Qwen3-VL-4B-Instruct-Unredacted-MAX.Q4_0.gguf"

    /** The uncensored Qwen3-VL 4B (prithivMLmods' Unredacted-MAX, Apache 2.0), shared by every model using it. */
    fun unredactedEncoder(context: Context): File = File(File(root(context), ".encoders"), "qwen3-vl-4b-unredacted.gguf")

    fun unredactedInstalled(context: Context): Boolean = unredactedEncoder(context).let { it.isFile && it.length() == UNREDACTED_BYTES }

    suspend fun downloadUnredacted(context: Context, onProgress: (Float) -> Unit) {
        val target = unredactedEncoder(context)
        if (unredactedInstalled(context)) return
        downloadFile(context, UNREDACTED_URL, target, expectedSize = UNREDACTED_BYTES) { done, _ ->
            onProgress((done.toFloat() / UNREDACTED_BYTES).coerceIn(0f, 1f))
        }
    }

    fun setUnredacted(model: LocalVideoModel, enabled: Boolean) {
        val marker = File(model.dir, UNREDACTED_MARKER)
        if (enabled) marker.writeText("") else marker.delete()
    }
    private const val LINK_FILE = ".linkdir"
    private const val HF = "https://huggingface.co/"
    private const val UMT5_URL = HF + "city96/umt5-xxl-encoder-gguf/resolve/main/umt5-xxl-encoder-Q4_K_M.gguf"
    private const val UMT5_BYTES = 3_655_145_312L
    private const val TAEW21_URL =
        "https://raw.githubusercontent.com/madebyollin/taehv/fa579a9a726b0a55951998d73e309bfdf0abd342/safetensors/taew2_1.safetensors"
    private const val TAEW21_BYTES = 22_642_902L
    private const val QWEN3_VL_4B_URL = HF + "bartowski/Qwen_Qwen3-VL-4B-Instruct-GGUF/resolve/30cab06d3c6ade289ddc97a9d7c75c2b847ff32a/Qwen_Qwen3-VL-4B-Instruct-Q4_0.gguf"
    private const val QWEN3_VL_4B_BYTES = 2_375_774_112L
    private const val QWEN25_VL_7B_URL = HF + "unsloth/Qwen2.5-VL-7B-Instruct-GGUF/resolve/68bb8bc4b7df5289c143aaec0ab477a7d4051aab/Qwen2.5-VL-7B-Instruct-Q4_0.gguf"
    private const val QWEN25_VL_7B_BYTES = 4_444_119_936L
    private const val HUNYUAN15 = HF + "Comfy-Org/Hunyuan-Video-1.5/resolve/1405a2b738c29b890cf6d03fc038d8d3e92eeed7/"
    private const val A14B_T2V = HF + "QuantStack/Wan2.2-T2V-A14B-GGUF/resolve/73eafba53a1a8f29254e4c77f92e74ea27d7cd6f/"
    private const val A14B_I2V = HF + "jayn7/WAN2.2-I2V_A14B-DISTILL-LIGHTX2V-4STEP-GGUF/resolve/338fb8eedd8f485c9188cf1b1de541721fc81d66/"
    private const val A14B_LIGHTNING = HF + "AbrahamPJ/nightmare-wan22-a14b-lightning/resolve/50dc971dfbf308f4d619e96bf857d1508076926a/"

    val downloads = listOf(
        LocalVideoDownload(
            id = "wan22_ti2v_turbo",
            name = "Wan 2.2 5B Turbo",
            family = LocalVideoFamily.WAN,
            summary = "Text or image to video, 4 steps, 24 fps",
            licenseUrl = "https://huggingface.co/Wan-AI/Wan2.2-TI2V-5B",
            files = listOf(
                "dit.gguf" to (HF + "hum-ma/Wan2.2-TI2V-5B-Turbo-GGUF/resolve/main/Wan2_2-TI2V-5B-Turbo-Q4_0.gguf" to 3_033_897_696L),
                "umt5.gguf" to (UMT5_URL to UMT5_BYTES),
                "tae.safetensors" to ("https://raw.githubusercontent.com/madebyollin/taehv/fa579a9a726b0a55951998d73e309bfdf0abd342/safetensors/taew2_2.safetensors" to 22_848_048L),
            ),
        ),
        LocalVideoDownload(
            id = "wan22_t2v_a14b",
            name = "Wan 2.2 14B T2V Lightning",
            family = LocalVideoFamily.WAN,
            summary = "Text to video on the big Wan (two 14B experts), 4 steps with the Lightning LoRAs, 16 fps. Needs a 12 GB phone.",
            licenseUrl = "https://huggingface.co/Wan-AI/Wan2.2-T2V-A14B",
            files = listOf(
                "dit.gguf" to (A14B_T2V + "LowNoise/Wan2.2-T2V-A14B-LowNoise-Q4_0.gguf" to 8_556_458_496L),
                WAN_HIGH_DIT to (A14B_T2V + "HighNoise/Wan2.2-T2V-A14B-HighNoise-Q4_0.gguf" to 8_556_458_496L),
                "umt5.gguf" to (UMT5_URL to UMT5_BYTES),
                "tae.safetensors" to (TAEW21_URL to TAEW21_BYTES),
            ),
            loras = listOf(
                LocalVideoLoraFile("lightning_high.safetensors", A14B_LIGHTNING + "wan22_t2v_a14b_lightning_high_fp16.safetensors", 613_558_320L, LoraExpert.HIGH),
                LocalVideoLoraFile("lightning_low.safetensors", A14B_LIGHTNING + "wan22_t2v_a14b_lightning_low_fp16.safetensors", 613_558_320L, LoraExpert.LOW),
            ),
            loraFamily = VideoLoraFamily.WAN_A14B_T2V,
        ),
        LocalVideoDownload(
            id = "wan22_i2v_a14b",
            name = "Wan 2.2 14B I2V Lightning",
            family = LocalVideoFamily.WAN,
            summary = "Picture to video on the big Wan, 4-step distilled experts, 16 fps. From text alone, the image tab's model draws the first frame. Needs a 12 GB phone.",
            licenseUrl = "https://huggingface.co/Wan-AI/Wan2.2-I2V-A14B",
            files = listOf(
                "dit.gguf" to (A14B_I2V + "low_noise/wan2.2_i2v_A14b_low_noise_lightx2v_4step-Q4_0.gguf" to 8_567_937_664L),
                WAN_HIGH_DIT to (A14B_I2V + "high_noise_1030/wan2.2_i2v_A14b_high_noise_lightx2v_4step_1030-Q4_0.gguf" to 8_567_937_664L),
                "umt5.gguf" to (UMT5_URL to UMT5_BYTES),
                "tae.safetensors" to (TAEW21_URL to TAEW21_BYTES),
            ),
        ),
        LocalVideoDownload(
            id = "lingbot_video_1_3b",
            name = "LingBot Video 1.3B",
            family = LocalVideoFamily.LINGBOT,
            summary = "Small and quick: text or image to video, 16 fps. Shares its text encoder with MiniMax H3.",
            licenseUrl = "https://huggingface.co/robbyant/lingbot-video-dense-1.3b",
            files = listOf(
                "dit.safetensors" to (HF + "robbyant/lingbot-video-dense-1.3b/resolve/f9789a7d9b4772a47aba62d4eb5282ddefd1da21/transformer/diffusion_pytorch_model.safetensors" to 2_791_967_328L),
                "vae.safetensors" to (HF + "Comfy-Org/Wan_2.1_ComfyUI_repackaged/resolve/d6258323e18f14c60d37899da97ca555f3118259/split_files/vae/wan_2.1_vae.safetensors" to 253_815_318L),
                "llm.gguf" to (QWEN3_VL_4B_URL to QWEN3_VL_4B_BYTES),
            ),
        ),
        LocalVideoDownload(
            id = "hunyuan15_t2v_480p",
            name = "HunyuanVideo 1.5 T2V Lightning",
            family = LocalVideoFamily.HUNYUAN,
            summary = "8B text to video at 480p, 4 steps with the lightx2v LoRA, 24 fps. Heavy: needs a 16 GB phone.",
            licenseUrl = "https://huggingface.co/tencent/HunyuanVideo-1.5/blob/main/LICENSE",
            files = listOf(
                "dit.gguf" to (HF + "jayn7/HunyuanVideo-1.5_T2V_480p-GGUF/resolve/6aac325460d2f2cfe49ad8fb71f5ed2e4f1c5e24/480p/hunyuanvideo1.5_480p_t2v-Q4_K_M.gguf" to 5_090_407_648L),
                "llm.gguf" to (QWEN25_VL_7B_URL to QWEN25_VL_7B_BYTES),
                "byt5.safetensors" to (HUNYUAN15 + "split_files/text_encoders/byt5_small_glyphxl_fp16.safetensors" to 438_643_184L),
                "vae.safetensors" to (HUNYUAN15 + "split_files/vae/hunyuanvideo15_vae_fp16.safetensors" to 2_521_292_758L),
            ),
            loras = listOf(
                LocalVideoLoraFile("lightx2v_4step.safetensors", HUNYUAN15 + "split_files/loras/hunyuanvideo1.5_t2v_480p_lightx2v_4step_lora_rank_32_bf16.safetensors", 341_065_682L, LoraExpert.BOTH),
            ),
            loraFamily = VideoLoraFamily.HUNYUAN_T2V,
        ),
        LocalVideoDownload(
            id = "hunyuan15_i2v_480p",
            name = "HunyuanVideo 1.5 I2V CFG distilled",
            family = LocalVideoFamily.HUNYUAN,
            summary = "8B picture to video at 480p, no CFG pass, 24 fps. From text alone, the image tab's model draws the first frame. Slow; needs a 16 GB phone.",
            licenseUrl = "https://huggingface.co/tencent/HunyuanVideo-1.5/blob/main/LICENSE",
            files = listOf(
                "dit.gguf" to (HF + "jayn7/HunyuanVideo-1.5_I2V_480p-GGUF/resolve/f7b0990f99550d3bb65dc7285dd7a39436ae5362/480p_distilled/hunyuanvideo1.5_480p_i2v_cfg_distilled-Q4_K_M.gguf" to 5_090_407_648L),
                "llm.gguf" to (QWEN25_VL_7B_URL to QWEN25_VL_7B_BYTES),
                "byt5.safetensors" to (HUNYUAN15 + "split_files/text_encoders/byt5_small_glyphxl_fp16.safetensors" to 438_643_184L),
                "vae.safetensors" to (HUNYUAN15 + "split_files/vae/hunyuanvideo15_vae_fp16.safetensors" to 2_521_292_758L),
            ),
        ),
        LocalVideoDownload(
            id = "minimax_h3_fast",
            name = "MiniMax H3",
            family = LocalVideoFamily.MINIMAX_H3,
            summary = "Video with sound from text, or from a start picture used as the first frame. 4 steps, 24 fps. Needs a 12 GB phone.",
            licenseUrl = "https://huggingface.co/MiniMaxAI/MiniMax-H3/blob/main/LICENSE",
            files = listOf(
                "dit.gguf" to (HF + "AbrahamPJ/fasth3-dense-v1-q4_0-gguf/resolve/main/fasth3_dense_v1_euler4_q4_0.gguf" to 11_583_540_608L),
                "vae.gguf" to (HF + "ZawShiShawn/Gestura-MiniMax-H3-VAE-GGUF/resolve/main/split/vae/minimax_h3_video_vae_Q8_0.gguf" to 2_936_962_688L),
                "audio_vae.safetensors" to (HF + "Comfy-Org/MiniMax-H3/resolve/main/vae/minimax_h3_audio_vae_fp32.safetensors" to 605_254_808L),
                "clipproj.safetensors" to (HF + "NicoLab28/ClipProj-MiniMax-H3/resolve/main/mmh3-4b-ClipProj-v3.1.safetensors" to 26_256_128L),
                "llm.gguf" to (QWEN3_VL_4B_URL to QWEN3_VL_4B_BYTES),
            ),
        ),
        LocalVideoDownload(
            id = "minimax_h3_ref",
            name = "MiniMax H3 Reference",
            family = LocalVideoFamily.MINIMAX_H3,
            summary = "Video with sound that keeps a picture's subject (a person, a character) in a new scene; " +
                "call it \"Picture 1\" in the prompt. 4 steps with the Ref2V turbo LoRA. Shares H3's parts.",
            licenseUrl = "https://huggingface.co/MiniMaxAI/MiniMax-H3/blob/main/LICENSE",
            files = listOf(
                "dit.gguf" to (HF + "AbrahamPJ/minimax-h3-ref2va-pruned-q4_0-gguf/resolve/8e38ae9358fdf807889e1b1e1dfb9c4d8271d53d/h3_ref2va_pruned_q4_0.gguf" to 11_564_180_576L),
                "llm_vision.gguf" to (HF + "bartowski/Qwen_Qwen3-VL-4B-Instruct-GGUF/resolve/30cab06d3c6ade289ddc97a9d7c75c2b847ff32a/mmproj-Qwen_Qwen3-VL-4B-Instruct-f16.gguf" to 836_180_256L),
                "vae.gguf" to (HF + "ZawShiShawn/Gestura-MiniMax-H3-VAE-GGUF/resolve/main/split/vae/minimax_h3_video_vae_Q8_0.gguf" to 2_936_962_688L),
                "audio_vae.safetensors" to (HF + "Comfy-Org/MiniMax-H3/resolve/main/vae/minimax_h3_audio_vae_fp32.safetensors" to 605_254_808L),
                "clipproj.safetensors" to (HF + "NicoLab28/ClipProj-MiniMax-H3/resolve/main/mmh3-4b-ClipProj-v3.1.safetensors" to 26_256_128L),
                "llm.gguf" to (QWEN3_VL_4B_URL to QWEN3_VL_4B_BYTES),
            ),
            loras = listOf(
                LocalVideoLoraFile(
                    "ref2v_turbo_4step.safetensors",
                    HF + "Comfy-Org/MiniMax-H3/resolve/4b53a35191437de05370da548e59aeabe2a5a09a/loras/minimax_h3_ref2v_turbo_4step_v0.1_comfyui_bf16.safetensors",
                    1_956_193_000L,
                    LoraExpert.BOTH,
                ),
            ),
            loraFamily = VideoLoraFamily.MINIMAX_H3_REF,
            markers = listOf(H3_REFERENCE_MARKER),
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
            folderName.contains("lingbot") -> LocalVideoFamily.LINGBOT
            folderName.contains("hunyuan") || names.any { it.contains("byt5") } -> LocalVideoFamily.HUNYUAN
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
                // LingBot's Qwen3-VL 4B may be borrowed from an installed Krea 2.
                LocalVideoFamily.LINGBOT -> Unit
                LocalVideoFamily.HUNYUAN -> {
                    if (names.none { it.contains("byt5") }) add("byt5.safetensors")
                    if ("llm.gguf" !in names && names.none { it.contains("qwen") && it.endsWith(".gguf") }) add("llm.gguf (Qwen2.5-VL 7B)")
                }
            }
        }
        return missing.takeIf { it.isNotEmpty() }?.joinToString()
    }

    /** Links [folder] in place, using its name as the model name. */
    fun link(context: Context, folder: File): Result<LocalVideoModel> = runCatching {
        require(folder.isDirectory) { "Not a folder: ${folder.path}" }
        val family = requireNotNull(familyOf(folder)) {
            "${folder.name} does not look like a Wan, MiniMax H3, LingBot or HunyuanVideo folder."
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

    /** Engine file name for a picked weight file, from its own name; null when it is not a weight file. */
    internal fun roleName(original: String): String? {
        val lower = original.lowercase(Locale.ROOT)
        val ext = lower.substringAfterLast('.', "")
        if (ext != "gguf" && ext != "safetensors") return null
        return when {
            lower.contains("clipproj") -> "clipproj.safetensors"
            lower.contains("mmproj") -> "llm_vision.gguf"
            lower.contains("audio") && lower.contains("vae") -> "audio_vae.$ext"
            lower.startsWith("taew") || lower.startsWith("tae.") || lower.contains("_tae") -> "tae.safetensors"
            lower.contains("vae") -> "vae.$ext"
            lower.contains("byt5") -> "byt5.$ext"
            lower.contains("umt5") || lower.startsWith("t5") -> "umt5.$ext"
            lower.contains("qwen") || lower.startsWith("llm") || lower.contains("-vl-") || lower.contains("_vl_") -> "llm.gguf"
            Regex("""high[ _-]?noise|(^|[^a-z])high([^a-z]|$)""").containsMatchIn(lower) -> "$WAN_HIGH_DIT".replace("gguf", ext)
            else -> "dit.$ext"
        }
    }

    /**
     * Copies picked weight files (DiT GGUFs, text encoder, VAE...) into a new model folder, naming
     * each for the engine. A Wan model without a UMT5 borrows one from another installed Wan model.
     */
    suspend fun importFiles(
        context: Context,
        uris: List<android.net.Uri>,
        onProgress: (Float) -> Unit,
    ): LocalVideoModel {
        val docs = uris.map { uri -> uri to com.mrj.fancyai.ui.settings.documentInfo(context, uri, "model.gguf") }
        val roles = docs.map { (uri, doc) ->
            Triple(uri, doc, requireNotNull(roleName(doc.name)) { "${doc.name} is not a .gguf or .safetensors file." })
        }
        roles.groupBy { it.third }.forEach { (role, picked) ->
            require(picked.size == 1) { "Two files would both be $role: ${picked.joinToString { it.second.name }}" }
        }
        val ditDoc = roles.firstOrNull { it.third.startsWith("dit.") }
            ?: error("Pick the model itself (the diffusion .gguf) with its other files.")
        val modelName = ditDoc.second.name.substringBeforeLast('.')
            .replace(Regex("""[-_. ]?(low[ _-]?noise|lownoise)""", RegexOption.IGNORE_CASE), "")
            .ifBlank { "Video model" }
        val names = roles.map { it.second.name.lowercase(Locale.ROOT) } + modelName.lowercase(Locale.ROOT)
        val family = when {
            names.any { it.contains("lingbot") } -> LocalVideoFamily.LINGBOT
            roles.any { it.third.startsWith("byt5") } || names.any { it.contains("hunyuan") } -> LocalVideoFamily.HUNYUAN
            roles.any { it.third.startsWith("clipproj") || it.third.startsWith("audio_vae") } ||
                names.any { it.contains("minimax") || Regex("(^|[^a-z0-9])h3([^a-z0-9]|$)").containsMatchIn(it) } ->
                LocalVideoFamily.MINIMAX_H3
            // A Qwen encoder without UMT5, ByT5 or H3's adapter is LingBot's Qwen3-VL.
            roles.any { it.third == "llm.gguf" } && roles.none { it.third.startsWith("umt5") } -> LocalVideoFamily.LINGBOT
            else -> LocalVideoFamily.WAN
        }
        val base = modelName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "video" }
        val root = root(context).apply { mkdirs() }
        var dir = File(root, base)
        var n = 2
        while (dir.exists()) dir = File(root, "$base($n)").also { n++ }
        check(dir.mkdirs()) { "Could not create ${dir.path}" }
        try {
            val total = roles.sumOf { it.second.size.coerceAtLeast(0L) }.coerceAtLeast(1L)
            var done = 0L
            val buffer = ByteArray(1 shl 20)
            for ((uri, doc, role) in roles) {
                val target = File(dir, role)
                val partial = File(dir, ".$role.part")
                requireNotNull(context.contentResolver.openInputStream(uri)) { "Cannot open ${doc.name}" }.use { input ->
                    partial.outputStream().use { output ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            kotlinx.coroutines.currentCoroutineContext().ensureActive()
                            output.write(buffer, 0, read)
                            done += read
                            onProgress((done.toFloat() / total).coerceIn(0f, 1f))
                        }
                    }
                }
                check(partial.renameTo(target)) { "Could not save ${doc.name}" }
            }
            if (family == LocalVideoFamily.WAN && roles.none { it.third.startsWith("umt5") }) {
                list(context).asSequence()
                    .filter { it.family == LocalVideoFamily.WAN && it.dir != dir }
                    .flatMap { model -> model.contents.listFiles().orEmpty().asSequence() }
                    .firstOrNull { it.isFile && it.name.lowercase(Locale.ROOT).contains("umt5") }
                    ?.let { source ->
                        val target = File(dir, "umt5." + source.extension.lowercase(Locale.ROOT))
                        runCatching { android.system.Os.link(source.absolutePath, target.absolutePath) }
                            .onFailure { source.copyTo(target, overwrite = true) }
                    }
            }
            missingParts(dir, family)?.let { missing -> error("$modelName is missing $missing. Pick it together with the model.") }
            File(dir, "NAME").writeText(modelName)
            File(dir, family.marker).writeText("")
            return checkNotNull(read(dir))
        } catch (failure: Throwable) {
            dir.deleteRecursively()
            throw failure
        }
    }

    /** Removes a linked model's stub, or a downloaded model with its weights. */
    fun remove(model: LocalVideoModel) {
        model.dir.deleteRecursively()
    }

    /** Hard-links a file another downloaded model already has (the shared UMT5 encoder), saving gigabytes. */
    private fun shareFromSibling(
        context: Context,
        download: LocalVideoDownload,
        name: String,
        url: String,
        size: Long,
        target: File,
    ): Boolean {
        val source = downloads.asSequence()
            .filter { it.id != download.id }
            .filter { other -> other.files.any { it.first == name && it.second.second == size } }
            .map { File(File(root(context), it.id), name) }
            .firstOrNull { it.isFile && it.length() == size }
            ?: return false
        return runCatching {
            target.delete()
            android.system.Os.link(source.absolutePath, target.absolutePath)
            target.isFile && target.length() == size
        }.getOrDefault(false)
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
            if (!(target.isFile && target.length() == size) && !shareFromSibling(context, download, name, url, size, target)) {
                downloadFile(context, url, target, expectedSize = size) { done, _ ->
                    onProgress(((completed + done).toFloat() / total).coerceIn(0f, 1f))
                }
            }
            completed += size
            onProgress((completed.toFloat() / total).coerceIn(0f, 1f))
        }
        val loraFamily = download.loraFamily
        if (loraFamily != null) {
            val folder = VideoLoras.directory(context, loraFamily)
            for (lora in download.loras) {
                val target = File(folder, lora.fileName)
                if (!(target.isFile && target.length() == lora.bytes)) {
                    downloadFile(context, lora.url, target, expectedSize = lora.bytes) { done, _ ->
                        onProgress(((completed + done).toFloat() / total).coerceIn(0f, 1f))
                    }
                }
                completed += lora.bytes
                VideoLoras.list(context, loraFamily).firstOrNull { it.file == target }?.let {
                    VideoLoras.save(context, it.copy(enabled = true, strength = 1f, expert = lora.expert))
                }
            }
        }
        download.markers.forEach { File(dir, it).writeText("") }
        File(dir, download.family.marker).writeText("")
        return checkNotNull(read(dir))
    }
}
