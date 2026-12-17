package com.mrj.fancyai.ui.aura

import com.mrj.fancyai.sd.SamplerType
import com.mrj.fancyai.sd.Schedule
import org.json.JSONObject
import java.io.File

/** Steps, CFG, sampler and schedule a model starts with until the user changes them. */
internal data class SamplingDefaults(
    val steps: String,
    val cfg: String,
    val sampler: String,
    val schedule: String,
)

private val DISTILLED_DEFAULTS = SamplingDefaults(DEFAULT_STEPS, DEFAULT_CFG, SamplerType.LCM.name, Schedule.KARRAS.name)
private val FULL_DEFAULTS = SamplingDefaults("20", "7", SamplerType.DPMPP_2M.name, Schedule.KARRAS.name)
private val DISTILLED_NAME = Regex("dmd2|lcm|turbo|lightning|hyper", RegexOption.IGNORE_CASE)

/**
 * Defaults for a Stable Diffusion package. A config.json shipped in the package
 * (Local Dream format: default_steps, default_cfg, default_scheduler) wins field by
 * field. Without one, the community catalog checkpoints are full models that need
 * real sampling (20 steps, CFG 7, DPM++ 2M); everything else keeps the few-step LCM
 * defaults that Fancy's own LCM-merged packages are made for.
 */
internal fun samplingDefaults(modelDir: File, isDit: Boolean): SamplingDefaults {
    if (isDit) {
        // A catalog download notes the steps its few-step LoRA is made for (MOSS SFT 4-step).
        val config = runCatching { File(modelDir, "config.json").takeIf(File::isFile)?.let { JSONObject(it.readText()) } }.getOrNull()
        val steps = config?.optInt("default_steps", 0)?.takeIf { it in 1..50 }?.toString() ?: DEFAULT_STEPS
        return SamplingDefaults(steps, DEFAULT_CFG, SamplerType.EULER.name, Schedule.BETA.name)
    }
    val name = modelDir.name
    val isCatalog = NPU_CATALOG.any { it.folderName == name }
    val base = if (isCatalog && !DISTILLED_NAME.containsMatchIn(name)) FULL_DEFAULTS else DISTILLED_DEFAULTS
    val config = runCatching { File(modelDir, "config.json").takeIf(File::isFile)?.let { JSONObject(it.readText()) } }
        .getOrNull() ?: return base
    val steps = config.optDouble("default_steps").takeIf { !it.isNaN() }
        ?.toInt()?.coerceIn(1, 50)?.toString()
    val cfg = config.optDouble("default_cfg").takeIf { !it.isNaN() }
        ?.coerceIn(1.0, 30.0)?.let { value -> if (value % 1.0 == 0.0) value.toInt().toString() else value.toString() }
    val scheduler = config.optString("default_scheduler").takeIf(String::isNotBlank)?.let(::localDreamScheduler)
    return SamplingDefaults(
        steps = steps ?: if (scheduler?.first == SamplerType.LCM.name) DEFAULT_STEPS else base.steps,
        cfg = cfg ?: if (scheduler?.first == SamplerType.LCM.name) DEFAULT_CFG else base.cfg,
        sampler = scheduler?.first ?: base.sampler,
        schedule = scheduler?.second ?: base.schedule,
    )
}

private fun localDreamScheduler(value: String): Pair<String, String>? = when (value.lowercase()) {
    "dpm" -> SamplerType.DPMPP_2M.name to Schedule.NORMAL.name
    "dpm_karras" -> SamplerType.DPMPP_2M.name to Schedule.KARRAS.name
    "dpm_sde" -> SamplerType.DPMPP_SDE.name to Schedule.NORMAL.name
    "dpm_sde_karras" -> SamplerType.DPMPP_SDE.name to Schedule.KARRAS.name
    "euler" -> SamplerType.EULER.name to Schedule.NORMAL.name
    "euler_karras" -> SamplerType.EULER.name to Schedule.KARRAS.name
    "euler_a" -> SamplerType.EULER_A.name to Schedule.NORMAL.name
    "euler_a_karras" -> SamplerType.EULER_A.name to Schedule.KARRAS.name
    "lcm" -> SamplerType.LCM.name to Schedule.KARRAS.name
    else -> null
}
