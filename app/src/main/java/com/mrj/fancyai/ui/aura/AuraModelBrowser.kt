package com.mrj.fancyai.ui.aura

import android.content.Context
import android.util.Log
import com.mrj.fancyai.R
import com.mrj.fancyai.sd.SdModel
import com.mrj.fancyai.ui.shell.APP_PREFERENCES
import com.mrj.fancyai.ui.shell.KEY_HF_MIRROR
import com.mrj.fancyai.util.AppLog
import com.mrj.fancyai.util.PrivateHttp
import com.mrj.fancyai.util.downloadFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URLEncoder

// In-app model and LoRA downloads from CivitAI and Hugging Face. Keys live in Settings →
// General and are only ever sent to their own site: OkHttp drops the Authorization header
// when a download redirects to a storage host.

internal const val KEY_HF_TOKEN = "download.hf_token"
internal const val KEY_CIVITAI_KEY = "download.civitai_key"
private const val BROWSER_TAG = "ModelBrowser"
private const val CIVITAI = "https://civitai.com"
/** CivitAI's adult site: the same API and ids, and the host its mature downloads are served from. */
private const val CIVITAI_RED = "https://civitai.red"
internal const val KEY_CIVITAI_MATURE = "download.civitai_mature"

/** The CivitAI host the browser uses: civitai.red unless the user turned mature content off. */
internal fun civitaiHost(context: Context): String =
    if (context.getSharedPreferences(APP_PREFERENCES, Context.MODE_PRIVATE).getBoolean(KEY_CIVITAI_MATURE, true)) CIVITAI_RED else CIVITAI
private const val HF = "https://huggingface.co"

/** The Authorization header for [url]'s own site, when the user saved a key for it. */
internal fun downloadAuthHeaders(context: Context, url: String): Map<String, String> {
    val host = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: return emptyMap()
    val prefs = context.getSharedPreferences(APP_PREFERENCES, Context.MODE_PRIVATE)
    val key = when (host) {
        "civitai.com", "www.civitai.com", "civitai.red", "www.civitai.red" -> prefs.getString(KEY_CIVITAI_KEY, "")
        // With the mirror on, the download goes to hf-mirror.com: never hand it the token.
        "huggingface.co" -> if (prefs.getBoolean(KEY_HF_MIRROR, false)) "" else prefs.getString(KEY_HF_TOKEN, "")
        else -> ""
    }.orEmpty().trim()
    return if (key.isEmpty()) emptyMap() else mapOf("Authorization" to "Bearer $key")
}

internal enum class BrowseSource { CIVITAI, HUGGINGFACE }
internal enum class BrowseKind { CHECKPOINT, LORA }

internal data class BrowseFile(
    val name: String,
    val url: String,
    val bytes: Long,
    val label: String,
    val baseModel: String,
)

internal data class BrowseHit(
    val source: BrowseSource,
    val id: String,
    val name: String,
    val creator: String,
    val baseModel: String,
    val thumb: String?,
    val files: List<BrowseFile>?,
    val kind: BrowseKind? = null,
)

internal data class BrowsePage(val hits: List<BrowseHit>, val next: String?)

internal class BrowseException(message: String) : IOException(message)

/** Blocking calls: run them on Dispatchers.IO. */
internal object ModelBrowserApi {

    fun search(context: Context, source: BrowseSource, kind: BrowseKind, query: String, next: String?): BrowsePage =
        when (source) {
            BrowseSource.CIVITAI -> civitaiSearch(context, kind, query, next)
            BrowseSource.HUGGINGFACE -> hfSearch(context, kind, query)
        }

    /** The downloadable files of [hit] (CivitAI hits carry theirs; a Hugging Face repo is listed). */
    fun files(context: Context, hit: BrowseHit): List<BrowseFile> =
        hit.files ?: hfFiles(context, hit.id, hit.baseModel)

    /** A pasted CivitAI model link, Hugging Face repo or file link, or `owner/repo`. */
    fun fromLink(context: Context, text: String): BrowseHit? {
        val link = text.trim()
        Regex("civitai\\.(?:com|red)/models/(\\d+)").find(link)?.let { match ->
            val version = Regex("modelVersionId=(\\d+)").find(link)?.groupValues?.get(1)
            val host = if (link.contains("civitai.red")) CIVITAI_RED else civitaiHost(context)
            val model = JSONObject(get(context, "$host/api/v1/models/${match.groupValues[1]}"))
            val hit = parseCivitaiModel(model, host) ?: return null
            if (version == null) return hit
            val versionName = model.optJSONArray("modelVersions")?.let { versions ->
                (0 until versions.length()).map { versions.getJSONObject(it) }
                    .firstOrNull { it.optLong("id").toString() == version }?.optString("name")
            }
            return hit.copy(files = hit.files?.filter { versionName == null || it.label.startsWith(versionName) })
        }
        Regex("huggingface\\.co/([^/\\s]+/[^/?#\\s]+)(?:/(?:resolve|blob)/[^/]+/([^?#\\s]+))?").find(link)?.let { match ->
            val repo = match.groupValues[1]
            val path = match.groupValues[2].takeIf(String::isNotBlank)?.let { java.net.URLDecoder.decode(it, "UTF-8") }
            val files = hfFiles(context, repo, "")
            return BrowseHit(
                BrowseSource.HUGGINGFACE, repo, repo.substringAfter('/'), repo.substringBefore('/'), "", null,
                if (path != null) files.filter { it.name == path } else files,
            )
        }
        if (Regex("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$").matches(link)) {
            return BrowseHit(BrowseSource.HUGGINGFACE, link, link.substringAfter('/'), link.substringBefore('/'), "", null, hfFiles(context, link, ""))
        }
        return null
    }

    private fun civitaiSearch(context: Context, kind: BrowseKind, query: String, next: String?): BrowsePage {
        val host = civitaiHost(context)
        val url = next ?: buildString {
            append("$host/api/v1/models?limit=20&nsfw=true&types=")
            append(if (kind == BrowseKind.LORA) "LORA" else "Checkpoint")
            if (query.isNotBlank()) append("&query=").append(enc(query.trim()))
            else append("&sort=").append(enc("Most Downloaded")).append("&period=Month")
        }
        val json = JSONObject(get(context, url))
        val items = json.optJSONArray("items") ?: JSONArray()
        val hits = (0 until items.length()).mapNotNull { parseCivitaiModel(items.getJSONObject(it), host) }
        return BrowsePage(hits, json.optJSONObject("metadata")?.optString("nextPage")?.takeIf(String::isNotBlank))
    }

    private fun parseCivitaiModel(m: JSONObject, host: String): BrowseHit? {
        val versions = m.optJSONArray("modelVersions") ?: return null
        val files = mutableListOf<BrowseFile>()
        var thumb: String? = null
        var base = ""
        for (i in 0 until versions.length()) {
            val v = versions.getJSONObject(i)
            val vBase = v.optString("baseModel")
            if (base.isEmpty()) base = vBase
            if (thumb == null) thumb = civitaiThumb(v)
            val vFiles = v.optJSONArray("files") ?: continue
            for (j in 0 until vFiles.length()) {
                val f = vFiles.getJSONObject(j)
                val name = f.optString("name")
                if (!isWeightName(name)) continue
                val meta = f.optJSONObject("metadata")
                val detail = listOfNotNull(
                    meta?.optString("fp")?.takeIf(String::isNotBlank),
                    meta?.optString("size")?.takeIf(String::isNotBlank),
                ).joinToString(" ")
                files += BrowseFile(
                    name = name,
                    // The API answers with the host it was asked on; keep downloads on the chosen site.
                    url = f.optString("downloadUrl").ifBlank { "$host/api/download/models/${v.optLong("id")}" }
                        .replace(CIVITAI, host).replace(CIVITAI_RED, host),
                    bytes = (f.optDouble("sizeKB", 0.0) * 1024).toLong(),
                    label = listOf(v.optString("name"), detail).filter(String::isNotBlank).joinToString(" · "),
                    baseModel = vBase,
                )
            }
        }
        if (files.isEmpty()) return null
        return BrowseHit(
            source = BrowseSource.CIVITAI,
            id = m.optLong("id").toString(),
            name = m.optString("name"),
            creator = m.optJSONObject("creator")?.optString("username").orEmpty(),
            baseModel = base,
            thumb = thumb,
            files = files,
            kind = if (m.optString("type").equals("LORA", true) || m.optString("type").equals("LoCon", true)) BrowseKind.LORA else BrowseKind.CHECKPOINT,
        )
    }

    private fun civitaiThumb(v: JSONObject): String? {
        val images = v.optJSONArray("images") ?: return null
        for (i in 0 until images.length()) {
            val image = images.getJSONObject(i)
            val url = image.optString("url")
            if (url.isBlank() || image.optString("type", "image") != "image") continue
            return url.replace("/original=true/", "/width=200/")
        }
        return null
    }

    private fun hfSearch(context: Context, kind: BrowseKind, query: String): BrowsePage {
        val url = buildString {
            append("$HF/api/models?limit=50&sort=downloads&direction=-1")
            if (query.isNotBlank()) append("&search=").append(enc(query.trim()))
            if (kind == BrowseKind.LORA) append("&filter=lora")
        }
        val arr = JSONArray(get(context, url))
        val hits = (0 until arr.length()).map { arr.getJSONObject(it) }.map { m ->
            val repo = m.optString("id")
            val tags = m.optJSONArray("tags")
            val base = tags?.let { t ->
                (0 until t.length()).map { t.optString(it) }.firstOrNull { it.startsWith("base_model:") && !it.contains(":finetune:") && !it.contains(":adapter:") && !it.contains(":quantized:") }
                    ?.removePrefix("base_model:")
            }.orEmpty()
            BrowseHit(BrowseSource.HUGGINGFACE, repo, repo.substringAfter('/'), repo.substringBefore('/'), base, null, null, kind)
        }
        return BrowsePage(hits, null)
    }

    private fun hfFiles(context: Context, repo: String, base: String): List<BrowseFile> {
        val arr = JSONArray(get(context, "$HF/api/models/$repo/tree/main?recursive=true"))
        return (0 until arr.length()).map { arr.getJSONObject(it) }
            .filter { it.optString("type") == "file" && isWeightName(it.optString("path")) }
            .map { f ->
                val path = f.optString("path")
                val size = f.optJSONObject("lfs")?.optLong("size")?.takeIf { it > 0L } ?: f.optLong("size")
                BrowseFile(
                    name = path,
                    url = "$HF/$repo/resolve/main/" + path.split('/').joinToString("/") { enc(it).replace("+", "%20") },
                    bytes = size,
                    label = path.substringBeforeLast('/', ""),
                    baseModel = base,
                )
            }
            .sortedBy { it.name.lowercase() }
    }

    private fun isWeightName(name: String) =
        name.endsWith(".safetensors", true) || name.endsWith(".gguf", true)

    private fun get(context: Context, url: String): String {
        val request = Request.Builder().url(url).header("Accept", "application/json")
            .apply { downloadAuthHeaders(context, url).forEach { (k, v) -> header(k, v) } }
            .build()
        PrivateHttp.apiClient.newCall(request).execute().use { response ->
            val body = response.body.string()
            if (!response.isSuccessful) {
                throw BrowseException(
                    when (response.code) {
                        401, 403 -> "Sign-in needed (HTTP ${response.code}): add your key in Settings → General"
                        404 -> "Not found"
                        451 -> "Blocked in your region (HTTP 451): paste a model link instead"
                        else -> "HTTP ${response.code}"
                    },
                )
            }
            return body
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
}

/** The model family a CivitAI base model, Hugging Face base or file name points to. */
internal fun guessImportFamily(baseModel: String, fileName: String): AuraImportFamily? {
    val b = baseModel.lowercase()
    return when {
        b.contains("ideogram") -> AuraImportFamily.IDEOGRAM4
        b.contains("h3") && b.contains("image") -> AuraImportFamily.H3_IMAGE
        b.contains("moss") -> AuraImportFamily.MOSS
        b.contains("krea") -> AuraImportFamily.KREA2
        b.contains("anima") -> AuraImportFamily.ANIMA
        b.contains("flux.3") || b.contains("flux3") || b.contains("klein 3") -> AuraImportFamily.KLEIN_3
        b.contains("klein") && b.contains("9b") -> AuraImportFamily.KLEIN_9B
        b.contains("klein") -> AuraImportFamily.KLEIN_4B
        b.contains("z image") || b.contains("zimage") || b.contains("z-image") -> AuraImportFamily.ZIT
        b.contains("qwen") -> AuraImportFamily.QWEN_21
        b.contains("flux.1") || b.contains("flux1") || b.contains("chroma") -> AuraImportFamily.FLUX_1
        b.contains("sdxl") || b.contains("pony") || b.contains("illustrious") || b.contains("noobai") -> AuraImportFamily.SDXL
        b.contains("sd 1.5") || b.contains("sd1.5") || b.contains("stable-diffusion-v1-5") -> AuraImportFamily.SD15
        else -> ditFileFamily(fileName)
    }
}

/** The LoRA folder a model family's LoRAs live in. */
internal fun AuraImportFamily.loraFamily(): AuraLoraFamily? = when (this) {
    AuraImportFamily.MOSS -> AuraLoraFamily.MOSS
    AuraImportFamily.KREA2 -> AuraLoraFamily.KREA2
    AuraImportFamily.IDEOGRAM4 -> AuraLoraFamily.IDEOGRAM4
    AuraImportFamily.H3_IMAGE -> AuraLoraFamily.H3_IMAGE
    AuraImportFamily.ANIMA -> AuraLoraFamily.ANIMA
    AuraImportFamily.ZIT -> AuraLoraFamily.Z_IMAGE
    AuraImportFamily.SDXL -> AuraLoraFamily.SDXL
    AuraImportFamily.SD15 -> AuraLoraFamily.SD15
    AuraImportFamily.FLUX_1, AuraImportFamily.KLEIN_4B, AuraImportFamily.KLEIN_9B, AuraImportFamily.KLEIN_3 -> AuraLoraFamily.FLUX
    else -> null
}

/** Families a downloaded checkpoint can be set up as (the DiT engine runs each). */
internal val BROWSE_CHECKPOINT_FAMILIES = listOf(
    AuraImportFamily.MOSS, AuraImportFamily.IDEOGRAM4, AuraImportFamily.KREA2, AuraImportFamily.KLEIN_4B, AuraImportFamily.KLEIN_9B,
    AuraImportFamily.KLEIN_3, AuraImportFamily.ZIT, AuraImportFamily.QWEN_21, AuraImportFamily.FLUX_1,
    AuraImportFamily.ANIMA, AuraImportFamily.SDXL, AuraImportFamily.SD15,
)

/** Downloads a checkpoint into its own model folder, set up as [family]. */
internal fun AuraController.downloadBrowsedCheckpoint(hit: BrowseHit, file: BrowseFile, family: AuraImportFamily) {
    val fileName = file.name.substringAfterLast('/')
    val ext = fileName.substringAfterLast('.', "safetensors")
    installNpuCatalogModel(
        NpuCatalogEntry(
            name = "${hit.name} ${fileName.substringBeforeLast('.')}".take(80),
            kind = NpuCatalogKind.DIT,
            url = file.url,
            bytes = file.bytes,
            ditFileName = SdModel.sanitize(fileName) + "." + ext,
            family = family,
        ),
    )
}

/** Downloads a LoRA into [family]'s LoRA folder. */
internal fun AuraController.downloadBrowsedLora(file: BrowseFile, family: AuraLoraFamily) {
    if (state.operation != null || state.generating) return
    state = state.copy(error = null)
    importJob = scope.launch {
        val name = SdModel.sanitize(file.name.substringAfterLast('/')) + ".safetensors"
        val ok = try {
            withContext(Dispatchers.IO) {
                val target = File(lorasDirectory(app, family), name)
                val downloading = app.getString(R.string.aura_catalog_downloading, name)
                operation(downloading, 0f)
                downloadFile(
                    context = app,
                    url = file.url,
                    target = target,
                    expectedSize = file.bytes,
                    headers = downloadAuthHeaders(app, file.url),
                ) { read, total ->
                    val size = if (total > 0L) total else file.bytes
                    operation(downloading, if (size > 0L) read.toFloat() / size else null)
                }
            }
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            AppLog.write(Log.ERROR, BROWSER_TAG, "LoRA download failed: ${file.name}", failure)
            false
        } finally {
            operation(null)
        }
        if (ok) refresh() else state = state.copy(error = app.getString(R.string.aura_catalog_failed, name))
    }
}
