package com.mrj.fancyai.ui.aura

import android.content.Context
import com.mrj.fancyai.util.PrivateHttp
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Mr. J's models (Fancy AI's author, huggingface.co/Mr-J-369), read live from his account so a
 * model he uploads shows up without an app update: the Q4_0 DiT models of dit-Q4_0-Qualcomm,
 * his QNN SD 1.5 / SDXL zips (the build for this phone's chip) and his MNN SDXL zips. The list
 * is kept in a file until Refresh; without a network it falls back to the DiT list as last seen.
 */
internal object MrjCatalog {
    private const val AUTHOR = "Mr-J-369"
    private const val HF = "https://huggingface.co"
    private const val CACHE = "mrj_catalog.json"
    /** Fancy ships QAIRT 2.50: a context binary built with a newer QNN may not load. */
    private val NEWER_QNN = Regex("qnn2\\.(5[1-9]|[6-9]\\d)", RegexOption.IGNORE_CASE)

    /** Blocking: run on Dispatchers.IO. */
    fun load(context: Context, refresh: Boolean): List<NpuCatalogEntry> {
        val cache = File(context.filesDir, CACHE)
        if (!refresh) {
            runCatching { parseCache(cache.readText()) }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        val fresh = runCatching { fetch() }.getOrNull()
        if (fresh.isNullOrEmpty()) {
            return runCatching { parseCache(cache.readText()) }.getOrNull()?.takeIf { it.isNotEmpty() } ?: mrjStaticDit()
        }
        runCatching { cache.writeText(toCache(fresh)) }
        return fresh
    }

    private fun fetch(): List<NpuCatalogEntry> {
        val repos = JSONArray(get("$HF/api/models?author=$AUTHOR&limit=200"))
        val out = mutableListOf<NpuCatalogEntry>()
        for (i in 0 until repos.length()) {
            val repo = repos.getJSONObject(i).optString("id")
            val name = repo.substringAfter('/')
            if (name.contains("upscale", true) || name.contains("llm", true) || name.contains("gemma", true) ||
                name.contains("kleidi", true) || name.equals("Fancy-AI", true) || name.contains("Apple", true)
            ) continue
            val tree = runCatching { JSONArray(get("$HF/api/models/$repo/tree/main?recursive=true")) }.getOrNull() ?: continue
            val files = (0 until tree.length()).map { tree.getJSONObject(it) }
                .filter { it.optString("type") == "file" }
                .map { it.optString("path") to (it.optJSONObject("lfs")?.optLong("size")?.takeIf { s -> s > 0L } ?: it.optLong("size")) }
            out += entriesOf(repo, files)
        }
        return out.sortedWith(compareBy({ it.kind.ordinal }, { it.family?.ordinal ?: 0 }, { it.name.lowercase() }))
    }

    private fun entriesOf(repo: String, files: List<Pair<String, Long>>): List<NpuCatalogEntry> {
        val base = "$HF/$repo/resolve/main/"
        fun url(path: String) = base + path.split('/').joinToString("/") { java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
        val ggufs = files.filter { it.first.endsWith(".gguf", true) }.mapNotNull { (path, size) ->
            val family = ditFileFamily(path) ?: return@mapNotNull null
            NpuCatalogEntry(
                name = path.substringAfterLast('/').removeSuffix(".gguf").removeSuffix("-Q4_0").replace('*', 'x'),
                kind = NpuCatalogKind.DIT,
                url = url(path),
                bytes = size,
                ditFileName = path.substringAfterLast('/').replace('*', 'x'),
                family = family,
            )
        }
        val zips = files.filter { it.first.endsWith(".zip", true) }
        val qnn = zips.filter { it.first.contains("qnn", true) }
        val mnn = zips.filter { it.first.contains("mnn", true) }
        val sdxl = qnn.filter { Regex("8s?gen3", RegexOption.IGNORE_CASE).containsMatchIn(it.first) }.map { (path, size) ->
            NpuCatalogEntry(
                name = stem(path),
                kind = NpuCatalogKind.SDXL,
                url = url(path),
                bytes = size,
                note = if (NEWER_QNN.containsMatchIn(path)) "Built with QNN 2.51; Fancy runs QNN 2.50, so it may not load" else null,
            )
        }
        // SD 1.5 zips come in chip tiers: one model, this phone's build.
        val sd15 = qnn.filterNot { it in sdxlPaths(qnn) }
            .groupBy { stem(it.first).lowercase() }
            .mapNotNull { (_, tiers) ->
                val pick = tiers.firstOrNull { it.first.contains("_${npuSd15Variant}.", true) } ?: return@mapNotNull null
                NpuCatalogEntry(name = stem(pick.first), kind = NpuCatalogKind.SD15, url = url(pick.first), bytes = pick.second)
            }
        val cpu = mnn.map { (path, size) ->
            // A bare stem such as `v6` reads better with its repo's name.
            val name = stem(path).let { if (it.length < 5) "${repo.substringAfter('/')} $it" else it }
            NpuCatalogEntry(name = name, kind = NpuCatalogKind.CPU, url = url(path), bytes = size)
        }
        return ggufs + sdxl + sd15 + cpu
    }

    private fun sdxlPaths(qnn: List<Pair<String, Long>>) =
        qnn.filter { Regex("8s?gen3", RegexOption.IGNORE_CASE).containsMatchIn(it.first) }.toSet()

    /** `animagine-xl-3.1_qnn2.51_8sgen3.zip` → `animagine-xl-3.1`. */
    private fun stem(path: String): String =
        path.substringAfterLast('/').substringBeforeLast('.')
            .replace(Regex("[-_]?(qnn2\\.\\d+|mnn).*$", RegexOption.IGNORE_CASE), "")
            .replace('_', ' ').trim().ifBlank { path.substringAfterLast('/') }

    private fun get(url: String): String =
        PrivateHttp.apiClient.newCall(Request.Builder().url(url).header("Accept", "application/json").build()).execute().use { response ->
            if (!response.isSuccessful) error("HTTP ${response.code}")
            response.body.string()
        }

    private fun toCache(entries: List<NpuCatalogEntry>): String = JSONArray().apply {
        entries.forEach { e ->
            put(
                JSONObject()
                    .put("name", e.name).put("kind", e.kind.name).put("url", e.url).put("bytes", e.bytes)
                    .put("file", e.ditFileName).put("family", e.family?.name ?: "").put("note", e.note ?: ""),
            )
        }
    }.toString()

    private fun parseCache(text: String): List<NpuCatalogEntry> {
        val arr = JSONArray(text)
        return (0 until arr.length()).map { arr.getJSONObject(it) }.map { o ->
            NpuCatalogEntry(
                name = o.getString("name"),
                kind = NpuCatalogKind.valueOf(o.getString("kind")),
                url = o.getString("url"),
                bytes = o.optLong("bytes"),
                ditFileName = o.optString("file"),
                family = o.optString("family").takeIf(String::isNotBlank)?.let { AuraImportFamily.valueOf(it) },
                note = o.optString("note").takeIf(String::isNotBlank),
            )
        }
    }
}
