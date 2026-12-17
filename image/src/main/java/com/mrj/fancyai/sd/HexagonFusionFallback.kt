package com.mrj.fancyai.sd

import android.content.Context
import java.io.File

/**
 * Remembers, per DiT model type, that the NPU refused a fused operation for want of VTCM
 * (its fast on-chip memory). ggml-hexagon fuses ops whose working set fits the budget it
 * computes, but some DSP kernels still refuse on a chip with less VTCM than they expect
 * ("VTCM-TOO-SMALL", then abort). Unfused, the same graph runs as separate ops: the same
 * result, somewhat slower. Only the model type that failed is affected.
 */
object HexagonFusionFallback {
    private const val LOADING = "dit_loading_kind.txt"
    private const val DISABLED = "dit_no_fusion_kinds.txt"

    /** Called by the image process before a DiT model loads, so a crash can be attributed. */
    fun markLoading(context: Context, kind: Int) {
        runCatching { File(context.filesDir, LOADING).writeText(kind.toString()) }
    }

    fun disabledFor(context: Context, kind: Int): Boolean =
        kinds(context).contains(kind)

    /** Records the model type that was loading; true when this is new. */
    fun learn(context: Context): Boolean {
        val kind = runCatching { File(context.filesDir, LOADING).readText().trim().toInt() }.getOrNull() ?: return false
        val known = kinds(context)
        if (kind in known) return false
        return runCatching {
            File(context.filesDir, DISABLED).writeText((known + kind).joinToString("\n"))
            true
        }.getOrDefault(false)
    }

    private fun kinds(context: Context): Set<Int> =
        runCatching {
            File(context.filesDir, DISABLED).takeIf(File::isFile)?.readLines()
                ?.mapNotNull { it.trim().toIntOrNull() }?.toSet()
        }.getOrNull().orEmpty()
}
