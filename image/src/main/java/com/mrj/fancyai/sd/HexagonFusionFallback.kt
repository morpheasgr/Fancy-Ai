package com.mrj.fancyai.sd

import android.content.Context
import java.io.File

/**
 * Remembers, per DiT model type, that the NPU refused an op for want of VTCM (its fast on-chip
 * memory): "VTCM-TOO-SMALL", then abort. Each crash steps that model type one level down:
 *  1. op fusion off (fused kernels need bigger working sets);
 *  2. also only 2 NPU vector threads (each thread takes its own slice of VTCM).
 * Both compute the same result, somewhat slower. Only the model type that failed is affected.
 */
object HexagonFusionFallback {
    private const val LOADING = "dit_loading_kind.txt"
    // v2: video now starts at 4 vector threads, so earlier "fusion off" entries start over.
    private const val LEVELS = "dit_vtcm_fallback_v2.txt"
    private const val MAX_LEVEL = 2

    /** Called by the image process before a DiT model loads, so a crash can be attributed. */
    fun markLoading(context: Context, kind: Int) {
        runCatching { File(context.filesDir, LOADING).writeText(kind.toString()) }
    }

    fun disabledFor(context: Context, kind: Int): Boolean = levelFor(context, kind) >= 1

    /** A vector-thread cap for this model type after repeated VTCM failures, or null. */
    fun hvxThreadsFor(context: Context, kind: Int): String? = if (levelFor(context, kind) >= 2) "2" else null

    fun levelFor(context: Context, kind: Int): Int = levels(context)[kind] ?: 0

    /** Steps the model type that was loading one level down; true when something changed. */
    fun learn(context: Context): Boolean {
        val kind = runCatching { File(context.filesDir, LOADING).readText().trim().toInt() }.getOrNull() ?: return false
        val known = levels(context)
        val level = known[kind] ?: 0
        if (level >= MAX_LEVEL) return false
        val next = known + (kind to level + 1)
        return runCatching {
            File(context.filesDir, LEVELS).writeText(next.entries.joinToString("\n") { "${it.key} ${it.value}" })
            true
        }.getOrDefault(false)
    }

    private fun levels(context: Context): Map<Int, Int> =
        runCatching {
            File(context.filesDir, LEVELS).takeIf(File::isFile)?.readLines()?.mapNotNull { line ->
                val parts = line.trim().split(' ')
                val kind = parts.getOrNull(0)?.toIntOrNull() ?: return@mapNotNull null
                val level = parts.getOrNull(1)?.toIntOrNull() ?: 1
                kind to level
            }?.toMap()
        }.getOrNull().orEmpty()
}
