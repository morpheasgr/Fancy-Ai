#include "tts_engine.h"

#include <android/log.h>
#include <jni.h>

#include <atomic>
#include <mutex>
#include <string>

namespace {

struct handle {
    tts_engine * engine = nullptr;
    std::atomic<bool> cancel{false};
    std::mutex busy;
};

std::string text(JNIEnv * env, jstring value) {
    if (!value) return {};
    const char * chars = env->GetStringUTFChars(value, nullptr);
    std::string result = chars ? chars : "";
    if (chars) env->ReleaseStringUTFChars(value, chars);
    return result;
}

void fail(JNIEnv * env, const std::string & message) {
    jclass type = env->FindClass(message == "cancelled" ? "java/util/concurrent/CancellationException" : "java/lang/IllegalStateException");
    env->ThrowNew(type, message.c_str());
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL Java_com_mrj_fancyai_voice_LlamaSpeech_nativeLoad(
        JNIEnv * env, jclass, jstring model, jstring mmproj, jint threads) {
    std::string error;
    tts_engine * engine = tts_engine_load(text(env, model), text(env, mmproj), threads, false, error);
    if (!engine) {
        __android_log_print(ANDROID_LOG_ERROR, "FancyTts", "%s", error.c_str());
        fail(env, error);
        return 0;
    }
    auto * result = new handle();
    result->engine = engine;
    return reinterpret_cast<jlong>(result);
}

JNIEXPORT jobjectArray JNICALL Java_com_mrj_fancyai_voice_LlamaSpeech_nativeInfo(JNIEnv * env, jclass, jlong pointer) {
    auto * h = reinterpret_cast<handle *>(pointer);
    tts_engine_info info = tts_engine_get_info(h->engine);
    jobjectArray result = env->NewObjectArray((jsize) (2 + info.voices.size()), env->FindClass("java/lang/String"), nullptr);
    env->SetObjectArrayElement(result, 0, env->NewStringUTF(info.type.c_str()));
    env->SetObjectArrayElement(result, 1, env->NewStringUTF(info.variant.c_str()));
    for (size_t i = 0; i < info.voices.size(); i++) {
        env->SetObjectArrayElement(result, (jsize) (2 + i), env->NewStringUTF(info.voices[i].c_str()));
    }
    return result;
}

// Returns mono float PCM; the sample rate goes into rateOut[0].
JNIEXPORT jfloatArray JNICALL Java_com_mrj_fancyai_voice_LlamaSpeech_nativeSpeak(
        JNIEnv * env, jclass, jlong pointer, jstring value, jstring lang, jstring voice,
        jstring speakerFile, jstring speakerText, jfloat speed, jintArray rateOut) {
    auto * h = reinterpret_cast<handle *>(pointer);
    std::lock_guard<std::mutex> lock(h->busy);
    h->cancel.store(false);
    tts_request request;
    request.text = text(env, value);
    request.lang = text(env, lang);
    request.voice = text(env, voice);
    request.speaker_file = text(env, speakerFile);
    request.speaker_text = text(env, speakerText);
    request.speed = speed;
    std::vector<float> pcm;
    int rate = 0, channels = 1;
    std::string error;
    if (!tts_engine_generate(h->engine, request, &h->cancel, pcm, rate, channels, error)) {
        fail(env, error);
        return nullptr;
    }
    if (channels > 1) {
        const size_t frames = pcm.size() / channels;
        for (size_t i = 0; i < frames; i++) {
            float sum = 0;
            for (int c = 0; c < channels; c++) sum += pcm[i * channels + c];
            pcm[i] = sum / channels;
        }
        pcm.resize(frames);
    }
    jint out = rate;
    env->SetIntArrayRegion(rateOut, 0, 1, &out);
    jfloatArray result = env->NewFloatArray((jsize) pcm.size());
    env->SetFloatArrayRegion(result, 0, (jsize) pcm.size(), pcm.data());
    return result;
}

JNIEXPORT void JNICALL Java_com_mrj_fancyai_voice_LlamaSpeech_nativeCancel(JNIEnv *, jclass, jlong pointer) {
    reinterpret_cast<handle *>(pointer)->cancel.store(true);
}

JNIEXPORT void JNICALL Java_com_mrj_fancyai_voice_LlamaSpeech_nativeFree(JNIEnv *, jclass, jlong pointer) {
    auto * h = reinterpret_cast<handle *>(pointer);
    h->cancel.store(true);
    {
        std::lock_guard<std::mutex> lock(h->busy);
        tts_engine_free(h->engine);
    }
    delete h;
}

} // extern "C"
