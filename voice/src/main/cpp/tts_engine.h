// On-device speech with llama.cpp's audio generation (libmtmd): Chatterbox, Qwen3-TTS,
// VoxCPM2, ZONOS3, Soprano, Kokoro and the other models of the ggml-org TTS collection.
#pragma once

#include <atomic>
#include <string>
#include <vector>

struct tts_engine;

struct tts_engine_info {
    std::string type;           // model family, e.g. "chatterbox"
    std::string variant;        // weight variant, may be empty
    int sample_rate = 0;
    int channels = 1;
    std::vector<std::string> voices; // predefined voices, the first is the default
};

struct tts_request {
    std::string text;
    std::string lang;           // optional
    std::string voice;          // optional predefined voice
    std::string speaker_file;   // optional reference clip to clone (wav, mp3)
    std::string speaker_text;   // optional transcript of speaker_file
    float temp = -1.0f;         // < 0: model default
    float speed = 0.0f;         // 0: model default (only some models)
    uint32_t seed = 0xFFFFFFFFu;
};

// Loads the backbone and its mmproj. Returns nullptr and sets error on failure.
tts_engine * tts_engine_load(const std::string & model, const std::string & mmproj, int threads, bool gpu, std::string & error);
void tts_engine_free(tts_engine * engine);
tts_engine_info tts_engine_get_info(const tts_engine * engine);

// Speaks one request into interleaved float PCM. Returns false and sets error on failure
// or when cancel becomes true (error is then "cancelled").
bool tts_engine_generate(tts_engine * engine, const tts_request & request, const std::atomic<bool> * cancel,
                         std::vector<float> & pcm, int & sample_rate, int & channels, std::string & error);
