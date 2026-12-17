package com.mrj.fancyai.service.voice

import android.content.Context
import com.k2fsa.sherpa.onnx.GeneratedAudio
import com.mrj.fancyai.voice.LlamaSpeech
import com.mrj.fancyai.voice.TtsEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.text.BreakIterator
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.cancel as cancelScope

/** The one loaded llama.cpp speech model of the voice process; loading another closes it. */
internal object LlamaSpeechModels {
    private var loaded: Pair<String, LlamaSpeech>? = null

    @Synchronized
    fun get(context: Context, pack: LocalVoicePack): LlamaSpeech {
        loaded?.takeIf { it.first == pack.id }?.let { return it.second }
        close()
        val folder = File(context.filesDir, "voice/models/${pack.directory}")
        // Leave the two efficiency cores to the UI and audio.
        val threads = (Runtime.getRuntime().availableProcessors() - 2).coerceIn(2, 6)
        val speech = LlamaSpeech.load(File(folder, "model.gguf").absolutePath, File(folder, "mmproj.gguf").absolutePath, threads)
        loaded = pack.id to speech
        return speech
    }

    @Synchronized
    fun close() {
        loaded?.second?.close()
        loaded = null
    }
}

/**
 * Speaks with a llama.cpp model. The voice id is "default" (the model's own), "preset:<name>"
 * (a voice stored in the model) or the id of a recorded voice, which the model clones.
 */
internal class LlamaTtsEngine(
    private val context: Context,
    private val model: String,
    shapedVoice: String,
) : TtsEngine {
    private val voice = VoiceShape.split(shapedVoice).first
    private val shape = VoiceShape.split(shapedVoice).second
    private val lock = Mutex()
    private val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val player = VoiceAudioPlayer(context)
    private val stopped = AtomicBoolean(false)
    private val released = AtomicBoolean(false)
    @Volatile private var active: LlamaSpeech? = null

    override suspend fun speak(text: String) = lock.withLock {
        withContext(Dispatchers.IO) {
            check(!released.get())
            stopped.set(false)
            val pack = LocalVoicePack.entries.first { it.id == model && it.llama }
            val speech = LlamaSpeechModels.get(context, pack).also { active = it }
            val preset = voice.removePrefix("preset:").takeIf { voice.startsWith("preset:") }.orEmpty()
            val reference = if (voice != "default" && preset.isEmpty()) {
                require(runCatching { UUID.fromString(voice) }.isSuccess)
                File(context.filesDir, "voice/voices/$voice.wav").also { require(it.isFile) }.absolutePath
            } else ""
            coroutineScope {
                val audioQueue = Channel<File>(Channel.RENDEZVOUS) { it.delete() }
                val producer = launch {
                    try {
                        for (sentence in sentences(text)) {
                            coroutineContext.ensureActive()
                            if (stopped.get()) throw CancellationException("Speech output stopped")
                            val audio = runInterruptible {
                                speech.speak(sentence, language(sentence), preset, reference, speed = shape.speed.takeIf { it != 1f } ?: 0f)
                            }
                            coroutineContext.ensureActive()
                            if (stopped.get()) throw CancellationException("Speech output stopped")
                            if (audio.samples.isEmpty()) continue
                            val samples = if (shape.pitch == 1f && shape.formant == 1f) audio.samples
                                else VoiceShaper.apply(audio.samples, audio.sampleRate, shape.pitch, shape.formant)
                            val file = File(context.cacheDir, "speech-${UUID.randomUUID()}.wav")
                            try {
                                check(GeneratedAudio(samples, audio.sampleRate).save(file.absolutePath))
                                audioQueue.send(file)
                            } catch (failure: Throwable) {
                                file.delete()
                                throw failure
                            }
                        }
                    } finally { audioQueue.close() }
                }
                try {
                    for (file in audioQueue) {
                        try {
                            coroutineContext.ensureActive()
                            if (stopped.get()) throw CancellationException("Speech output stopped")
                            player.play(file)
                        } finally { file.delete() }
                    }
                } finally {
                    speech.cancel()
                    producer.cancel()
                    audioQueue.cancel()
                }
            }
        }
    }

    /** Sentences, with very short ones joined so each request carries enough context. */
    private fun sentences(text: String): List<String> {
        val iterator = BreakIterator.getSentenceInstance(Locale.getDefault()).apply { setText(text) }
        val result = mutableListOf<String>()
        var start = iterator.first()
        var end = iterator.next()
        val pending = StringBuilder()
        while (end != BreakIterator.DONE) {
            val sentence = text.substring(start, end).trim()
            if (sentence.isNotEmpty()) {
                if (pending.isNotEmpty()) pending.append(' ')
                pending.append(sentence)
                if (pending.length >= 24) { result += pending.toString(); pending.clear() }
            }
            start = end
            end = iterator.next()
        }
        if (pending.isNotEmpty()) result += pending.toString()
        return result
    }

    private fun language(text: String): String = when {
        text.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN } -> "zh"
        text.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HIRAGANA || Character.UnicodeScript.of(it.code) == Character.UnicodeScript.KATAKANA } -> "ja"
        text.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HANGUL } -> "ko"
        else -> Locale.getDefault().language
    }

    override fun stop() {
        stopped.set(true)
        active?.cancel()
        player.stop()
    }

    override fun release() {
        if (!released.compareAndSet(false, true)) return
        stop()
        cleanup.launch {
            try { lock.withLock { player.release() } }
            finally { cleanup.cancelScope() }
        }
    }
}
