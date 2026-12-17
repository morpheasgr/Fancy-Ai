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
internal enum class NpuCatalogKind { SD15, SDXL, CPU, DIT }

/** The catalog dialog's tabs: Mr. J's tab mixes kinds, read live from his account ([MrjCatalog]). */
internal enum class CatalogTab { DIT, MRJ, SD15, SDXL, CPU }

/**
 * A catalog package. SD packages are one zip ([url]). DiT models ([NpuCatalogKind.DIT]) are a
 * diffusion model file ([url], saved as [ditFileName]) plus an optional LoRA the model is made
 * for ([ownLora], applied at 1.0 on every run), and use the family's shared encoder and VAE.
 */
internal data class NpuCatalogEntry(
    val name: String,
    val kind: NpuCatalogKind,
    val url: String,
    val bytes: Long,
    val ditFileName: String = "",
    val ownLora: DitBaseFile? = null,
    val family: AuraImportFamily? = null,
    val defaultSteps: Int? = null,
    /** A warning shown under the entry (for example a QNN build newer than Fancy's runtime). */
    val note: String? = null,
    /** Further files the model needs, saved beside the diffusion model (its own VAE, an adapter). */
    val extras: List<DitBaseFile> = emptyList(),
    /** Also fetch the uncensored Qwen3-VL 4B into the shared encoder folder, if it is not there yet. */
    val unredactedEncoder: Boolean = false,
) {
    val folderName: String
        get() = SdModel.sanitize(
            name + when (kind) {
                NpuCatalogKind.SD15 -> " NPU"
                NpuCatalogKind.SDXL -> " SDXL NPU"
                NpuCatalogKind.CPU -> " CPU"
                NpuCatalogKind.DIT -> ""
            },
        )

    val totalBytes: Long
        get() = bytes + (ownLora?.size ?: 0L) + extras.sumOf { it.size } +
            (if (unredactedEncoder) com.mrj.fancyai.ui.video.LocalVideoModels.UNREDACTED_BYTES else 0L)
}

/** Folder inside a model folder that holds the LoRA the model is made for (see [ownLoraFile]). */
internal const val OWN_LORA_DIR = "own_lora"

private const val MOSS_REPO = "https://huggingface.co/AbrahamPJ/nightmare-moss-image/resolve/main/"
private const val MOSS_SFT_BYTES = 3_217_359_072L

private fun moss(name: String, file: String, bytes: Long, steps: Int, lora: DitBaseFile?) = NpuCatalogEntry(
    name = name,
    kind = NpuCatalogKind.DIT,
    url = MOSS_REPO + file,
    bytes = bytes,
    ditFileName = file,
    ownLora = lora,
    family = AuraImportFamily.MOSS,
    defaultSteps = steps,
)

private val DIT_CATALOG: List<NpuCatalogEntry> by lazy {
    listOf(
    // SFT with lodestones' 8-step DMD LoRA, pinned to the commit Nightmare tested (the file
    // name says "latest", so main can change under it at the same size).
    moss(
        "MOSS-Image SFT 8-step", "moss-image-sft-q4_0.gguf", MOSS_SFT_BYTES, 8,
        DitBaseFile(
            "lora_latest.safetensors",
            "https://huggingface.co/lodestones/MOSS-Image-SFT-8-steps-dmd/resolve/f95df83b5e90ae91ea412434b3f9b7f1c8c6314f/lora_latest.safetensors",
            1_189_176_800L,
        ),
    ),
    moss(
        "MOSS-Image SFT 4-step", "moss-image-sft-q4_0.gguf", MOSS_SFT_BYTES, 4,
        DitBaseFile(
            "moss_image_sft_4step_v2.0.safetensors",
            "https://huggingface.co/akhaliq/MOSS-Image-SFT-4-steps/resolve/main/moss_image_sft_4step_v2.0.safetensors",
            1_189_176_752L,
        ),
    ),
    moss(
        "MOSS-Image Base 8-step", "moss-image-base-q4_0.gguf", MOSS_SFT_BYTES, 8,
        DitBaseFile(
            "lora.safetensors",
            "https://huggingface.co/lodestones/MOSS-Image-Base-8-steps-dmd/resolve/main/lora.safetensors",
            1_189_176_800L,
        ),
    ),
    // SFT with the 8-step LoRA merged in before quantizing: no LoRA at run time, so the fastest MOSS.
    moss("MOSS-Image Turbo 8-step", "moss-image-turbo-q4_0-molbal.gguf", 3_328_170_880L, 8, null),
    // Ideogram 4 with ostris' TurboTime LoRA, applied on every run: the base needs 20+ steps
    // and a second unconditional model.
    NpuCatalogEntry(
        name = "Ideogram 4 (8 steps)",
        kind = NpuCatalogKind.DIT,
        url = "https://huggingface.co/leejet/ideogram-4-GGUF/resolve/main/ideogram4-Q4_0.gguf",
        bytes = 5_643_820_832L,
        ditFileName = "ideogram4-Q4_0.gguf",
        ownLora = DitBaseFile(
            "ideogram_4_turbotime_v1.safetensors",
            "https://huggingface.co/ostris/ideogram_4_turbotime_lora/resolve/main/ideogram_4_turbotime_v1.safetensors",
            846_778_576L,
        ),
        family = AuraImportFamily.IDEOGRAM4,
        defaultSteps = 8,
    ),
    // MiniMax H3 Image: H3's 20B transformer without the audio half, distilled to 6 steps. It reads
    // the uncensored Qwen3-VL 4B (shared with MiniMax H3 video) through the ClipProj adapter, and
    // decodes with its own image VAE.
    NpuCatalogEntry(
        name = "MiniMax H3 Image (6 steps)",
        kind = NpuCatalogKind.DIT,
        url = "https://huggingface.co/AbrahamPJ/minimax-h3-image-q4_0-gguf/resolve/main/minimax_h3_image_q4_0.gguf",
        bytes = 11_573_102_144L,
        ditFileName = "minimax_h3_image_q4_0.gguf",
        family = AuraImportFamily.H3_IMAGE,
        defaultSteps = 6,
        extras = listOf(
            DitBaseFile(
                "vae.safetensors",
                "https://huggingface.co/Comfy-Org/MiniMax-H3-Image/resolve/main/vae/minimax_h3_image_vae_fp16.safetensors",
                1_168_505_312L,
            ),
            DitBaseFile(
                "clipproj.safetensors",
                "https://huggingface.co/NicoLab28/ClipProj-MiniMax-H3/resolve/main/mmh3-4b-ClipProj-v3.1.safetensors",
                26_256_128L,
            ),
        ),
        unredactedEncoder = true,
    ),
    dit("Z-Image Turbo", "https://huggingface.co/leejet/Z-Image-Turbo-GGUF/resolve/main/z_image_turbo-Q4_0.gguf", 3_683_370_944L, AuraImportFamily.ZIT, 8),
    dit("NitroFusion 2 (1-2 steps)", "https://huggingface.co/AbrahamPJ/nightmare-nitrofusion2/resolve/main/nf2-Q4_0.gguf", 3_506_423_872L, AuraImportFamily.ZIT, 2),
    dit("FLUX.2 Klein 4B", "https://huggingface.co/leejet/FLUX.2-klein-4B-GGUF/resolve/main/flux-2-klein-4b-Q4_0.gguf", 2_460_378_560L, AuraImportFamily.KLEIN_4B, 4),
    dit("FLUX.2 Klein 9B", "https://huggingface.co/leejet/FLUX.2-klein-9B-GGUF/resolve/main/flux-2-klein-9b-Q4_0.gguf", 5_616_208_032L, AuraImportFamily.KLEIN_9B, 4),
    dit("FLUX.3 Image Klein", "https://huggingface.co/leejet/flux-3-image-klein-GGUF/resolve/main/flux3-image-klein-Q4_0.gguf", 3_514_023_104L, AuraImportFamily.KLEIN_3, 16),
    dit("FLUX.1 dev", "https://huggingface.co/city96/FLUX.1-dev-gguf/resolve/main/flux1-dev-Q4_0.gguf", 6_791_167_136L, AuraImportFamily.FLUX_1, 20),
    )
}

/** A single-file DiT model the DiT tab offers, with the steps it is made for. */
private fun dit(name: String, url: String, bytes: Long, family: AuraImportFamily, steps: Int) = NpuCatalogEntry(
    name = name,
    kind = NpuCatalogKind.DIT,
    url = url,
    bytes = bytes,
    ditFileName = url.substringAfterLast('/'),
    family = family,
    defaultSteps = steps,
)

/** Mr-J-369's ready-to-use Q4_0 DiT models (huggingface.co/Mr-J-369/dit-Q4_0-Qualcomm). */
private const val COMMUNITY_DIT_REPO = "https://huggingface.co/Mr-J-369/dit-Q4_0-Qualcomm/resolve/main/"
private val COMMUNITY_DIT_FILES = listOf(
    "Flux2Klein9B-p-master-Q4_0.gguf" to 5_254_469_888L,
    "IntoRealismZITV10-Q4_0.gguf" to 4_511_516_608L,
    "Jib_Mix_Moss_V3-fp8-Q4_0.gguf" to 3_328_170_752L,
    "Klein-9B-jibMixKlein_v10Temptation-Q4_0.gguf" to 5_254_509_952L,
    "Klein9B-MoodyDesireMix-Q4_0.gguf" to 5_254_469_888L,
    "Klein9B-gonzalomo-Q4_0.gguf" to 5_254_509_952L,
    "Klein9B-x3n0FluxX-Q4_0.gguf" to 5_254_469_888L,
    "Krea2-gonzalomo-Q4_0.gguf" to 7_212_902_176L,
    "MOSS-IMAGINIX_FP8-Q4_0.gguf" to 3_328_170_848L,
    "Moody-Moss-Mix-V7.1_00001__clean-fp8-Q4_0.gguf" to 3_328_170_752L,
    "ReaZIT-v10-Q4_0.gguf" to 4_511_532_000L,
    "Snofs-KleinDistilled-9B-Q4_0.gguf" to 5_616_228_512L,
    "UnrealVision-ZIT-Q4_0.gguf" to 4_511_371_200L,
    "ZIT-By-Stable-Yogi-Q4_0.gguf" to 4_511_516_608L,
    "analogMadnessKrea2Turbo_v40_3254938-Q4_0.gguf" to 7_673_031_680L,
    "anima-novaOrangeAM_v5029B-Q4_0.gguf" to 1_719_541_280L,
    "f**ktoyNoirKrea2_v10-Q4_0.gguf" to 7_672_991_616L,
    "flux-2-klein-4b-Q4_0.gguf" to 2_460_393_920L,
    "flux-2-klein-9b_finalcut_fp16-Q4_0.gguf" to 5_616_228_608L,
    "flux1-fluxArtfusion4Steps_v12-Q4_0.gguf" to 6_776_865_696L,
    "flux1-gonzalomoChroma_v12FP8UNET-Q4_0.gguf" to 6_776_865_696L,
    "flux1-ultimateFlux6steps_v10-Q4_0.gguf" to 6_776_865_696L,
    "flux2Klein4BClear_fp8-Q4_0.gguf" to 2_256_904_640L,
    "flux3Klein_klein_3299303-Q4_0.gguf" to 3_514_045_120L,
    "hotXXXRealisticAnimaMix_v10-Q4_0.gguf" to 1_252_358_144L,
    "klein4B-unstableRevolution-Q4_0.gguf" to 2_256_904_640L,
    "kleinCenter4B_v33Schnell-Q4_0.gguf" to 2_256_904_704L,
    "krea2-AsianFusion_V1.0_fp8-Q4_0.gguf" to 7_672_991_616L,
    "krea2-IntoRealismK2FlashV3_int8_convrot-Q4_0.gguf" to 7_672_991_616L,
    "krea2-kromafineTurbo-Q4_0.gguf" to 7_672_991_616L,
    "krea2turbobadmilkmela_v10-Q4_0.gguf" to 7_672_991_616L,
    "kromoss_v10-Q4_0.gguf" to 3_328_170_752L,
    "lustifyNSFWCheckpoint_v10Krea2_2997637-Q4_0.gguf" to 7_672_991_616L,
    "moodyREDKrea2NsfwSfw_fp8Krea2TurboV10-Q4_0.gguf" to 7_672_991_616L,
    "moss-image-finalcut-6step-Q4_0.gguf" to 3_328_170_752L,
    "moss-lexivisionM_V10-Q4_0.gguf" to 3_328_170_848L,
    "moss-realismByStableYogi_v15Fp8-Q4_0.gguf" to 3_328_170_848L,
    "oneObsessionAnima_v40-Q4_0.gguf" to 1_252_358_144L,
    "snofsMossV1SFT_int8ConvRot-Q4_0.gguf" to 3_328_170_848L,
    "velvetmuseKrea2Turbo_v35_3277413-Q4_0.gguf" to 7_676_539_776L,
    "waiANIMA_v10Base10-Q4_0.gguf" to 1_252_358_144L,
    "zit-gonzalomoZpop_insta2_2903967-Q4_0.gguf" to 4_511_375_232L,
    "zit-lexivisionII_lexivisionZV104step-Q4_0.gguf" to 4_511_371_200L,
    "zitZEUSDARKMOPZITZEUS_zitZEUSVMHV3-Q4_0.gguf" to 4_511_371_200L,
)

/** The family a DiT file name points to, for names such as `Klein9B-gonzalomo` or `krea2-kromafineTurbo`. */
internal fun ditFileFamily(fileName: String): AuraImportFamily? {
    val n = fileName.lowercase()
    return when {
        n.contains("ideogram") -> AuraImportFamily.IDEOGRAM4
        n.contains("h3") && n.contains("image") -> AuraImportFamily.H3_IMAGE
        n.contains("moss") -> AuraImportFamily.MOSS
        n.contains("krea2") || n.contains("krea_2") -> AuraImportFamily.KREA2
        n.contains("anima") -> AuraImportFamily.ANIMA
        n.contains("flux3") || n.contains("klein3") -> AuraImportFamily.KLEIN_3
        n.contains("klein") && Regex("9b").containsMatchIn(n) -> AuraImportFamily.KLEIN_9B
        n.contains("klein") -> AuraImportFamily.KLEIN_4B
        n.contains("zit") || n.contains("z_image") || n.contains("z-image") -> AuraImportFamily.ZIT
        n.contains("flux1") || n.contains("flux-1") -> AuraImportFamily.FLUX_1
        else -> null
    }
}

/** Mr. J's DiT models as last seen, for the Mr. J tab when Hugging Face cannot be reached. */
internal fun mrjStaticDit(): List<NpuCatalogEntry> = COMMUNITY_DIT_FILES.mapNotNull { (file, bytes) ->
    val family = ditFileFamily(file) ?: return@mapNotNull null
    NpuCatalogEntry(
        name = file.removeSuffix(".gguf").removeSuffix("-Q4_0").replace('*', 'x'),
        kind = NpuCatalogKind.DIT,
        url = COMMUNITY_DIT_REPO + java.net.URLEncoder.encode(file, "UTF-8").replace("+", "%20").replace("*", "%2A"),
        bytes = bytes,
        ditFileName = file.replace('*', 'x'),
        family = family,
    )
}.sortedWith(compareBy({ it.family?.ordinal }, { it.name.lowercase() }))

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
    cpu("QteaMix", "QteaMix.zip", 1191096924L),
    ) + DIT_CATALOG
}

/**
 * The LoRA a model is made for, applied at 1.0 on every run: the one a catalog download put
 * in [OWN_LORA_DIR], or, for a linked Nightmare MOSS folder, the LoRA Nightmare keeps beside
 * the model (`lora_latest.safetensors` for SFT 8-step, `dmd8.safetensors` for 4-step and
 * Base). Turbo has its LoRA merged in and brings none.
 */
internal fun ownLoraFile(modelDir: File): File? {
    File(modelDir, OWN_LORA_DIR).listFiles().orEmpty()
        .firstOrNull { it.isFile && it.length() > 0L && it.name.endsWith(".safetensors", ignoreCase = true) }
        ?.let { return it }
    val linked = File(modelDir, ".linkdir").takeIf { it.isFile }?.readText()?.trim()?.let(::File) ?: return null
    if (!linked.isDirectory) return null
    val names = when (linkedFolderFamily(linked)) {
        AuraImportFamily.MOSS -> if (linked.name.contains("turbo", ignoreCase = true)) emptyList()
            else listOf("lora_latest.safetensors", "dmd8.safetensors")
        // Nightmare's Ideogram 4 folder keeps ostris' TurboTime LoRA under this name.
        AuraImportFamily.IDEOGRAM4 -> listOf("turbotime.safetensors", "ideogram_4_turbotime_v1.safetensors")
        else -> emptyList()
    }
    return names.map { File(linked, it) }.firstOrNull { it.isFile && it.length() > 0L }
}

/** Downloads a DiT catalog model into a staging folder and moves it into place once whole. */
private suspend fun AuraController.installDitCatalogFiles(entry: NpuCatalogEntry): File {
    val root = File(app.filesDir, "sd_models").apply { mkdirs() }
    val target = File(root, entry.folderName)
    val staging = File(app.filesDir, "dit-catalog-partial/${entry.folderName}").apply { mkdirs() }
    val downloading = app.getString(R.string.aura_catalog_downloading, entry.name)
    val total = entry.totalBytes.toFloat()
    operation(downloading, 0f)
    val dit = File(staging, entry.ditFileName)
    if (dit.length() != entry.bytes) {
        downloadFile(context = app, url = entry.url, target = dit, expectedSize = entry.bytes, headers = downloadAuthHeaders(app, entry.url)) { read, _ ->
            operation(downloading, read / total)
        }
    }
    entry.ownLora?.let { lora ->
        val file = File(staging, "$OWN_LORA_DIR/${lora.name}")
        if (file.length() != lora.size) {
            downloadFile(context = app, url = lora.url, target = file, expectedSize = lora.size, headers = downloadAuthHeaders(app, lora.url)) { read, _ ->
                operation(downloading, (entry.bytes + read) / total)
            }
        }
    }
    var done = entry.bytes + (entry.ownLora?.size ?: 0L)
    for (extra in entry.extras) {
        val file = File(staging, extra.name)
        if (file.length() != extra.size) {
            val before = done
            downloadFile(context = app, url = extra.url, target = file, expectedSize = extra.size, headers = downloadAuthHeaders(app, extra.url)) { read, _ ->
                operation(downloading, (before + read) / total)
            }
        }
        done += extra.size
    }
    if (entry.unredactedEncoder) {
        val before = done
        com.mrj.fancyai.ui.video.LocalVideoModels.downloadUnredacted(app) { fraction ->
            operation(downloading, (before + fraction * com.mrj.fancyai.ui.video.LocalVideoModels.UNREDACTED_BYTES) / total)
        }
    }
    entry.family?.marker?.let { File(staging, it).createNewFile() }
    entry.defaultSteps?.let { steps ->
        File(staging, "config.json").writeText("{\"default_steps\": $steps, \"default_cfg\": 1}")
    }
    if (target.exists()) target.deleteRecursively()
    if (!staging.renameTo(target)) {
        staging.copyRecursively(target, overwrite = true)
        staging.deleteRecursively()
    }
    return target
}

internal fun AuraController.installNpuCatalogModel(entry: NpuCatalogEntry) {
    if (state.operation != null || state.generating) return
    state = state.copy(error = null)
    importJob = scope.launch {
        val zip = File(app.cacheDir, "npu-catalog/${entry.folderName}.zip")
        val installed = try {
            withContext(Dispatchers.IO) {
                if (entry.kind == NpuCatalogKind.DIT) return@withContext installDitCatalogFiles(entry)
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
