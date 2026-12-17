package com.mrj.fancyai.ui.aura

import java.io.File

// Helpers for model folders linked in place (see AuraController.linkExternalFolder).

private val WEIGHT_EXTENSIONS = listOf(".gguf", ".safetensors")

private fun File.isWeightFile(): Boolean =
    isFile && length() > 0L && WEIGHT_EXTENSIONS.any { name.endsWith(it, ignoreCase = true) }

/** Names of files that are not the diffusion model itself (encoders, VAEs, LoRAs, projectors). */
private fun isAuxiliaryWeight(name: String): Boolean {
    val lower = name.lowercase()
    return lower.startsWith("llm") || lower.contains("vae") || lower.startsWith("ae.") ||
        lower.contains("clip") || lower.contains("text_encoder") || lower.startsWith("t5") ||
        lower.contains("umt5") || lower.contains("t5xxl") || lower.contains("mmproj") ||
        lower.contains("vision") || lower.startsWith("tae") || lower.contains("lora") ||
        lower.contains("qwen3") || lower.contains("qwen_3") || lower.contains("tokenizer") ||
        lower.contains("dit_high") || lower.contains("upscal") || lower.contains("esrgan")
}

/** The diffusion weights of a model folder: `dit.gguf` / `dit.safetensors`, else the largest other weight file. */
internal fun linkedFolderDiffusionFile(folder: File): File? {
    listOf("dit.gguf", "dit.safetensors", "diffusion_model.gguf", "diffusion_model.safetensors").forEach { name ->
        File(folder, name).takeIf { it.isWeightFile() }?.let { return it }
    }
    return folder.listFiles().orEmpty()
        .filter { it.isWeightFile() && !isAuxiliaryWeight(it.name) }
        .maxByOrNull { it.length() }
}

/** The family a folder name points to, for Nightmare-style names such as `moss_image` or `flux2_klein_9b`. */
internal fun linkedFolderFamily(folder: File): AuraImportFamily? {
    val name = folder.name.lowercase()
    return when {
        name.contains("ideogram") -> AuraImportFamily.IDEOGRAM4
        name.contains("h3") && name.contains("image") -> AuraImportFamily.H3_IMAGE
        name.contains("moss") -> AuraImportFamily.MOSS
        name.contains("krea") -> AuraImportFamily.KREA2
        name.contains("qwen") -> AuraImportFamily.QWEN_21
        name.contains("anima") -> AuraImportFamily.ANIMA
        name.contains("flux3") || name.contains("flux_3") || name.contains("klein3") || name.contains("klein_3") -> AuraImportFamily.KLEIN_3
        name.contains("klein") && (name.contains("9b") || name.contains("9_b")) -> AuraImportFamily.KLEIN_9B
        name.contains("klein") || name.contains("flux2") || name.contains("flux_2") -> AuraImportFamily.KLEIN_4B
        name.contains("z_image") || name.contains("zimage") || name.contains("z-image") || name.contains("zit") -> AuraImportFamily.ZIT
        name.contains("flux1") || name.contains("flux_1") || name.contains("flux-1") -> AuraImportFamily.FLUX_1
        name.contains("sdxl") -> AuraImportFamily.SDXL
        name.contains("sd15") || name.contains("sd1.5") || name.contains("sd_1.5") -> AuraImportFamily.SD15
        else -> null
    }
}

/** The folder's own name, made safe to use as a single folder name in app storage. */
internal fun linkedFolderName(folder: File): String {
    val clean = folder.name.replace('/', '_').replace('\u0000', '_').trim()
    return when {
        clean.isEmpty() || clean == "." || clean == ".." -> "model_${System.currentTimeMillis()}"
        clean.startsWith(".") -> "_$clean"
        else -> clean
    }
}

/** True when [modelDir] links a folder that brings its own text encoder and VAE. */
internal fun linkedFolderHasComponents(modelDir: File): Boolean {
    val linked = File(modelDir, ".linkdir").takeIf { it.isFile }?.readText()?.trim()?.let(::File) ?: return false
    if (!linked.isDirectory) return false
    val files = linked.listFiles().orEmpty().filter { it.isWeightFile() }
    val hasVae = files.any { it.name.equals("vae.safetensors", true) || it.name.equals("ae.safetensors", true) }
    val hasEncoder = files.any {
        val lower = it.name.lowercase()
        (lower.startsWith("llm") && !lower.contains("vision")) || lower.contains("text_encoder") ||
            lower.startsWith("t5") || lower.contains("qwen3")
    }
    return hasVae && hasEncoder
}
