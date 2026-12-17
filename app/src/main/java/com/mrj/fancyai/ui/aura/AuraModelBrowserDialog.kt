package com.mrj.fancyai.ui.aura

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.text.format.Formatter
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mrj.fancyai.R
import com.mrj.fancyai.ui.kit.AppDialog
import com.mrj.fancyai.ui.shell.APP_PREFERENCES
import com.mrj.fancyai.ui.theme.Danger
import com.mrj.fancyai.util.PrivateHttp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request

private val thumbCache = LruCache<String, Bitmap>(60)

@Composable
private fun Thumb(url: String?) {
    val bitmap by produceState<Bitmap?>(initialValue = url?.let { thumbCache.get(it) }, url) {
        if (url == null || value != null) return@produceState
        value = withContext(Dispatchers.IO) {
            runCatching {
                PrivateHttp.apiClient.newCall(Request.Builder().url(url).build()).execute().use { response ->
                    if (!response.isSuccessful) return@use null
                    val bytes = response.body.bytes()
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    var sample = 1
                    while (bounds.outWidth / (sample * 2) >= 160) sample *= 2
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
                }
            }.getOrNull()?.also { thumbCache.put(url, it) }
        }
    }
    Box(
        Modifier.size(56.dp).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant),
    ) {
        bitmap?.let {
            Image(it.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.size(56.dp))
        }
    }
}

private fun hasKey(context: Context, key: String) =
    context.getSharedPreferences(APP_PREFERENCES, Context.MODE_PRIVATE).getString(key, "").orEmpty().isNotBlank()

/** Search CivitAI or Hugging Face, or paste a link, and download a checkpoint or LoRA in the app. */
@Composable
internal fun AuraController.ModelBrowserDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val ui = rememberCoroutineScope()
    var source by remember { mutableStateOf(BrowseSource.CIVITAI) }
    var kind by remember { mutableStateOf(BrowseKind.CHECKPOINT) }
    var query by remember { mutableStateOf("") }
    val hits = remember { mutableStateListOf<BrowseHit>() }
    var next by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var opened by remember { mutableStateOf<BrowseHit?>(null) }
    var files by remember { mutableStateOf<List<BrowseFile>>(emptyList()) }
    var picked by remember { mutableStateOf<BrowseFile?>(null) }
    var family by remember { mutableStateOf<AuraImportFamily?>(null) }
    var mature by remember {
        mutableStateOf(context.getSharedPreferences(APP_PREFERENCES, Context.MODE_PRIVATE).getBoolean(KEY_CIVITAI_MATURE, true))
    }

    fun run(append: Boolean) {
        if (loading) return
        loading = true
        error = null
        ui.launch {
            try {
                val text = query.trim()
                val linked = if (!append && (text.contains("civitai.") || text.contains("huggingface.co") ||
                        Regex("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$").matches(text))
                ) {
                    withContext(Dispatchers.IO) { ModelBrowserApi.fromLink(context, text) }
                } else null
                if (linked != null) {
                    hits.clear()
                    next = null
                    opened = linked
                    files = linked.files.orEmpty()
                    picked = null
                } else {
                    val page = withContext(Dispatchers.IO) {
                        ModelBrowserApi.search(context, source, kind, text, if (append) next else null)
                    }
                    if (!append) hits.clear()
                    hits += page.hits.filter { hit -> hits.none { it.source == hit.source && it.id == hit.id } }
                    next = page.next
                }
            } catch (failure: Exception) {
                error = failure.message ?: failure.javaClass.simpleName
            } finally {
                loading = false
            }
        }
    }

    fun open(hit: BrowseHit) {
        opened = hit
        picked = null
        files = hit.files.orEmpty()
        if (hit.files == null) {
            loading = true
            error = null
            ui.launch {
                try {
                    files = withContext(Dispatchers.IO) { ModelBrowserApi.files(context, hit) }
                } catch (failure: Exception) {
                    error = failure.message ?: failure.javaClass.simpleName
                } finally {
                    loading = false
                }
            }
        }
    }

    val busy = state.operation != null || state.generating
    AppDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = { if (opened != null) { opened = null; picked = null } else onDismiss() }) {
                Text(stringResource(if (opened != null) R.string.browse_back else R.string.action_done))
            }
        },
        title = { Text(stringResource(R.string.browse_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val hit = opened
                if (hit == null) {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(source == BrowseSource.CIVITAI, { source = BrowseSource.CIVITAI; hits.clear(); next = null }, { Text("CivitAI") })
                        FilterChip(source == BrowseSource.HUGGINGFACE, { source = BrowseSource.HUGGINGFACE; hits.clear(); next = null }, { Text("Hugging Face") })
                        FilterChip(kind == BrowseKind.CHECKPOINT, { kind = BrowseKind.CHECKPOINT; hits.clear(); next = null }, { Text(stringResource(R.string.browse_checkpoints)) })
                        FilterChip(kind == BrowseKind.LORA, { kind = BrowseKind.LORA; hits.clear(); next = null }, { Text(stringResource(R.string.browse_loras)) })
                        if (source == BrowseSource.CIVITAI) {
                            FilterChip(mature, {
                                mature = !mature
                                context.getSharedPreferences(APP_PREFERENCES, Context.MODE_PRIVATE).edit().putBoolean(KEY_CIVITAI_MATURE, mature).apply()
                                hits.clear()
                                next = null
                            }, { Text(stringResource(R.string.browse_mature)) })
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = query,
                            onValueChange = { query = it },
                            singleLine = true,
                            placeholder = { Text(stringResource(R.string.browse_query_hint)) },
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = { run(false) }),
                            modifier = Modifier.weight(1f),
                        )
                        Button(onClick = { run(false) }, enabled = !loading) { Text(stringResource(R.string.browse_search)) }
                    }
                    val keyMissing = when (source) {
                        BrowseSource.CIVITAI -> !hasKey(context, KEY_CIVITAI_KEY)
                        BrowseSource.HUGGINGFACE -> !hasKey(context, KEY_HF_TOKEN)
                    }
                    if (keyMissing) {
                        Text(
                            stringResource(if (source == BrowseSource.CIVITAI) R.string.browse_civitai_key_note else R.string.browse_hf_token_note),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Danger) }
                if (loading) CircularProgressIndicator(Modifier.size(24.dp).align(Alignment.CenterHorizontally))
                if (hit == null) {
                    LazyColumn(Modifier.heightIn(max = 380.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(hits, key = { "${it.source}:${it.id}" }) { item ->
                            Row(
                                Modifier.fillMaxWidth().clickable { open(item) }.padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                if (item.source == BrowseSource.CIVITAI) Thumb(item.thumb)
                                Column(Modifier.weight(1f)) {
                                    Text(item.name, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        listOf(item.creator, item.baseModel).filter(String::isNotBlank).joinToString(" · "),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                        if (next != null) {
                            item {
                                TextButton(onClick = { run(true) }, enabled = !loading, modifier = Modifier.fillMaxWidth()) {
                                    Text(stringResource(R.string.browse_more))
                                }
                            }
                        }
                    }
                } else {
                    val asLora = (hit.kind ?: kind) == BrowseKind.LORA
                    Text(hit.name, style = MaterialTheme.typography.titleSmall)
                    val chosen = picked
                    if (chosen == null) {
                        val shown = if (asLora) files.filter { it.name.endsWith(".safetensors", true) } else files
                        if (!loading && shown.isEmpty()) {
                            Text(stringResource(R.string.browse_no_files), style = MaterialTheme.typography.bodySmall)
                        }
                        LazyColumn(Modifier.heightIn(max = 380.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            items(shown, key = { it.url + it.name }) { file ->
                                Row(
                                    Modifier.fillMaxWidth().clickable {
                                        picked = file
                                        family = guessImportFamily(file.baseModel.ifBlank { hit.baseModel }, file.name.substringAfterLast('/'))
                                    }.padding(vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(file.name.substringAfterLast('/'), style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                        Text(
                                            listOf(file.label, file.baseModel, if (file.bytes > 0L) Formatter.formatShortFileSize(context, file.bytes) else "")
                                                .filter(String::isNotBlank).joinToString(" · "),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    } else {
                        Text(chosen.name.substringAfterLast('/'), style = MaterialTheme.typography.bodyMedium)
                        Text(stringResource(if (asLora) R.string.browse_pick_lora_family else R.string.browse_pick_family), style = MaterialTheme.typography.bodySmall)
                        val options = if (asLora) {
                            AuraLoraFamily.entries.map { it.label to (BROWSE_CHECKPOINT_FAMILIES.firstOrNull { f -> f.loraFamily() == it } ?: AuraImportFamily.SDXL) }
                        } else {
                            BROWSE_CHECKPOINT_FAMILIES.map { stringResource(it.labelRes()) to it }
                        }
                        val chosenLora = family?.loraFamily()
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            options.forEach { (label, value) ->
                                val selected = if (asLora) chosenLora != null && value.loraFamily() == chosenLora else family == value
                                FilterChip(selected, { family = value }, { Text(label) })
                            }
                        }
                        Button(
                            onClick = {
                                val target = family ?: return@Button
                                if (asLora) {
                                    target.loraFamily()?.let { downloadBrowsedLora(chosen, it) }
                                } else {
                                    downloadBrowsedCheckpoint(hit, chosen, target)
                                }
                                onDismiss()
                            },
                            enabled = !busy && family != null && (!asLora || family?.loraFamily() != null),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                stringResource(
                                    R.string.browse_download,
                                    if (chosen.bytes > 0L) Formatter.formatShortFileSize(context, chosen.bytes) else "",
                                ).trim(),
                            )
                        }
                        if (!asLora) {
                            Text(stringResource(R.string.browse_components_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        },
    )
}
