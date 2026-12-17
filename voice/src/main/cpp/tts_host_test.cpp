// Desktop check of the engine: tts_host_test model.gguf mmproj.gguf "text" out.wav [voice] [speaker.wav]
#include "tts_engine.h"

#include <chrono>
#include <cstdio>
#include <cstdint>

int main(int argc, char ** argv) {
    if (argc < 5) { std::fprintf(stderr, "usage: %s model mmproj text out.wav [voice] [speaker]\n", argv[0]); return 1; }
    std::string error;
    tts_engine * engine = tts_engine_load(argv[1], argv[2], 4, false, error);
    if (!engine) { std::fprintf(stderr, "load: %s\n", error.c_str()); return 1; }
    tts_engine_info info = tts_engine_get_info(engine);
    std::printf("type=%s variant=%s rate=%d channels=%d voices=%zu\n", info.type.c_str(), info.variant.c_str(), info.sample_rate, info.channels, info.voices.size());
    for (int run = 0; run < 2; run++) {
        tts_request request;
        request.text = argv[3];
        if (argc > 5) request.voice = argv[5];
        if (argc > 6) request.speaker_file = argv[6];
        std::vector<float> pcm; int rate = 0, channels = 0;
        auto start = std::chrono::steady_clock::now();
        if (!tts_engine_generate(engine, request, nullptr, pcm, rate, channels, error)) { std::fprintf(stderr, "generate: %s\n", error.c_str()); return 1; }
        double seconds = std::chrono::duration<double>(std::chrono::steady_clock::now() - start).count();
        std::printf("run %d: %zu samples @ %d Hz x%d = %.2fs audio in %.2fs\n", run, pcm.size(), rate, channels, pcm.size() / (double) channels / rate, seconds);
        FILE * f = std::fopen(argv[4], "wb");
        uint32_t data = (uint32_t) pcm.size() * 2, chunk = 36 + data, sr = rate, byte_rate = rate * channels * 2;
        uint16_t fmt = 1, ch = channels, align = channels * 2, bits = 16;
        uint32_t sixteen = 16;
        std::fwrite("RIFF", 1, 4, f); std::fwrite(&chunk, 4, 1, f); std::fwrite("WAVEfmt ", 1, 8, f);
        std::fwrite(&sixteen, 4, 1, f); std::fwrite(&fmt, 2, 1, f); std::fwrite(&ch, 2, 1, f); std::fwrite(&sr, 4, 1, f);
        std::fwrite(&byte_rate, 4, 1, f); std::fwrite(&align, 2, 1, f); std::fwrite(&bits, 2, 1, f);
        std::fwrite("data", 1, 4, f); std::fwrite(&data, 4, 1, f);
        for (float v : pcm) { float c = v > 1 ? 1 : (v < -1 ? -1 : v); int16_t s = (int16_t) (c * 32767); std::fwrite(&s, 2, 1, f); }
        std::fclose(f);
    }
    tts_engine_free(engine);
    return 0;
}
