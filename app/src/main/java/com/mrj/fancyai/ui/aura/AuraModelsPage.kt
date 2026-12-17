package com.mrj.fancyai.ui.aura

import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.FilterChip
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.mrj.fancyai.ui.kit.AppDialog
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.mrj.fancyai.R
import com.mrj.fancyai.ui.settings.ExternalModelPicker
import com.mrj.fancyai.ui.theme.AccentSoft
import com.mrj.fancyai.ui.theme.Danger
import java.io.File
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.foundation.layout.size

@Composable
internal fun AuraController.ModelsPage(
    onRemove: (AuraModel) -> Unit,
    onExport: (AuraModel) -> Unit,
    onGetModels: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        InstalledModelsSection(
            onRemove = onRemove,
            onExport = onExport,
            onGetModels = onGetModels,
        )
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun AuraController.InstalledModelsSection(
    onRemove: (AuraModel) -> Unit,
    onExport: (AuraModel) -> Unit,
    onGetModels: () -> Unit,
) {
    AuraSection(stringResource(R.string.section_installed_models)) {
        if (state.models.isEmpty()) {
            Text(
                stringResource(R.string.aura_no_model),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(
                onClick = onGetModels,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.aura_tab_get_models))
            }
        } else {
            state.models.forEach { model ->
                ModelRow(
                    model = model,
                    selected = model.file.path == state.selectedModelPath,
                    enabled = (state.operation == null) && !state.generating,
                    onSelect = { selectModel(model) },
                    onExport = { onExport(model) },
                    onRemove = { onRemove(model) },
                )
            }
        }
        if (state.selectedModel != null) {
            TextButton(
                onClick = ::unloadModel,
                enabled = !state.generating && (state.operation == null),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.aura_unload_model), color = AccentSoft)
            }
        }
    }
}

@Composable
internal fun AuraController.GetModelsPage(
    onImportModel: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        DownloadModelsSection()
        ImportModelsSection(onImportModel = onImportModel)
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun AuraController.DownloadModelsSection() {
    AuraSection(stringResource(R.string.aura_tab_get_models)) {
        val actionEnabled = (state.operation == null) && !state.generating
        val context = LocalContext.current
        var catalogOpen by remember { mutableStateOf(false) }
        Button(
            onClick = { catalogOpen = true },
            enabled = actionEnabled,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.aura_catalog_button))
        }
        if (catalogOpen) {
            NpuCatalogDialog(onDismiss = { catalogOpen = false })
        }
        var browserOpen by remember { mutableStateOf(false) }
        Button(
            onClick = { browserOpen = true },
            enabled = actionEnabled,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.browse_button))
        }
        if (browserOpen) {
            ModelBrowserDialog(onDismiss = { browserOpen = false })
        }
        AuraDownloadRow(
            installed = state.models.any { it.file.name == STARTER_IMAGE_MODEL_ID },
            buttonText = stringResource(
                R.string.aura_download_starter,
                stringResource(R.string.aura_starter_model_name),
                Formatter.formatShortFileSize(context, STARTER_IMAGE_MODEL_BYTES),
            ),
            noteText = stringResource(R.string.aura_starter_note),
            readyText = stringResource(R.string.aura_starter_ready),
            enabled = actionEnabled,
            onDownload = ::installStarterModel,
        )
        AuraDownloadRow(
            installed = state.ditBaseInstalled,
            buttonText = stringResource(
                R.string.aura_download_dit_base,
                Formatter.formatShortFileSize(context, DIT_BASE_TOTAL_BYTES),
            ),
            noteText = stringResource(R.string.aura_dit_base_note),
            readyText = stringResource(R.string.aura_dit_base_ready),
            enabled = actionEnabled,
            onDownload = ::installDitBaseSuite,
        )
        AuraDownloadRow(
            installed = state.qwenComponentsInstalled,
            buttonText = stringResource(
                R.string.aura_download_qwen_components,
                Formatter.formatShortFileSize(context, QWEN_COMPONENTS_TOTAL_BYTES),
            ),
            noteText = stringResource(R.string.aura_qwen_components_note),
            readyText = stringResource(R.string.aura_qwen_components_ready),
            enabled = actionEnabled,
            onDownload = ::installQwenComponents,
        )
        AuraDownloadRow(
            installed = state.qwen3EncoderInstalled,
            buttonText = stringResource(
                R.string.aura_download_qwen3_encoder,
                Formatter.formatShortFileSize(context, QWEN3_8B_BYTES),
            ),
            noteText = stringResource(R.string.aura_qwen3_encoder_note),
            readyText = stringResource(R.string.aura_qwen3_encoder_ready),
            enabled = actionEnabled,
            onDownload = ::installQwen3Encoder,
        )
        AuraDownloadRow(
            installed = state.chromaComponentsInstalled,
            buttonText = stringResource(
                R.string.aura_download_chroma_components,
                Formatter.formatShortFileSize(context, CHROMA_COMPONENTS_TOTAL_BYTES),
            ),
            noteText = stringResource(R.string.aura_chroma_components_note),
            readyText = stringResource(R.string.aura_chroma_components_ready),
            enabled = actionEnabled,
            onDownload = ::installChromaComponents,
        )
        AuraDownloadRow(
            installed = state.mossComponentsInstalled,
            buttonText = stringResource(
                R.string.aura_download_moss_components,
                Formatter.formatShortFileSize(context, MOSS_COMPONENTS_TOTAL_BYTES),
            ),
            noteText = stringResource(R.string.aura_moss_components_note),
            readyText = stringResource(R.string.aura_moss_components_ready),
            enabled = actionEnabled,
            onDownload = ::installMossComponents,
        )
        AuraDownloadRow(
            installed = state.kreaComponentsInstalled,
            buttonText = stringResource(
                R.string.aura_download_krea_components,
                Formatter.formatShortFileSize(context, KREA2_COMPONENTS_TOTAL_BYTES),
            ),
            noteText = stringResource(R.string.aura_krea_components_note),
            readyText = stringResource(R.string.aura_krea_components_ready),
            enabled = actionEnabled,
            onDownload = ::installKreaComponents,
        )
        AuraDownloadRow(
            installed = state.animaComponentsInstalled,
            buttonText = stringResource(
                R.string.aura_download_anima_components,
                Formatter.formatShortFileSize(context, ANIMA_COMPONENTS_TOTAL_BYTES),
            ),
            noteText = stringResource(R.string.aura_anima_components_note),
            readyText = stringResource(R.string.aura_anima_components_ready),
            enabled = actionEnabled,
            onDownload = ::installAnimaComponents,
        )
        AuraDownloadRow(
            installed = state.upscalerPaths.any { File(it).name == UPSCALER_DEFAULT_NAME },
            buttonText = stringResource(
                R.string.aura_download_upscaler,
                Formatter.formatShortFileSize(context, UPSCALER_DEFAULT_BYTES),
            ),
            noteText = stringResource(R.string.aura_upscaler_note),
            readyText = stringResource(R.string.aura_upscaler_ready),
            enabled = actionEnabled,
            onDownload = { installUpscalerModel() },
        )
    }
}

@Composable
private fun AuraController.NpuCatalogDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    var tab by remember { mutableStateOf(CatalogTab.DIT) }
    var mrjEntries by remember { mutableStateOf<List<NpuCatalogEntry>?>(null) }
    var mrjRefresh by remember { mutableStateOf(0) }
    var mrjLoaded by remember { mutableStateOf(-1) }
    LaunchedEffect(tab, mrjRefresh) {
        if (tab == CatalogTab.MRJ && mrjLoaded != mrjRefresh) {
            mrjEntries = null
            mrjEntries = withContext(Dispatchers.IO) { MrjCatalog.load(context, refresh = mrjRefresh > 0) }
            mrjLoaded = mrjRefresh
        }
    }
    val installedNames = state.models.map { it.file.name }.toSet()
    AppDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_done)) }
        },
        title = { Text(stringResource(R.string.aura_catalog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(R.string.aura_catalog_note, npuSd15Variant),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CatalogTab.entries.forEach { option ->
                        FilterChip(
                            selected = tab == option,
                            onClick = { tab = option },
                            label = {
                                Text(
                                    stringResource(
                                        when (option) {
                                            CatalogTab.SD15 -> R.string.aura_catalog_sd15
                                            CatalogTab.SDXL -> R.string.aura_catalog_sdxl
                                            CatalogTab.CPU -> R.string.aura_catalog_cpu
                                            CatalogTab.DIT -> R.string.aura_catalog_dit
                                            CatalogTab.MRJ -> R.string.aura_catalog_mrj
                                        },
                                    ),
                                )
                            },
                        )
                    }
                }
                if (tab == CatalogTab.MRJ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            stringResource(R.string.aura_catalog_mrj_note),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { mrjRefresh++ }, enabled = mrjEntries != null) {
                            Text(stringResource(R.string.aura_catalog_refresh))
                        }
                    }
                    if (mrjEntries == null) CircularProgressIndicator(Modifier.size(24.dp))
                }
                if (tab == CatalogTab.DIT) {
                    Text(
                        stringResource(R.string.aura_catalog_dit_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (tab == CatalogTab.SDXL && !npuSdxlSupported) {
                    Text(
                        stringResource(R.string.aura_catalog_sdxl_warning),
                        style = MaterialTheme.typography.bodySmall,
                        color = Danger,
                    )
                }
                val entries = when (tab) {
                    CatalogTab.MRJ -> mrjEntries.orEmpty()
                    CatalogTab.DIT -> NPU_CATALOG.filter { it.kind == NpuCatalogKind.DIT }
                    CatalogTab.SD15 -> NPU_CATALOG.filter { it.kind == NpuCatalogKind.SD15 }
                    CatalogTab.SDXL -> NPU_CATALOG.filter { it.kind == NpuCatalogKind.SDXL }
                    CatalogTab.CPU -> NPU_CATALOG.filter { it.kind == NpuCatalogKind.CPU }
                }
                LazyColumn(
                    modifier = Modifier.heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    items(entries, key = { "${it.folderName}|${it.url}" }) { entry ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(entry.name, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    listOfNotNull(
                                        entry.family?.let { stringResource(it.labelRes()) }
                                            ?: if (tab == CatalogTab.MRJ) stringResource(
                                                when (entry.kind) {
                                                    NpuCatalogKind.SD15 -> R.string.aura_catalog_sd15
                                                    NpuCatalogKind.SDXL -> R.string.aura_catalog_sdxl
                                                    NpuCatalogKind.CPU -> R.string.aura_catalog_cpu
                                                    NpuCatalogKind.DIT -> R.string.aura_catalog_dit
                                                },
                                            ) else null,
                                        Formatter.formatShortFileSize(context, entry.totalBytes),
                                    ).joinToString(" · "),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                entry.note?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = Danger) }
                            }
                            if (entry.folderName in installedNames) {
                                Text(
                                    stringResource(R.string.aura_catalog_installed),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            } else {
                                TextButton(
                                    onClick = {
                                        installNpuCatalogModel(entry)
                                        onDismiss()
                                    },
                                    enabled = state.operation == null && !state.generating,
                                ) {
                                    Text(stringResource(R.string.aura_catalog_download))
                                }
                            }
                        }
                    }
                }
            }
        },
    )
}

@Composable
private fun AuraDownloadRow(
    installed: Boolean,
    buttonText: String,
    noteText: String,
    readyText: String,
    enabled: Boolean,
    onDownload: () -> Unit,
) {
    if (!installed) {
        Button(
            onClick = onDownload,
            enabled = enabled,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(buttonText)
        }
        Text(
            noteText,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    } else {
        Text(
            readyText,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary,
        )
    }
}

@Composable
private fun AuraController.ImportModelsSection(
    onImportModel: () -> Unit,
) {
    AuraSection(stringResource(R.string.aura_import_model)) {
        EnumSelector(
            title = stringResource(R.string.aura_import_family),
            selected = stringResource(importFamily.labelRes()),
            options = AuraImportFamily.entries.map { family ->
                stringResource(family.labelRes()) to { importFamily = family }
            },
        )
        Button(
            onClick = onImportModel,
            enabled = (state.operation == null) && !state.generating,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.aura_import_model))
        }
        if (importFamily != AuraImportFamily.UPSCALER) OutlinedButton(
            onClick = { showFilePicker = true },
            enabled = (state.operation == null) && !state.generating,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.aura_browse_files))
        }
        if (importFamily != AuraImportFamily.UPSCALER) OutlinedButton(
            onClick = { showFolderPicker = true },
            enabled = (state.operation == null) && !state.generating,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.aura_link_folder))
        }
        if (showFolderPicker) {
            ExternalModelPicker(
                onDismiss = { showFolderPicker = false },
                onSelect = {},
                extensions = setOf("gguf", "safetensors"),
                onSelectFolder = { path ->
                    showFolderPicker = false
                    linkExternalFolder(path)
                },
            )
        }
        if (showFilePicker) {
            ExternalModelPicker(
                onDismiss = { showFilePicker = false },
                onSelect = { path ->
                    showFilePicker = false
                    linkExternalModel(path)
                },
                extensions = setOf("gguf", "safetensors"),
            )
        }
        Text(
            stringResource(R.string.aura_import_model_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        state.upscalerPaths.forEach { path ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    File(path).name,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = { removeUpscaler(path) },
                    enabled = (state.operation == null) && !state.generating,
                ) {
                    Text(stringResource(R.string.action_remove), color = Danger)
                }
            }
        }
    }
}
