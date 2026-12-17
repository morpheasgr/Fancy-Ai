package com.mrj.fancyai.voice

import java.io.Closeable

/**
 * llama.cpp speech models (Chatterbox, Qwen3-TTS, VoxCPM2, ZONOS3, ...) running on the CPU.
 * One instance holds the backbone and its decoder; [speak] calls are serialized.
 */
class LlamaSpeech private constructor(private var pointer: Long) : Closeable {
    val type: String
    val voices: List<String>

    init {
        val info = nativeInfo(pointer)
        type = info[0]
        voices = info.drop(2)
    }

    class Audio(val samples: FloatArray, val sampleRate: Int)

    /** Blocks until the whole text is spoken; throws CancellationException after [cancel]. */
    fun speak(
        text: String,
        language: String = "",
        voice: String = "",
        referenceAudio: String = "",
        referenceText: String = "",
        speed: Float = 0f,
    ): Audio {
        check(pointer != 0L) { "Speech model is closed" }
        val rate = IntArray(1)
        val samples = nativeSpeak(pointer, text, language, voice, referenceAudio, referenceText, speed, rate)
        return Audio(samples, rate[0])
    }

    fun cancel() { if (pointer != 0L) nativeCancel(pointer) }

    @Synchronized
    override fun close() {
        if (pointer != 0L) nativeFree(pointer)
        pointer = 0L
    }

    companion object {
        val available: Boolean by lazy { runCatching { System.loadLibrary("fancy_tts") }.isSuccess }

        fun load(model: String, mmproj: String, threads: Int): LlamaSpeech {
            check(available) { "This build has no llama.cpp speech engine" }
            return LlamaSpeech(nativeLoad(model, mmproj, threads))
        }

        @JvmStatic private external fun nativeLoad(model: String, mmproj: String, threads: Int): Long
        @JvmStatic private external fun nativeInfo(pointer: Long): Array<String>
        @JvmStatic private external fun nativeSpeak(
            pointer: Long, text: String, language: String, voice: String,
            referenceAudio: String, referenceText: String, speed: Float, rateOut: IntArray,
        ): FloatArray
        @JvmStatic private external fun nativeCancel(pointer: Long)
        @JvmStatic private external fun nativeFree(pointer: Long)
    }
}
