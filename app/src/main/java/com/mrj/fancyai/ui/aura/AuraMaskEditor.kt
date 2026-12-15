package com.mrj.fancyai.ui.aura

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.PorterDuffXfermode
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.graphics.createBitmap
import com.mrj.fancyai.R
import com.mrj.fancyai.ui.theme.Accent
import com.mrj.fancyai.ui.theme.Danger

private const val MASK_UNDO_LIMIT = 8
private const val MASK_OVERLAY_ALPHA = 140

/**
 * Full-screen editor for painting an inpainting mask over [source]. Strokes are kept in an
 * overlay bitmap that is transparent where nothing is painted. [onSave] receives a fresh
 * overlay the caller owns; [initialOverlay] is only read, never modified or recycled.
 */
@Composable
internal fun AuraMaskEditor(
    source: Bitmap,
    initialOverlay: Bitmap?,
    onDismiss: () -> Unit,
    onSave: (Bitmap) -> Unit,
) {
    val editor = remember(source) { MaskCanvas(source.width, source.height, initialOverlay) }
    DisposableEffect(editor) { onDispose { editor.release() } }
    var brushFraction by remember { mutableFloatStateOf(0.06f) }
    var erasing by remember { mutableStateOf(false) }
    var version by remember { mutableIntStateOf(0) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        BackHandler(onBack = onDismiss)
        Column(
            Modifier
                .fillMaxSize()
                .background(Color.Black)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                stringResource(R.string.aura_mask_editor_hint),
                style = MaterialTheme.typography.bodySmall,
                color = Color.White.copy(alpha = 0.8f),
            )
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Box(
                    Modifier
                        .aspectRatio(source.width.toFloat() / source.height)
                        .pointerInput(editor) {
                            detectTapGestures { point ->
                                val scale = editor.width / size.width.toFloat()
                                editor.beginStroke()
                                editor.dot(point * scale, brushFraction, erasing)
                                version++
                            }
                        }
                        .pointerInput(editor) {
                            var last = Offset.Zero
                            detectDragGestures(
                                onDragStart = { point ->
                                    val scale = editor.width / size.width.toFloat()
                                    last = point * scale
                                    editor.beginStroke()
                                    editor.dot(last, brushFraction, erasing)
                                    version++
                                },
                                onDrag = { change, _ ->
                                    val scale = editor.width / size.width.toFloat()
                                    val next = change.position * scale
                                    editor.line(last, next, brushFraction, erasing)
                                    last = next
                                    version++
                                },
                            )
                        }
                        .drawWithContent {
                            drawContent()
                            // Reading version here redraws the overlay after every stroke.
                            if (version >= 0) drawIntoCanvas { canvas ->
                                val scale = size.width / editor.width
                                canvas.nativeCanvas.save()
                                canvas.nativeCanvas.scale(scale, scale)
                                canvas.nativeCanvas.drawBitmap(editor.overlay, 0f, 0f, editor.previewPaint)
                                canvas.nativeCanvas.restore()
                            }
                        },
                ) {
                    Image(
                        bitmap = source.asImageBitmap(),
                        contentDescription = stringResource(R.string.aura_source_image),
                        contentScale = ContentScale.FillBounds,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
            Text(
                stringResource(R.string.aura_mask_brush_size),
                style = MaterialTheme.typography.labelMedium,
                color = Color.White,
            )
            Slider(value = brushFraction, onValueChange = { brushFraction = it }, valueRange = 0.01f..0.2f)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(onClick = { erasing = !erasing }, modifier = Modifier.weight(1f)) {
                    Text(
                        stringResource(if (erasing) R.string.aura_mask_erasing else R.string.aura_mask_painting),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
                OutlinedButton(
                    onClick = { if (editor.undo()) version++ },
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.aura_mask_undo), style = MaterialTheme.typography.labelMedium)
                }
                OutlinedButton(
                    onClick = { editor.beginStroke(); editor.clear(); version++ },
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.aura_mask_clear), style = MaterialTheme.typography.labelMedium)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                TextButton(onClick = onDismiss, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.action_cancel), color = Danger)
                }
                TextButton(
                    onClick = { onSave(editor.overlay.copy(Bitmap.Config.ARGB_8888, true)) },
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.aura_mask_done), color = Accent)
                }
            }
        }
    }
}

/** Mutable stroke surface at the source image's pixel size, with a short undo history. */
private class MaskCanvas(val width: Int, val height: Int, initial: Bitmap?) {
    val overlay: Bitmap = createBitmap(width, height).also { bitmap ->
        if (initial != null && !initial.isRecycled) {
            Canvas(bitmap).drawBitmap(
                if (initial.width == width && initial.height == height) initial
                else Bitmap.createScaledBitmap(initial, width, height, true),
                0f,
                0f,
                null,
            )
        }
    }
    private val canvas = Canvas(overlay)
    private val history = ArrayDeque<Bitmap>()
    val previewPaint = Paint().apply { alpha = MASK_OVERLAY_ALPHA; isFilterBitmap = true }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.RED
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.RED
        style = Paint.Style.FILL
    }

    fun beginStroke() {
        history.addLast(overlay.copy(Bitmap.Config.ARGB_8888, false))
        while (history.size > MASK_UNDO_LIMIT) history.removeFirst().recycle()
    }

    fun undo(): Boolean {
        val previous = history.removeLastOrNull() ?: return false
        overlay.eraseColor(android.graphics.Color.TRANSPARENT)
        canvas.drawBitmap(previous, 0f, 0f, null)
        previous.recycle()
        return true
    }

    fun clear() = overlay.eraseColor(android.graphics.Color.TRANSPARENT)

    fun dot(at: Offset, brushFraction: Float, erasing: Boolean) {
        configure(dotPaint, erasing)
        canvas.drawCircle(at.x, at.y, brushPixels(brushFraction) / 2f, dotPaint)
    }

    fun line(from: Offset, to: Offset, brushFraction: Float, erasing: Boolean) {
        configure(paint, erasing)
        paint.strokeWidth = brushPixels(brushFraction)
        canvas.drawLine(from.x, from.y, to.x, to.y, paint)
    }

    private fun brushPixels(fraction: Float) = (maxOf(width, height) * fraction).coerceAtLeast(2f)

    private fun configure(target: Paint, erasing: Boolean) {
        target.xfermode = if (erasing) PorterDuffXfermode(PorterDuff.Mode.CLEAR) else null
    }

    fun release() {
        history.forEach(Bitmap::recycle)
        history.clear()
        overlay.recycle()
    }
}

/** Converts painted strokes into the engine's mask: opaque white where painted, black elsewhere. */
internal fun maskFromOverlay(overlay: Bitmap): Bitmap = createBitmap(overlay.width, overlay.height).also { mask ->
    mask.eraseColor(android.graphics.Color.BLACK)
    Canvas(mask).drawBitmap(
        overlay,
        0f,
        0f,
        Paint().apply { colorFilter = PorterDuffColorFilter(android.graphics.Color.WHITE, PorterDuff.Mode.SRC_IN) },
    )
}
