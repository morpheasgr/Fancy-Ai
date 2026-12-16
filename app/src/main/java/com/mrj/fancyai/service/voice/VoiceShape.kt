package com.mrj.fancyai.service.voice

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pitch, formant and speed applied on top of a local voice, similar to Praat's "Change gender":
 * formant ×1.2 with pitch ×1.4 makes a deep voice lighter without changing its accent.
 * Travels to the voice process as a suffix of the voice id ("3~p1.40f1.20s0.90").
 */
internal data class VoiceShape(val pitch: Float = 1f, val formant: Float = 1f, val speed: Float = 1f) {
    val neutral: Boolean get() = abs(pitch - 1f) < 0.005f && abs(formant - 1f) < 0.005f && abs(speed - 1f) < 0.005f

    fun encode(): String = if (neutral) "" else String.format(java.util.Locale.ROOT, "p%.2ff%.2fs%.2f", pitch, formant, speed)

    companion object {
        const val SEPARATOR = '~'
        val PITCH_RANGE = 0.5f..2f
        val FORMANT_RANGE = 0.75f..1.4f
        val SPEED_RANGE = 0.5f..1.6f
        private val PATTERN = Regex("""p([\d.]+)f([\d.]+)s([\d.]+)""")

        fun decode(value: String?): VoiceShape? {
            val match = PATTERN.matchEntire(value?.trim().orEmpty()) ?: return null
            val (p, f, s) = match.destructured
            return VoiceShape(
                (p.toFloatOrNull() ?: return null).coerceIn(PITCH_RANGE),
                (f.toFloatOrNull() ?: return null).coerceIn(FORMANT_RANGE),
                (s.toFloatOrNull() ?: return null).coerceIn(SPEED_RANGE),
            )
        }

        /** Splits "id~shape" into the plain voice id and its shape. */
        fun split(voice: String): Pair<String, VoiceShape> {
            val index = voice.lastIndexOf(SEPARATOR)
            if (index < 0) return voice to VoiceShape()
            return voice.substring(0, index) to (decode(voice.substring(index + 1)) ?: VoiceShape())
        }

        fun attach(voice: String, shape: VoiceShape?): String =
            if (shape == null || shape.neutral) voice else "$voice$SEPARATOR${shape.encode()}"
    }
}

/** Formant shift by resampling, then pitch-synchronous overlap-add to set pitch and restore length. */
internal object VoiceShaper {
    fun apply(samples: FloatArray, sampleRate: Int, pitch: Float, formant: Float): FloatArray {
        if (samples.size < sampleRate / 20) return samples
        if (abs(pitch - 1f) < 0.005f && abs(formant - 1f) < 0.005f) return samples
        // Playing faster by `formant` raises every frequency (pitch and formants) and shortens it.
        val shifted = if (abs(formant - 1f) < 0.005f) samples else resample(samples, formant)
        val out = psola(shifted, sampleRate, pitchFactor = pitch / formant, lengthFactor = formant)
        var peak = 0f
        for (value in out) peak = maxOf(peak, abs(value))
        if (peak > 0.99f) for (i in out.indices) out[i] *= 0.99f / peak
        return out
    }

    /** Windowed-sinc resampling that reads the input `factor` times faster. */
    private fun resample(input: FloatArray, factor: Float): FloatArray {
        val length = (input.size / factor).toInt()
        val output = FloatArray(length)
        val cutoff = min(1f, 1f / factor)
        val half = 12
        for (n in 0 until length) {
            val position = n * factor
            val center = floor(position).toInt()
            var sum = 0f
            var weights = 0f
            for (k in center - half + 1..center + half) {
                if (k < 0 || k >= input.size) continue
                val x = position - k
                val sinc = if (abs(x) < 1e-6f) 1f else (sin(PI * x * cutoff) / (PI * x * cutoff)).toFloat()
                val window = (0.5 + 0.5 * cos(PI * x / half)).toFloat()
                val weight = sinc * window
                sum += input[k] * weight
                weights += weight
            }
            output[n] = if (abs(weights) > 1e-4f) sum / weights else 0f
        }
        return output
    }

    private fun psola(x: FloatArray, sampleRate: Int, pitchFactor: Float, lengthFactor: Float): FloatArray {
        val periods = trackPeriods(x, sampleRate)
        val hop = sampleRate / 100
        fun periodAt(index: Int): Int = periods[(index / hop).coerceIn(0, periods.size - 1)]
        val unvoiced = sampleRate / 100

        // Analysis marks: one per period, snapped to the strongest sample, in unvoiced parts every 10 ms.
        val marks = ArrayList<Int>()
        val markPeriods = ArrayList<Int>()
        var position = 0
        while (position < x.size) {
            val period = periodAt(position)
            val step = if (period > 0) period else unvoiced
            var mark = position
            if (period > 0 && marks.isNotEmpty()) {
                val from = (position - period / 5).coerceAtLeast(marks.last() + period / 2)
                val to = (position + period / 5).coerceAtMost(x.size - 1)
                var best = abs(x[mark.coerceIn(0, x.size - 1)])
                for (i in from..to) if (abs(x[i]) > best) { best = abs(x[i]); mark = i }
            }
            mark = mark.coerceIn(0, x.size - 1)
            marks += mark
            markPeriods += step
            position = mark + step
        }
        if (marks.isEmpty()) return x

        val outLength = (x.size * lengthFactor).roundToInt()
        val output = FloatArray(outLength)
        val weights = FloatArray(outLength)
        var nearest = 0
        var time = 0f
        while (time < outLength) {
            val analysisTime = time / lengthFactor
            while (nearest + 1 < marks.size && abs(marks[nearest + 1] - analysisTime) <= abs(marks[nearest] - analysisTime)) nearest++
            val mark = marks[nearest]
            val period = markPeriods[nearest]
            val voiced = periodAt(mark) > 0
            val center = time.roundToInt()
            for (offset in -period until period) {
                val source = mark + offset
                val target = center + offset
                if (source < 0 || source >= x.size || target < 0 || target >= outLength) continue
                val window = (0.5 + 0.5 * cos(PI * offset / period)).toFloat()
                output[target] += x[source] * window
                weights[target] += window
            }
            time += if (voiced) period / pitchFactor else period.toFloat()
        }
        for (i in output.indices) if (weights[i] > 1e-3f) output[i] /= weights[i]
        return output
    }

    /** Pitch period in samples per 10 ms frame (0 when unvoiced), from normalized autocorrelation. */
    private fun trackPeriods(x: FloatArray, sampleRate: Int): IntArray {
        val decimation = if (sampleRate >= 32000) 4 else if (sampleRate >= 16000) 2 else 1
        val rate = sampleRate / decimation
        val small = FloatArray(x.size / decimation) { i ->
            var sum = 0f
            for (j in 0 until decimation) sum += x[i * decimation + j]
            sum / decimation
        }
        val hop = sampleRate / 100 / decimation
        val window = rate * 3 / 100
        val minLag = rate / 500
        val maxLag = rate / 60
        val frames = (x.size / (sampleRate / 100)).coerceAtLeast(1)
        var loudest = 0f
        for (value in small) loudest = maxOf(loudest, abs(value))
        val periods = IntArray(frames)
        for (frame in 0 until frames) {
            val start = frame * hop
            if (start + window + maxLag >= small.size) continue
            var energy = 0f
            for (i in 0 until window) energy += small[start + i] * small[start + i]
            if (sqrt(energy / window) < loudest * 0.03f) continue
            val scores = FloatArray(maxLag + 2)
            var best = 0f
            for (lag in minLag..maxLag) {
                var cross = 0f
                var shifted = 0f
                for (i in 0 until window) {
                    val a = small[start + i]
                    val b = small[start + i + lag]
                    cross += a * b
                    shifted += b * b
                }
                scores[lag] = cross / sqrt(energy * shifted + 1e-9f)
                if (scores[lag] > best) best = scores[lag]
            }
            // Every multiple of the period correlates too: take the first peak close to the best.
            var bestLag = 0
            for (lag in minLag + 1 until maxLag) {
                if (scores[lag] >= best * 0.85f && scores[lag] >= scores[lag - 1] && scores[lag] >= scores[lag + 1]) { bestLag = lag; break }
            }
            if (bestLag > 0 && scores[bestLag] > 0.5f) periods[frame] = bestLag * decimation
        }
        // Median of three removes octave blips.
        val smooth = periods.copyOf()
        for (i in 1 until periods.size - 1) {
            val a = periods[i - 1]; val b = periods[i]; val c = periods[i + 1]
            smooth[i] = maxOf(minOf(a, b), minOf(maxOf(a, b), c))
        }
        return smooth
    }
}
