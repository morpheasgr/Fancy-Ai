package com.mrj.fancyai.ui.aura

import android.os.Build
import android.util.Log
import com.mrj.fancyai.R
import com.mrj.fancyai.sd.SdModel
import com.mrj.fancyai.util.AppLog
import com.mrj.fancyai.util.downloadFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Ready-made Stable Diffusion packages (community checkpoints converted for the
 * Snapdragon NPU or the MNN CPU runtime). They use the same layout as manual
 * imports, so they install through [SdModel.import].
 */
internal enum class NpuCatalogKind { SD15, SDXL, CPU }

internal data class NpuCatalogEntry(
    val name: String,
    val kind: NpuCatalogKind,
    val url: String,
    val bytes: Long,
) {
    val folderName: String
        get() = SdModel.sanitize(
            name + when (kind) {
                NpuCatalogKind.SD15 -> " NPU"
                NpuCatalogKind.SDXL -> " SDXL NPU"
                NpuCatalogKind.CPU -> " CPU"
            },
        )
}

private const val SD15_REPO = "https://huggingface.co/xororz/sd-qnn/resolve/64d16039e0c3a71d3c5db1faccc090faae93cb28/"
private const val SDXL_REPO = "https://huggingface.co/xororz/sdxl-qnn/resolve/ead90f4635e21e7412b8200a5efd220b0193beeb/"
private const val CPU_REPO = "https://huggingface.co/xororz/sd-mnn/resolve/332f02a38932005d1f5af35c6dab0448f8b13996/"

/** Hexagon build of the SD 1.5 packages that runs on this phone's NPU. */
internal val npuSd15Variant: String by lazy {
    val soc = Build.SOC_MODEL.orEmpty().uppercase()
    val number = Regex("SM(\\d{4})").find(soc)?.groupValues?.get(1)?.toIntOrNull()
    when {
        number == null -> "min"
        number == 8450 || number == 8475 -> "8gen1"
        number >= 8550 -> "8gen2"
        else -> "min"
    }
}

/** The SDXL packages target Snapdragon 8 Gen 3 and newer. */
internal val npuSdxlSupported: Boolean by lazy {
    val soc = Build.SOC_MODEL.orEmpty().uppercase()
    val number = Regex("SM(\\d{4})").find(soc)?.groupValues?.get(1)?.toIntOrNull() ?: 0
    number >= 8650
}

private fun sd15(name: String, base: String, gen1: Long, gen2: Long, min: Long): NpuCatalogEntry {
    val variant = npuSd15Variant
    val bytes = when (variant) {
        "8gen1" -> gen1
        "8gen2" -> gen2
        else -> min
    }
    return NpuCatalogEntry(name, NpuCatalogKind.SD15, "$SD15_REPO${base}_qnn2.28_$variant.zip", bytes)
}

private fun sdxl(name: String, file: String, bytes: Long) =
    NpuCatalogEntry(name, NpuCatalogKind.SDXL, SDXL_REPO + file, bytes)

private fun cpu(name: String, file: String, bytes: Long) =
    NpuCatalogEntry(name, NpuCatalogKind.CPU, CPU_REPO + file, bytes)

internal val NPU_CATALOG: List<NpuCatalogEntry> by lazy {
    listOf(
    sd15("Absolute Reality", "AbsoluteReality", 1059732796L, 1054661172L, 993451663L),
    sd15("Anything V5", "AnythingV5", 1061290117L, 1057820237L, 995100213L),
    sd15("ChilloutMix", "ChilloutMix", 1073617353L, 1069856038L, 1007485231L),
    sd15("Counterfeit V3.0", "counterfeitV30", 1034536350L, 1034414820L, 1157039313L),
    sd15("CrossKemono 2.5", "CrossKemono2.5", 1072385058L, 1068054709L, 1006705044L),
    sd15("CuteYukiMix", "CuteYukiMix", 1059582346L, 1057299173L, 993526703L),
    sd15("DarkSushi V4", "DarkSushiV4", 1033284420L, 1033065066L, 1157705057L),
    sd15("DreamShaper V8", "DreamShaperV8", 1032481706L, 1032290626L, 1154529244L),
    sd15("HyperSpire V5", "HyperSpireV5", 1071984420L, 1067653544L, 1005874378L),
    sd15("Majicmix Realistic V7", "MajicmixRealisticV7", 1059073569L, 1055975131L, 993001718L),
    sd15("MeinaMix V12", "MeinaMixV12", 1032314916L, 1031765133L, 1156786441L),
    sd15("Mistoon Anime V3", "MistoonAnimeV3", 1057071590L, 1052577511L, 990892974L),
    sd15("Nai Anime V2", "NaiAnimeV2", 1055448913L, 1052105518L, 989892898L),
    sd15("NeverEndingDream V122", "NeverEndingDreamV122", 1032366907L, 1031689930L, 1156937629L),
    sd15("QteaMix", "QteaMix", 1061160208L, 1056615116L, 995347176L),
    sd15("Realisian V6", "RealisianV6", 1044639038L, 1043759055L, 1166389677L),
    sd15("Realistic Vision Hyper", "RealisticVisionHyper", 1072234959L, 1068141522L, 1005957458L),
    sd15("Superinvincible V2", "superinvinciblev2", 1033102184L, 1032658974L, 1157436046L),
    sd15("SweetMix V22 Flat", "SweetMixV22Flat", 1032689513L, 1032146162L, 1157637084L),
    sd15("Unstable Illusion", "unStableIllusion", 1072504395L, 1069134400L, 1006709026L),
    sdxl("Anikawa V4", "anikawa_v4_qnn2.28_8gen3.zip", 3729112783L),
    sdxl("Animagine V4", "animagine_v4_qnn2.28_8gen3.zip", 3752469362L),
    sdxl("Chenkinnoob V0.5 DMD2", "chenkinnoob_v0.5_dmd2_qnn2.28_8gen3.zip", 3456740577L),
    sdxl("Chenkinnoob V0.5", "chenkinnoob_v0.5_qnn2.28_8gen3.zip", 3448038228L),
    sdxl("Counterfeit V2.5", "counterfeit_v2.5_qnn2.28_8gen3.zip", 3750506037L),
    sdxl("Cyber Realistic V10 DMD2", "cyber_realistic_v10_dmd2_qnn2.28_8gen3.zip", 3745395451L),
    sdxl("Cyber Realistic V10", "cyber_realistic_v10_qnn2.28_8gen3.zip", 3745235842L),
    sdxl("Dreamshaper", "dreamshaper_qnn2.28_8gen3.zip", 3753755544L),
    sdxl("Epic Realism", "epic_realism_qnn2.28_8gen3.zip", 3502991005L),
    sdxl("Furrytoonmix V3", "furrytoonmix_v3_qnn2.28_8gen3.zip", 3728917179L),
    sdxl("Gonzalomo V7 DMD2", "gonzalomo_v7_dmd2_qnn2.28_8gen3.zip", 3746696804L),
    sdxl("Gonzalomo V7", "gonzalomo_v7_qnn2.28_8gen3.zip", 3748103946L),
    sdxl("Illustrij V21", "illustrij_v21_qnn2.28_8gen3.zip", 3716099909L),
    sdxl("Illustrious V16 DMD2", "illustrious_v16_dmd2_qnn2.28_8gen3.zip", 3722127035L),
    sdxl("Illustrious V16", "illustrious_v16_qnn2.28_8gen3.zip", 3726876852L),
    sdxl("Illustrious V17 DMD2", "illustrious_v17_dmd2_qnn2.28_8gen3.zip", 3720464362L),
    sdxl("Illustrious V17", "illustrious_v17_qnn2.28_8gen3.zip", 3723557978L),
    sdxl("Intorealism Ultra V11", "intorealism_ultra_v11_qnn2.28_8gen3.zip", 3745911651L),
    sdxl("Juggernaut DMD2", "juggernaut_dmd2_qnn2.28_8gen3.zip", 3748655389L),
    sdxl("Juggernaut", "juggernaut_qnn2.28_8gen3.zip", 3747687306L),
    sdxl("Lemonsugarmix V3", "lemonsugarmix_v3_qnn2.28_8gen3.zip", 3722930867L),
    sdxl("Miaomiao Harem V2", "miaomiao_harem_v2_qnn2.28_8gen3.zip", 3445585440L),
    sdxl("Miaomiao Realskin V1.4", "miaomiao_realskin_v1.4_qnn2.28_8gen3.zip", 3461578277L),
    sdxl("Noobai Vpred", "noobai_vpred_qnn2.28_8gen3.zip", 3443971931L),
    sdxl("Nova Orange Rex V1", "nova_orange_rex_v1_qnn2.28_8gen3.zip", 3723477809L),
    sdxl("Novaanime V18", "novaanime_v18_qnn2.28_8gen3.zip", 3724396542L),
    sdxl("Novaanime V19 DMD2", "novaanime_v19_dmd2_qnn2.28_8gen3.zip", 3733213121L),
    sdxl("Novaanime V19", "novaanime_v19_qnn2.28_8gen3.zip", 3732162768L),
    sdxl("Novafurry V18", "novafurry_v18_qnn2.28_8gen3.zip", 3724017895L),
    sdxl("Perfect Deliberate V9", "perfect_deliberate_v9_qnn2.28_8gen3.zip", 3724959205L),
    sdxl("Perfection Realistic V8", "perfection_realistic_v8_qnn2.28_8gen3.zip", 3735902139L),
    sdxl("Ponydiffusion V6XL", "ponydiffusion_v6xl_qnn2.28_8gen3.zip", 3725876252L),
    sdxl("Pppanimix V20", "pppanimix_v20_qnn2.28_8gen3.zip", 3731176662L),
    sdxl("Prefect Illustrious V8", "prefect_illustrious_v8_qnn2.28_8gen3.zip", 3732606258L),
    sdxl("Raehoshi V10 DMD2", "raehoshi_v10_dmd2_qnn2.28_8gen3.zip", 3739505928L),
    sdxl("Raehoshi V10", "raehoshi_v10_qnn2.28_8gen3.zip", 3737860487L),
    sdxl("Realvis XL V5 DMD2", "realvis_xl_v5_dmd2_qnn2.28_8gen3.zip", 3504486107L),
    sdxl("Realvis XL V5", "realvis_xl_v5_qnn2.28_8gen3.zip", 3499694289L),
    sdxl("Reed Xxx V14", "reed_xxx_v14_qnn2.28_8gen3.zip", 3727643206L),
    sdxl("Rin Anime Blend V4", "rin_anime_blend_v4_qnn2.28_8gen3.zip", 3727548766L),
    sdxl("Rin Animepopcute V4 DMD2", "rin_animepopcute_v4_dmd2_qnn2.28_8gen3.zip", 3736410551L),
    sdxl("Rin Animepopcute V4", "rin_animepopcute_v4_qnn2.28_8gen3.zip", 3735458342L),
    sdxl("Rin Featherfall V4", "rin_featherfall_v4_qnn2.28_8gen3.zip", 3736269305L),
    sdxl("Rin Flanime V4 DMD2", "rin_flanime_v4_dmd2_qnn2.28_8gen3.zip", 3735667929L),
    sdxl("Rin Flanime V4", "rin_flanime_v4_qnn2.28_8gen3.zip", 3734846226L),
    sdxl("SDXL Base", "sdxl_base_qnn2.28_8gen3.zip", 3753226114L),
    cpu("Absolute Reality", "AbsoluteReality.zip", 1190041452L),
    cpu("Anything V5", "AnythingV5.zip", 1191044427L),
    cpu("ChilloutMix", "ChilloutMix.zip", 1203917293L),
    cpu("CuteYukiMix", "CuteYukiMix.zip", 1188112898L),
    cpu("QteaMix", "QteaMix.zip", 1191096924L),    )
}

internal fun AuraController.installNpuCatalogModel(entry: NpuCatalogEntry) {
    if (state.operation != null || state.generating) return
    state = state.copy(error = null)
    importJob = scope.launch {
        val zip = File(app.cacheDir, "npu-catalog/${entry.folderName}.zip")
        val installed = try {
            withContext(Dispatchers.IO) {
                val downloading = app.getString(R.string.aura_catalog_downloading, entry.name)
                operation(downloading, 0f)
                downloadFile(
                    context = app,
                    url = entry.url,
                    target = zip,
                    expectedSize = entry.bytes,
                ) { read, total ->
                    operation(downloading, if (total > 0L) read.toFloat() / total else null)
                }
                val unpacking = app.getString(R.string.aura_unpacking_model, entry.name)
                operation(unpacking, 0f)
                SdModel.import(
                    ctx = app,
                    zip = zip,
                    name = entry.folderName,
                    onStage = { operation(unpacking) },
                ) { read, total ->
                    operation(unpacking, if (total > 0L) read.toFloat() / total else null)
                }.also { zip.delete() }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            AppLog.write(Log.ERROR, "Aura", "Catalog model install failed: ${entry.name}", failure)
            zip.delete()
            null
        } finally {
            operation(null)
        }
        if (installed == null) {
            state = state.copy(error = app.getString(R.string.aura_catalog_failed, entry.name))
        } else {
            unloadModel()
            refresh(installed.path)
        }
    }
}
