#include "tts_engine.h"

#include "chat.h"
#include "common.h"
#include "llama.h"
#include "log.h"
#include "mtmd.h"
#include "mtmd-helper.h"
#include "sampling.h"

#include <cstring>
#include <memory>
#include <mutex>

namespace {

const char * type_name(mtmd_gen_audio_type type) {
    switch (type) {
        case MTMD_GEN_AUDIO_TYPE_QWEN3TTS:       return "qwen3tts";
        case MTMD_GEN_AUDIO_TYPE_POCKETTTS:      return "pockettts";
        case MTMD_GEN_AUDIO_TYPE_SOPRANO:        return "soprano";
        case MTMD_GEN_AUDIO_TYPE_LFM3A:          return "lfm3a";
        case MTMD_GEN_AUDIO_TYPE_CHATTERBOX:     return "chatterbox";
        case MTMD_GEN_AUDIO_TYPE_DRAMA3:         return "drama3";
        case MTMD_GEN_AUDIO_TYPE_ZONOS3:         return "zonos3";
        case MTMD_GEN_AUDIO_TYPE_YUE2:           return "yue2";
        case MTMD_GEN_AUDIO_TYPE_MINIMAX_MUSIC3: return "minimax_music3";
        case MTMD_GEN_AUDIO_TYPE_FISH_S2:        return "fish_s2";
        case MTMD_GEN_AUDIO_TYPE_MOSHI:          return "moshi";
        case MTMD_GEN_AUDIO_TYPE_KOKORO:         return "kokoro";
        case MTMD_GEN_AUDIO_TYPE_TINY_VOCA:      return "tiny_voca";
        case MTMD_GEN_AUDIO_TYPE_VOXCPM2:        return "voxcpm2";
        case MTMD_GEN_AUDIO_TYPE_REVERB:         return "reverb";
        default:                                 return "none";
    }
}

std::once_flag backend_once;

} // namespace

struct tts_engine {
    common_params params;
    common_init_result_ptr init;
    llama_model * model = nullptr;
    llama_context * lctx = nullptr;
    mtmd::context_ptr mctx;
    common_chat_templates_ptr templates;
    mtmd_helper::gen_audio gen;
    tts_engine_info info;
};

tts_engine * tts_engine_load(const std::string & model, const std::string & mmproj, int threads, bool gpu, std::string & error) {
    std::call_once(backend_once, [] {
        llama_backend_init();
        mtmd_helper_log_set(common_log_default_callback, nullptr);
    });
    auto engine = std::make_unique<tts_engine>();
    common_params & params = engine->params;
    params.model.path = model;
    params.mmproj.path = mmproj;
    params.embedding = true;                 // the audio helper reads the hidden states
    params.n_ctx = 4096;
    params.n_gpu_layers = gpu ? 999 : 0;
    params.mmproj_use_gpu = gpu;
    params.cpuparams.n_threads = threads > 0 ? threads : 4;
    params.cpuparams_batch.n_threads = params.cpuparams.n_threads;
    params.sampling.penalty_repeat = 1.05f;  // llama-tts defaults
    params.sampling.penalty_last_n = -1;
    params.warmup = false;

    engine->init = common_init_from_params(params);
    engine->model = engine->init ? engine->init->model() : nullptr;
    engine->lctx = engine->init ? engine->init->context() : nullptr;
    if (!engine->model || !engine->lctx) {
        error = "could not load the speech model " + model;
        return nullptr;
    }
    mtmd_context_params mparams = mtmd_context_params_default();
    mparams.use_gpu = gpu;
    mparams.n_threads = params.cpuparams.n_threads;
    mparams.warmup = false;
    engine->mctx.reset(mtmd_init_from_file(mmproj.c_str(), engine->model, mparams));
    if (!engine->mctx) {
        error = "could not load the speech decoder " + mmproj;
        return nullptr;
    }
    const mtmd_gen_audio_info info = mtmd_gen_audio_get_info(engine->mctx.get());
    if (info.type == MTMD_GEN_AUDIO_TYPE_NONE) {
        error = "this model does not generate speech";
        return nullptr;
    }
    engine->info.type = type_name(info.type);
    engine->info.variant = info.model_variant ? info.model_variant : "";
    engine->info.sample_rate = info.sample_rate;
    engine->info.channels = info.n_channels > 0 ? info.n_channels : 1;
    for (int32_t i = 0; i < info.n_voices; i++) {
        if (const char * name = mtmd_gen_audio_voice_name(engine->mctx.get(), i)) engine->info.voices.emplace_back(name);
    }
    engine->templates = common_chat_templates_init(engine->model, "");
    engine->gen.init(engine->lctx, engine->mctx.get());
    if (!engine->gen.valid()) {
        error = "the speech pipeline of this model cannot run in this context";
        return nullptr;
    }
    return engine.release();
}

void tts_engine_free(tts_engine * engine) {
    delete engine;
}

tts_engine_info tts_engine_get_info(const tts_engine * engine) {
    return engine->info;
}

bool tts_engine_generate(tts_engine * engine, const tts_request & request, const std::atomic<bool> * cancel,
                         std::vector<float> & pcm, int & sample_rate, int & channels, std::string & error) {
    auto cancelled = [&] { return cancel && cancel->load(); };
    mtmd_context * mctx = engine->mctx.get();
    llama_context * lctx = engine->lctx;
    pcm.clear();

    mtmd::bitmap_ptr speaker;
    if (!request.speaker_file.empty()) {
        auto wrapper = mtmd_helper_bitmap_init_from_file(mctx, request.speaker_file.c_str(), false, mtmd_helper_init_opt_default());
        if (!wrapper.bitmap) {
            error = "could not read the reference voice " + request.speaker_file;
            return false;
        }
        speaker.reset(wrapper.bitmap);
    }
    std::string voice = request.voice;
    if (!engine->info.voices.empty() && !speaker) {
        if (voice.empty()) voice = engine->info.voices.front();
        speaker.reset(mtmd_gen_audio_get_voice(mctx, voice.c_str()));
        if (!speaker) {
            error = "the model has no voice named " + voice;
            return false;
        }
    }

    std::string prompt;
    try {
        prompt = common_chat_get_tts_prompt(engine->templates.get(), request.text, request.lang, voice, [&](const std::string & word) {
            char buf[512];
            return mtmd_gen_audio_g2p(mctx, word.c_str(), buf, sizeof(buf)) > 0 ? std::string(buf) : std::string();
        });
    } catch (const std::exception & e) {
        error = std::string("could not prepare the text: ") + e.what();
        return false;
    }
    if (prompt.empty()) prompt = request.text;

    // Every request starts from an empty context and a fresh sampler, as the server does.
    llama_memory_clear(llama_get_memory(lctx), true);
    common_params_sampling sampling = engine->params.sampling;
    if (request.seed != 0xFFFFFFFFu) sampling.seed = request.seed;
    std::unique_ptr<common_sampler, decltype(&common_sampler_free)> sampler(
        common_sampler_init(engine->model, sampling), common_sampler_free);
    if (!sampler) {
        error = "could not create the sampler";
        return false;
    }

    mtmd_helper_gen_audio_inp inp = mtmd_helper_gen_audio_inp_default();
    inp.seq_id = 0;
    inp.prompt = prompt.c_str();
    inp.prompt_len = prompt.size();
    inp.speaker_ref = speaker.get();
    inp.speaker_ref_text = request.speaker_text.empty() ? nullptr : request.speaker_text.c_str();
    inp.lang = request.lang.c_str();
    inp.top_k = sampling.top_k;
    inp.top_p = sampling.top_p;
    inp.seed = sampling.seed;
    inp.out_type = MTMD_HELPER_GEN_AUDIO_OUTTYPE_PCM;
    if (request.temp >= 0.0f) inp.temp = request.temp;
    if (request.speed > 0.0f) inp.speed = request.speed;

    int32_t ret = engine->gen.set_input(&inp);
    if (ret == 2 && request.speed > 0.0f) {
        inp.speed = mtmd_helper_gen_audio_inp_default().speed; // this model keeps its own pace
        ret = engine->gen.set_input(&inp);
    }
    if (ret != 0) {
        error = "the model rejected this input";
        return false;
    }
    for (;;) {
        if (cancelled()) { error = "cancelled"; return false; }
        ret = engine->gen.step_prompt(llama_n_batch(lctx));
        if (ret < 0) { error = "prompt processing failed"; return false; }
        if (ret == 0) break;
    }

    auto sample = [&]() -> llama_token {
        llama_token token = common_sampler_sample(sampler.get(), lctx, -1);
        common_sampler_accept(sampler.get(), token, true);
        return token;
    };
    const int max_frames = engine->gen.max_frames(-1);
    llama_token sampled = sample();
    const float * h_state = llama_get_embeddings_ith(lctx, -1);
    bool stop = false;
    for (int frames = 0; !stop && (max_frames <= 0 || frames < max_frames); frames++) {
        if (cancelled()) { error = "cancelled"; return false; }
        const float * next = nullptr;
        if (engine->gen.step_gen(sampled, h_state, &next, &stop) != 0) {
            error = "speech generation failed";
            return false;
        }
        if (!next) break;
        h_state = next;
        sampled = sample();
    }
    if (cancelled()) { error = "cancelled"; return false; }

    int32_t rate = 0;
    const char * data = nullptr;
    size_t length = 0;
    int64_t samples = 0;
    if (engine->gen.get_output(&rate, &data, &length, &samples) != 0) {
        error = "could not decode the audio";
        return false;
    }
    sample_rate = rate > 0 ? rate : engine->info.sample_rate;
    channels = engine->info.channels;
    pcm.resize(length / sizeof(float));
    if (length) std::memcpy(pcm.data(), data, pcm.size() * sizeof(float));
    return true;
}
