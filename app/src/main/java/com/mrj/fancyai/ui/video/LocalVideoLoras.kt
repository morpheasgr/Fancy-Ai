package com.mrj.fancyai.ui.video

import android.content.Context
import android.net.Uri
import androidx.core.content.edit
import com.mrj.fancyai.sd.SdModel
import com.mrj.fancyai.service.HIGH_NOISE_LORA
import com.mrj.fancyai.ui.settings.documentInfo
import java.io.File
import java.util.Locale

/** LoRAs only fit the architecture they were trained on, so each video model kind keeps its own. */
internal enum class VideoLoraFamily(val folder: String, val label: String) {
    WAN_5B("wan22_5b", "Wan 2.2 5B"),
    WAN_A14B_T2V("wan22_a14b_t2v", "Wan 2.2 A14B T2V"),
    WAN_A14B_I2V("wan22_a14b_i2v", "Wan 2.2 A14B I2V"),
    MINIMAX_H3("minimax_h3", "MiniMax H3"),
    MINIMAX_H3_REF("minimax_h3_ref", "MiniMax H3 Reference"),
    LINGBOT("lingbot", "LingBot Video"),
    HUNYUAN_T2V("hunyuan15_t2v", "HunyuanVideo 1.5 T2V"),
    HUNYUAN_I2V("hunyuan15_i2v", "HunyuanVideo 1.5 I2V"),
}

/** Which Wan 2.2 A14B expert a LoRA patches; other models have one transformer. */
internal enum class LoraExpert { BOTH, HIGH, LOW }

internal data class VideoLora(
    val file: File,
    val family: VideoLoraFamily,
    val enabled: Boolean,
    val strength: Float,
    val expert: LoraExpert,
) {
    val name: String get() = file.nameWithoutExtension
}

internal val LocalVideoModel.loraFamily: VideoLoraFamily
    get() = when {
        family == LocalVideoFamily.MINIMAX_H3 && isH3Reference -> VideoLoraFamily.MINIMAX_H3_REF
        family == LocalVideoFamily.MINIMAX_H3 -> VideoLoraFamily.MINIMAX_H3
        family == LocalVideoFamily.LINGBOT -> VideoLoraFamily.LINGBOT
        family == LocalVideoFamily.HUNYUAN -> if (supportsStartImage) VideoLoraFamily.HUNYUAN_I2V else VideoLoraFamily.HUNYUAN_T2V
        isA14bI2v -> VideoLoraFamily.WAN_A14B_I2V
        isA14b -> VideoLoraFamily.WAN_A14B_T2V
        else -> VideoLoraFamily.WAN_5B
    }

internal object VideoLoras {
    private const val PREFERENCES = "video_loras"

    /** Under files/loras, which the image service accepts LoRAs from. */
    fun directory(context: Context, family: VideoLoraFamily): File =
        File(File(context.filesDir, "loras"), "video_${family.folder}").apply { mkdirs() }

    fun list(context: Context, family: VideoLoraFamily): List<VideoLora> {
        val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        return directory(context, family).listFiles()
            ?.filter { it.isFile && it.name.endsWith(".safetensors", ignoreCase = true) }
            .orEmpty()
            .map { file ->
                val key = key(family, file)
                VideoLora(
                    file = file,
                    family = family,
                    enabled = preferences.getBoolean("$key.enabled", false),
                    strength = preferences.getFloat("$key.strength", 1f),
                    expert = preferences.getString("$key.expert", null)
                        ?.let { runCatching { LoraExpert.valueOf(it) }.getOrNull() }
                        ?: guessExpert(file.name),
                )
            }
            .sortedBy { it.name.lowercase(Locale.ROOT) }
    }

    /** Wan 2.2 LoRAs usually come as a high-noise and a low-noise file named after their expert. */
    private fun guessExpert(name: String): LoraExpert {
        val lower = name.lowercase(Locale.ROOT)
        return when {
            Regex("""(^|[^a-z])(high|hn|high_noise|highnoise)([^a-z]|$)""").containsMatchIn(lower) -> LoraExpert.HIGH
            Regex("""(^|[^a-z])(low|ln|low_noise|lownoise)([^a-z]|$)""").containsMatchIn(lower) -> LoraExpert.LOW
            else -> LoraExpert.BOTH
        }
    }

    fun import(context: Context, uri: Uri, family: VideoLoraFamily): VideoLora {
        val name = documentInfo(context, uri, "lora.safetensors").name
        require(name.endsWith(".safetensors", ignoreCase = true)) { "LoRAs must be .safetensors files" }
        val clean = SdModel.sanitize(name.substringBeforeLast('.')).ifBlank { "lora" }
        val folder = directory(context, family)
        var target = File(folder, "$clean.safetensors")
        var index = 2
        while (target.exists()) target = File(folder, "$clean-${index++}.safetensors")
        val partial = File(folder, ".${target.name}.part")
        try {
            requireNotNull(context.contentResolver.openInputStream(uri)) { "Cannot open $name" }.use { input ->
                partial.outputStream().use { input.copyTo(it, 1 shl 20) }
            }
            check(partial.renameTo(target))
        } finally {
            partial.delete()
        }
        save(context, list(context, family).first { it.file == target }.copy(enabled = true))
        return list(context, family).first { it.file == target }
    }

    fun save(context: Context, lora: VideoLora) {
        val key = key(lora.family, lora.file)
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit {
            putBoolean("$key.enabled", lora.enabled)
            putFloat("$key.strength", lora.strength)
            putString("$key.expert", lora.expert.name)
        }
    }

    fun delete(context: Context, lora: VideoLora) {
        lora.file.delete()
        val key = key(lora.family, lora.file)
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit {
            remove("$key.enabled"); remove("$key.strength"); remove("$key.expert")
        }
    }

    /** Engine paths and strengths for the enabled LoRAs of [model]. */
    fun request(context: Context, model: LocalVideoModel): Pair<List<String>, List<Float>> {
        val paths = mutableListOf<String>()
        val strengths = mutableListOf<Float>()
        list(context, model.loraFamily).filter { it.enabled && it.strength != 0f }.forEach { lora ->
            val path = lora.file.absolutePath
            val targets = if (!model.isA14b) listOf(path) else when (lora.expert) {
                LoraExpert.BOTH -> listOf(path, HIGH_NOISE_LORA + path)
                LoraExpert.HIGH -> listOf(HIGH_NOISE_LORA + path)
                LoraExpert.LOW -> listOf(path)
            }
            targets.forEach { paths += it; strengths += lora.strength }
        }
        return paths to strengths
    }

    private fun key(family: VideoLoraFamily, file: File) = "${family.folder}.${file.name}"
}
