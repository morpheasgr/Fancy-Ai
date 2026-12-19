#include <android/asset_manager.h>
#include <android/asset_manager_jni.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <dirent.h>
#include <dlfcn.h>
#include <jni.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include "DitEngine.h"

#define LOG_TAG "DitDiffusionJni"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

std::mutex gEngineMutex;
std::mutex gCancelMutex;
void* gEngineHandle = nullptr;
const dit_engine_api* gEngineApi = nullptr;
dit_ctx* gDitCtx = nullptr;
const dit_engine_api* gActiveEngineApi = nullptr;
dit_ctx* gActiveDitCtx = nullptr;
std::atomic<bool> gCancelled{false};
std::string gLastError;
std::mutex gEngineDiagnosticLogMutex;
std::string gEngineDiagnosticLog;

int gModelKind = 0;

float distilledGuidanceForKind(int kind) {
    switch (kind) {
        case DIT_MODEL_FLUX2_KLEIN:
        case DIT_MODEL_FLUX1:
        case DIT_MODEL_Z_IMAGE:
        case DIT_MODEL_QWEN_IMAGE_2_1:
        case DIT_MODEL_MOSS:
        case DIT_MODEL_KREA2:
        case DIT_MODEL_ANIMA:
        default:
            return 3.5f;
    }
}

std::string readPathFile(const std::string& path) {
    std::string value;
    struct stat pathStat{};
    if (stat(path.c_str(), &pathStat) != 0 || !S_ISREG(pathStat.st_mode)) return value;
    if (FILE* f = fopen(path.c_str(), "r")) {
        char buffer[4096];
        if (fgets(buffer, sizeof(buffer), f)) {
            value = buffer;
            while (!value.empty() && (value.back() == '\n' || value.back() == '\r' || value.back() == ' ')) {
                value.pop_back();
            }
        }
        fclose(f);
    }
    return value;
}

bool hasMarker(const std::string& modelDir, const char* marker) {
    if (modelDir.empty() || !marker) return false;
    std::string path(modelDir);
    path += '/';
    path += marker;
    return access(path.c_str(), F_OK) == 0;
}

bool isAuxWeight(const std::string& name) {
    if (name == "." || name == ".." || name == "vae.safetensors" ||
        name == "ae.safetensors" || name == "llm.gguf") {
        return true;
    }
    std::string lower = name;
    std::transform(lower.begin(), lower.end(), lower.begin(), ::tolower);
    return lower.find("clip") != std::string::npos ||
        lower.find("text_encoder") != std::string::npos ||
        lower.find("t5xxl") != std::string::npos ||
        lower.find("t5-v1") != std::string::npos ||
        lower.find("t5") == 0 ||
        lower.find("tae") == 0 ||
        lower.find("vae") != std::string::npos ||
        lower.find("tokenizer") != std::string::npos ||
        lower.find("qwen3") != std::string::npos ||
        lower.find("qwen_3_06b") != std::string::npos ||
        lower.find("mmproj") != std::string::npos ||
        lower.find("vision") != std::string::npos;
}

bool isEncoderWeight(const std::string& name) {
    std::string lower = name;
    std::transform(lower.begin(), lower.end(), lower.begin(), ::tolower);
    return lower.find("llm") != std::string::npos ||
        lower.find("clip") != std::string::npos ||
        lower.find("text_encoder") != std::string::npos ||
        lower.find("t5xxl") != std::string::npos ||
        lower.find("t5-v1") != std::string::npos ||
        lower.find("t5") == 0 ||
        lower.find("qwen3") != std::string::npos ||
        lower.find("qwen_3_06b") != std::string::npos;
}

bool isVisionWeight(const std::string& name) {
    std::string lower = name;
    std::transform(lower.begin(), lower.end(), lower.begin(), ::tolower);
    return lower.find("mmproj") != std::string::npos ||
        lower.find("vision") != std::string::npos;
}

bool hasWeightExtension(const std::string& name) {
    return (name.size() > 5 && name.rfind(".gguf") == name.size() - 5) ||
        (name.size() > 12 && name.rfind(".safetensors") == name.size() - 12);
}

std::string findModelEncoder(const std::string& modelDir) {
    if (modelDir.empty()) return {};
    DIR* dir = opendir(modelDir.c_str());
    if (!dir) return {};
    std::string found;
    struct dirent* entry = nullptr;
    while ((entry = readdir(dir)) != nullptr) {
        const std::string name(entry->d_name);
        if (hasWeightExtension(name) && isEncoderWeight(name)) {
            found = modelDir;
            found += '/';
            found += name;
            break;
        }
    }
    closedir(dir);
    return found;
}

std::string findVisionModel(const std::string& dirPath) {
    if (dirPath.empty()) return {};
    DIR* dir = opendir(dirPath.c_str());
    if (!dir) return {};
    std::string found;
    struct dirent* entry = nullptr;
    while ((entry = readdir(dir)) != nullptr) {
        const std::string name(entry->d_name);
        if (hasWeightExtension(name) && isVisionWeight(name)) {
            found = dirPath;
            found += '/';
            found += name;
            break;
        }
    }
    closedir(dir);
    return found;
}

float gVideoMoeBoundary = 0.0f;

void onDitEngineLog(int level, const char* text, void* /* user_data */) {
    if (!text) return;
    if (level >= 4) {
        LOGE("[DitEngine] %s", text);
    } else if (level == 3) {
        LOGW("[DitEngine] %s", text);
    } else {
        LOGI("[DitEngine] %s", text);
    }
    std::string message(text);
    std::replace(message.begin(), message.end(), '\n', ' ');
    std::replace(message.begin(), message.end(), '\r', ' ');
    if (!message.empty()) {
        std::lock_guard<std::mutex> lock(gEngineDiagnosticLogMutex);
        if (!gEngineDiagnosticLog.empty()) gEngineDiagnosticLog += " | ";
        gEngineDiagnosticLog += message;
    }
}

struct ProgressBridgeContext {
    JNIEnv* env;
    jobject callback;
    jmethodID onProgressMethod;
    int expectedTotalSteps;
    jobject previewCallback;
    jmethodID onPreviewMethod;
    // Video models run more than one sampling pass (e.g. Wan 2.2 A14B experts),
    // each reporting its own step total.
    bool acceptAnyTotal = false;
};

bool progressBridge(int step, int totalSteps, float /* stepSeconds */, void* userData) {
    if (gCancelled.load()) {
        return false;
    }
    auto* ctx = static_cast<ProgressBridgeContext*>(userData);
    if (!ctx || !ctx->callback || !ctx->onProgressMethod) {
        return true;
    }
    if (totalSteps > 0 && !ctx->acceptAnyTotal && totalSteps != ctx->expectedTotalSteps) {
        return !gCancelled.load();
    }

    const int total = (totalSteps > 0) ? totalSteps : ctx->expectedTotalSteps;
    const int percent = (total > 0) ? std::min(100, std::max(0, step * 100 / total)) : 0;
    LOGI("DiT Progress: step=%d/%d percent=%d%%", step, total, percent);

    ctx->env->CallVoidMethod(ctx->callback, ctx->onProgressMethod, static_cast<jint>(percent));
    if (ctx->env->ExceptionCheck()) {
        ctx->env->ExceptionClear();
    }

    return !gCancelled.load();
}

void previewBridge(int /* step */, const uint8_t* rgb, int width, int height, void* userData) {
    auto* ctx = static_cast<ProgressBridgeContext*>(userData);
    if (gCancelled.load() || !ctx || !ctx->previewCallback || !ctx->onPreviewMethod ||
        !rgb || width <= 0 || height <= 0) {
        return;
    }

    constexpr int kMinPreviewEdge = 256;
    constexpr int kMaxPreviewEdge = 384;
    const int maxDim = std::max(width, height);
    const auto maxDimF = static_cast<float>(maxDim);
    const float scale = (maxDim < kMinPreviewEdge)
        ? (static_cast<float>(kMinPreviewEdge) / maxDimF)
        : std::min(1.0f, static_cast<float>(kMaxPreviewEdge) / maxDimF);
    const int previewWidth = std::max(1, static_cast<int>(static_cast<float>(width) * scale));
    const int previewHeight = std::max(1, static_cast<int>(static_cast<float>(height) * scale));
    JNIEnv* env = ctx->env;
    jclass bitmapClass = env->FindClass("android/graphics/Bitmap");
    jclass configClass = env->FindClass("android/graphics/Bitmap$Config");
    if (!bitmapClass || !configClass) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        if (configClass) env->DeleteLocalRef(configClass);
        if (bitmapClass) env->DeleteLocalRef(bitmapClass);
        return;
    }
    jfieldID configField = env->GetStaticFieldID(
        configClass, "ARGB_8888", "Landroid/graphics/Bitmap$Config;");
    jmethodID createBitmap = env->GetStaticMethodID(
        bitmapClass, "createBitmap",
        "(IILandroid/graphics/Bitmap$Config;)Landroid/graphics/Bitmap;");
    if (!configField || !createBitmap || env->ExceptionCheck()) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(configClass);
        env->DeleteLocalRef(bitmapClass);
        return;
    }
    jobject config = env->GetStaticObjectField(configClass, configField);
    jobject bitmap = config
        ? env->CallStaticObjectMethod(bitmapClass, createBitmap, previewWidth, previewHeight, config)
        : nullptr;
    if (!bitmap || env->ExceptionCheck()) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        if (bitmap) env->DeleteLocalRef(bitmap);
        if (config) env->DeleteLocalRef(config);
        env->DeleteLocalRef(configClass);
        env->DeleteLocalRef(bitmapClass);
        return;
    }

    AndroidBitmapInfo info{};
    void* pixels = nullptr;
    const bool bitmapReady =
        AndroidBitmap_getInfo(env, bitmap, &info) == ANDROID_BITMAP_RESULT_SUCCESS &&
        info.format == ANDROID_BITMAP_FORMAT_RGBA_8888;
    const bool pixelsLocked = bitmapReady &&
        AndroidBitmap_lockPixels(env, bitmap, &pixels) == ANDROID_BITMAP_RESULT_SUCCESS;
    if (pixelsLocked && pixels) {
        for (int y = 0; y < previewHeight; ++y) {
            const float gy = (previewHeight > 1)
                ? (static_cast<float>(y) * static_cast<float>(height - 1) / static_cast<float>(previewHeight - 1))
                : 0.0f;
            const int y0 = std::clamp(static_cast<int>(gy), 0, height - 1);
            const int y1 = std::min(y0 + 1, height - 1);
            const float wy = gy - static_cast<float>(y0);
            auto* dst = static_cast<uint8_t*>(pixels) + static_cast<size_t>(y) * info.stride;
            for (int x = 0; x < previewWidth; ++x) {
                const float gx = (previewWidth > 1)
                    ? (static_cast<float>(x) * static_cast<float>(width - 1) / static_cast<float>(previewWidth - 1))
                    : 0.0f;
                const int x0 = std::clamp(static_cast<int>(gx), 0, width - 1);
                const int x1 = std::min(x0 + 1, width - 1);
                const float wx = gx - static_cast<float>(x0);
                const auto idx00 = (static_cast<size_t>(y0) * width + x0) * 3;
                const auto idx01 = (static_cast<size_t>(y0) * width + x1) * 3;
                const auto idx10 = (static_cast<size_t>(y1) * width + x0) * 3;
                const auto idx11 = (static_cast<size_t>(y1) * width + x1) * 3;
                for (int ch = 0; ch < 3; ++ch) {
                    const float top = static_cast<float>(rgb[idx00 + ch]) * (1.0f - wx) +
                                      static_cast<float>(rgb[idx01 + ch]) * wx;
                    const float bot = static_cast<float>(rgb[idx10 + ch]) * (1.0f - wx) +
                                      static_cast<float>(rgb[idx11 + ch]) * wx;
                    const float val = top * (1.0f - wy) + bot * wy;
                    dst[x * 4 + ch] = static_cast<uint8_t>(std::clamp<long>(std::lround(val), 0L, 255L));
                }
                dst[x * 4 + 3] = 255;
            }
        }
        env->CallVoidMethod(ctx->previewCallback, ctx->onPreviewMethod, bitmap);
    }
    if (pixelsLocked) AndroidBitmap_unlockPixels(env, bitmap);
    if (env->ExceptionCheck()) env->ExceptionClear();
    env->DeleteLocalRef(bitmap);
    env->DeleteLocalRef(config);
    env->DeleteLocalRef(configClass);
    env->DeleteLocalRef(bitmapClass);
}

bool copyBitmapToRgb(JNIEnv* env, jobject bitmap, std::vector<uint8_t>& outRgb, int& width, int& height) {
    AndroidBitmapInfo info{};
    if (!bitmap ||
        AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        return false;
    }
    width = static_cast<int>(info.width);
    height = static_cast<int>(info.height);
    if (width <= 0 || height <= 0) {
        return false;
    }
    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels) {
        return false;
    }
    outRgb.resize(static_cast<size_t>(width) * height * 3);
    for (int y = 0; y < height; ++y) {
        const auto* srcRow = static_cast<const uint8_t*>(pixels) + static_cast<size_t>(y) * info.stride;
        auto* dstRow = outRgb.data() + static_cast<size_t>(y) * width * 3;
        for (int x = 0; x < width; ++x) {
            dstRow[x * 3 + 0] = srcRow[x * 4 + 0];
            dstRow[x * 3 + 1] = srcRow[x * 4 + 1];
            dstRow[x * 3 + 2] = srcRow[x * 4 + 2];
        }
    }
    AndroidBitmap_unlockPixels(env, bitmap);
    return true;
}

bool copyBitmapToMask(JNIEnv* env, jobject bitmap, std::vector<uint8_t>& outMask, int& width, int& height) {
    AndroidBitmapInfo info{};
    if (!bitmap ||
        AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        return false;
    }
    width = static_cast<int>(info.width);
    height = static_cast<int>(info.height);
    if (width <= 0 || height <= 0) {
        return false;
    }
    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels) {
        return false;
    }
    outMask.resize(static_cast<size_t>(width) * height);
    for (int y = 0; y < height; ++y) {
        const auto* srcRow = static_cast<const uint8_t*>(pixels) + static_cast<size_t>(y) * info.stride;
        auto* dstRow = outMask.data() + static_cast<size_t>(y) * width;
        for (int x = 0; x < width; ++x) {
            const uint8_t r = srcRow[x * 4 + 0];
            const uint8_t g = srcRow[x * 4 + 1];
            const uint8_t b = srcRow[x * 4 + 2];
            const uint8_t a = srcRow[x * 4 + 3];
            dstRow[x] = (a < 255) ? a : static_cast<uint8_t>((static_cast<int>(r) * 299 + static_cast<int>(g) * 587 + static_cast<int>(b) * 114) / 1000);
        }
    }
    AndroidBitmap_unlockPixels(env, bitmap);
    return true;
}

bool copyRgbToBitmap(JNIEnv* env, jobject bitmap, const uint8_t* rgb, int width, int height, int channels = 3) {
    AndroidBitmapInfo info{};
    if (!bitmap || !rgb ||
        AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
        static_cast<int>(info.width) != width || static_cast<int>(info.height) != height) {
        return false;
    }
    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels) {
        return false;
    }
    for (int y = 0; y < height; ++y) {
        const auto* srcRow = rgb + static_cast<size_t>(y) * width * channels;
        auto* dstRow = static_cast<uint8_t*>(pixels) + static_cast<size_t>(y) * info.stride;
        if (channels == 4) {
            std::memcpy(dstRow, srcRow, static_cast<size_t>(width) * 4);
        } else {
            for (int x = 0; x < width; ++x) {
                dstRow[x * 4 + 0] = srcRow[x * 3 + 0];
                dstRow[x * 4 + 1] = srcRow[x * 3 + 1];
                dstRow[x * 4 + 2] = srcRow[x * 3 + 2];
                dstRow[x * 4 + 3] = 255;
            }
        }
    }
    AndroidBitmap_unlockPixels(env, bitmap);
    return true;
}

void unloadEngineLocked() {
    if (gDitCtx && gEngineApi) {
        gEngineApi->destroy(gDitCtx);
        gDitCtx = nullptr;
    }
    gModelKind = 0;
    if (gEngineHandle) {
        dlclose(gEngineHandle);
        gEngineHandle = nullptr;
        gEngineApi = nullptr;
    }
}

void ensureDspSkeletons(JNIEnv* env, jobject application, const std::string& dspDir) {
    if (dspDir.empty() || !application) return;

    mkdir(dspDir.c_str(), 0755);

    const std::vector<std::string> skelFiles = {
        "libggml-htp-v73.so",
        "libggml-htp-v75.so",
        "libggml-htp-v79.so",
        "libggml-htp-v81.so",
        "libggml-htp-v85.so"
    };

    jclass contextClass = env->GetObjectClass(application);
    if (!contextClass) return;
    jmethodID getAssetsMethod = env->GetMethodID(contextClass, "getAssets", "()Landroid/content/res/AssetManager;");
    if (!getAssetsMethod) return;

    jobject assetManagerObj = env->CallObjectMethod(application, getAssetsMethod);
    if (!assetManagerObj) return;

    AAssetManager* mgr = AAssetManager_fromJava(env, assetManagerObj);
    if (!mgr) return;

    for (const auto& fileName : skelFiles) {
        std::string destPath(dspDir);
        destPath += '/';
        destPath += fileName;
        if (access(destPath.c_str(), F_OK) == 0) {
            continue;
        }

        const std::string assetPath = "ditlibs/" + fileName;
        AAsset* asset = AAssetManager_open(mgr, assetPath.c_str(), AASSET_MODE_BUFFER);
        if (!asset) {
            LOGW("DSP asset %s not found in APK", assetPath.c_str());
            continue;
        }

        const void* buffer = AAsset_getBuffer(asset);
        const off_t length = AAsset_getLength(asset);
        if (buffer && length > 0) {
            FILE* fp = fopen(destPath.c_str(), "wb");
            if (fp) {
                fwrite(buffer, 1, static_cast<size_t>(length), fp);
                fclose(fp);
                chmod(destPath.c_str(), 0755);
                LOGI("Extracted DSP skeleton to %s (%ld bytes)", destPath.c_str(), static_cast<long>(length));
            }
        }
        AAsset_close(asset);
    }
}

}  // namespace

namespace {

bool writeAll(FILE* file, const void* data, size_t bytes) {
    return bytes == 0 || fwrite(data, 1, bytes, file) == bytes;
}

std::string jstringOrEmpty(JNIEnv* env, jstring value) {
    if (!value) return {};
    const char* chars = env->GetStringUTFChars(value, nullptr);
    std::string out = chars ? chars : "";
    if (chars) env->ReleaseStringUTFChars(value, chars);
    return out;
}

}  // namespace

extern "C" {

JNIEXPORT jint JNICALL
Java_com_mrj_fancyai_sd_DitDiffusion_nativeAbiVersion(JNIEnv* /* env */, jobject /* thiz */) {
    return DIT_ENGINE_ABI_VERSION;
}

JNIEXPORT void JNICALL
Java_com_mrj_fancyai_sd_DitDiffusion_nativeCancel(JNIEnv* /* env */, jobject /* thiz */) {
    gCancelled.store(true);
    std::lock_guard<std::mutex> cancelLock(gCancelMutex);
    if (gActiveEngineApi && gActiveEngineApi->cancel) {
        gActiveEngineApi->cancel(gActiveDitCtx);
    }
}

JNIEXPORT jstring JNICALL
Java_com_mrj_fancyai_sd_DitDiffusion_nativeLastError(JNIEnv* env, jobject /* thiz */) {
    std::lock_guard<std::mutex> lock(gEngineMutex);
    return env->NewStringUTF(gLastError.c_str());
}

JNIEXPORT jboolean JNICALL
Java_com_mrj_fancyai_sd_DitDiffusion_nativeWasCancelled(JNIEnv* /* env */, jobject /* thiz */) {
    return gCancelled.load() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_mrj_fancyai_sd_DitDiffusion_nativeUnload(JNIEnv* /* env */, jobject /* thiz */) {
    std::lock_guard<std::mutex> lock(gEngineMutex);
    unloadEngineLocked();
}

JNIEXPORT jboolean JNICALL
Java_com_mrj_fancyai_sd_DitDiffusion_nativeLoad(
    JNIEnv* env,
    jobject /* thiz */,
    jobject application,
    jstring modelDirStr,
    jstring nativeLibDirStr,
    jstring dspDirStr,
    jstring sharedDirStr,
    jstring backendSpecStr,
    jint kindInt,
    jint threads) {
    std::lock_guard<std::mutex> lock(gEngineMutex);

    unloadEngineLocked();
    gLastError.clear();
    gCancelled.store(false);
    {
        std::lock_guard<std::mutex> logLock(gEngineDiagnosticLogMutex);
        gEngineDiagnosticLog.clear();
    }

    const char* rawNativeLibDir = nativeLibDirStr ? env->GetStringUTFChars(nativeLibDirStr, nullptr) : nullptr;
    const char* rawDspDir = dspDirStr ? env->GetStringUTFChars(dspDirStr, nullptr) : nullptr;
    const char* rawBackendSpec = backendSpecStr ? env->GetStringUTFChars(backendSpecStr, nullptr) : nullptr;
    const std::string nativeLibDir = rawNativeLibDir ? rawNativeLibDir : "";
    const std::string dspDir = rawDspDir ? rawDspDir : "";
    const std::string backendSpec = rawBackendSpec ? rawBackendSpec : "";
    if (rawNativeLibDir) env->ReleaseStringUTFChars(nativeLibDirStr, rawNativeLibDir);
    if (rawDspDir) env->ReleaseStringUTFChars(dspDirStr, rawDspDir);
    if (rawBackendSpec) env->ReleaseStringUTFChars(backendSpecStr, rawBackendSpec);

    if (!dspDir.empty()) {
        ensureDspSkeletons(env, application, dspDir);
        std::string newPath = dspDir + ";" + nativeLibDir + ";/system/lib/rfsa/adsp;/vendor/lib/rfsa/adsp;/dsp";
        const char* currentAdsp = getenv("ADSP_LIBRARY_PATH");
        if (currentAdsp && currentAdsp[0] != '\0') {
            newPath += ';';
            newPath += currentAdsp;
        }
        setenv("ADSP_LIBRARY_PATH", newPath.c_str(), 1);
        LOGI("Configured ADSP_LIBRARY_PATH: %s", newPath.c_str());
    }

    std::string enginePath = nativeLibDir.empty() ? "libdit_engine.so" : (nativeLibDir + "/libdit_engine.so");
    gEngineHandle = dlopen(enginePath.c_str(), RTLD_NOW | RTLD_LOCAL);
    std::string enginePathError;
    if (!gEngineHandle) {
        const char* err = dlerror();
        enginePathError = err ? err : "unknown error";
        LOGE("Failed to dlopen %s: %s", enginePath.c_str(), enginePathError.c_str());
        gEngineHandle = dlopen("libdit_engine.so", RTLD_NOW | RTLD_LOCAL);
    }
    if (!gEngineHandle) {
        const char* err = dlerror();
        const char* detail = err ? err : "unknown error";
        LOGE("Failed to dlopen libdit_engine.so by soname: %s", detail);
        gLastError = "Failed to dlopen libdit_engine.so; path=" + enginePath +
            " error=" + enginePathError + "; soname error=" + detail;
        return JNI_FALSE;
    }

    auto getApiFn = reinterpret_cast<dit_engine_get_api_fn>(dlsym(gEngineHandle, DIT_ENGINE_ENTRY_SYMBOL));
    if (!getApiFn) {
        LOGE("Entry symbol %s not found in engine library", DIT_ENGINE_ENTRY_SYMBOL);
        gLastError = "Engine entry symbol not found";
        unloadEngineLocked();
        return JNI_FALSE;
    }

    gEngineApi = getApiFn(DIT_ENGINE_ABI_VERSION);
    if (!gEngineApi || gEngineApi->abi_version != DIT_ENGINE_ABI_VERSION) {
        LOGE("Engine API ABI mismatch (requested %d)", DIT_ENGINE_ABI_VERSION);
        gLastError = "Engine API ABI mismatch";
        unloadEngineLocked();
        return JNI_FALSE;
    }

    if (gEngineApi->set_log_callback) {
        gEngineApi->set_log_callback(onDitEngineLog, nullptr);
    }

    const char* rawModelDir = modelDirStr ? env->GetStringUTFChars(modelDirStr, nullptr) : nullptr;
    const char* rawSharedDir = sharedDirStr ? env->GetStringUTFChars(sharedDirStr, nullptr) : nullptr;
    const std::string modelDir = rawModelDir ? rawModelDir : "";
    const std::string sharedDir = rawSharedDir ? rawSharedDir : "";
    if (rawModelDir) env->ReleaseStringUTFChars(modelDirStr, rawModelDir);
    if (rawSharedDir) env->ReleaseStringUTFChars(sharedDirStr, rawSharedDir);

    std::string diffModelPath;
    struct stat st{};
    if (!modelDir.empty() && stat(modelDir.c_str(), &st) == 0 && S_ISREG(st.st_mode)) {
        diffModelPath = modelDir;
    } else if (!modelDir.empty()) {
        std::string linkTarget;
        {
            const std::string linkPath = modelDir + "/.link";
            struct stat linkStat{};
            if (stat(linkPath.c_str(), &linkStat) == 0 && S_ISREG(linkStat.st_mode)) {
                if (FILE* lf = fopen(linkPath.c_str(), "r")) {
                    char target[4096];
                    if (fgets(target, sizeof(target), lf)) {
                        linkTarget = target;
                        while (!linkTarget.empty() && (linkTarget.back() == '\n' || linkTarget.back() == '\r' || linkTarget.back() == ' ')) {
                            linkTarget.pop_back();
                        }
                    }
                    fclose(lf);
                }
            }
        }
        struct stat linkTargetStat{};
        if (!linkTarget.empty() && stat(linkTarget.c_str(), &linkTargetStat) == 0 && S_ISREG(linkTargetStat.st_mode)) {
            diffModelPath = linkTarget;
        } else {
            DIR* dir = opendir(modelDir.c_str());
            if (dir) {
                struct dirent* entry = nullptr;
                while ((entry = readdir(dir)) != nullptr) {
                    const std::string name(entry->d_name);
                    if (!hasWeightExtension(name) || isAuxWeight(name)) {
                        continue;
                    }
                    diffModelPath = modelDir;
                    diffModelPath += '/';
                    diffModelPath += name;
                    break;
                }
                closedir(dir);
            }
        }
    }

    const auto modelKind = static_cast<dit_model_kind>(kindInt);

    // A model linked as a whole folder (e.g. another app's model folder) brings its own
    // text encoder, VAE, tokenizer and vision projector; they win over the shared copies.
    std::string linkDir;
    if (!modelDir.empty()) {
        linkDir = readPathFile(modelDir + "/.linkdir");
        struct stat linkDirStat{};
        if (!linkDir.empty() && (stat(linkDir.c_str(), &linkDirStat) != 0 || !S_ISDIR(linkDirStat.st_mode))) {
            LOGE("Linked model folder is not readable: %s", linkDir.c_str());
            linkDir.clear();
        }
    }
    auto inLinkDir = [&linkDir](const char* name) -> std::string {
        return linkDir.empty() ? std::string() : linkDir + "/" + name;
    };
    std::string linkEncoder;
    if (!linkDir.empty()) {
        linkEncoder = inLinkDir("llm.gguf");
        if (access(linkEncoder.c_str(), F_OK) != 0) {
            linkEncoder = findModelEncoder(linkDir);
            if (!linkEncoder.empty() && isVisionWeight(linkEncoder.substr(linkEncoder.find_last_of('/') + 1))) {
                linkEncoder.clear();
            }
        }
    }

    std::string qwenDir;
    if (!sharedDir.empty()) {
        size_t lastSlash = sharedDir.find_last_of('/');
        if (lastSlash != std::string::npos) {
            qwenDir = sharedDir.substr(0, lastSlash) + "/qwen_components";
        }
    }

    std::string mossDir;
    if (!sharedDir.empty()) {
        size_t sharedSlash = sharedDir.find_last_of('/');
        if (sharedSlash != std::string::npos) {
            mossDir = sharedDir.substr(0, sharedSlash) + "/moss_components";
        }
    }

    std::string kreaDir;
    if (!sharedDir.empty()) {
        size_t sharedSlash = sharedDir.find_last_of('/');
        if (sharedSlash != std::string::npos) {
            kreaDir = sharedDir.substr(0, sharedSlash) + "/krea_components";
        }
    }

    std::string chromaDir;
    if (!sharedDir.empty()) {
        size_t sharedSlash = sharedDir.find_last_of('/');
        if (sharedSlash != std::string::npos) {
            chromaDir = sharedDir.substr(0, sharedSlash) + "/chroma_components";
        }
    }

    std::string animaDir;
    if (!sharedDir.empty()) {
        size_t sharedSlash = sharedDir.find_last_of('/');
        if (sharedSlash != std::string::npos) {
            animaDir = sharedDir.substr(0, sharedSlash) + "/anima_components";
        }
    }

    std::string llmPath;
    std::vector<std::string> llmCandidates;
    if (modelKind == DIT_MODEL_MOSS) {
        llmCandidates = {
            findModelEncoder(modelDir),
            mossDir + "/Qwen3.5-9B-Q4_0.gguf",
        };
        const std::string linkTokenizer = inLinkDir("tokenizer.json");
        const std::string ownTokenizer = modelDir + "/tokenizer.json";
        const std::string sharedTokenizer = mossDir + "/tokenizer.json";
        if (!linkTokenizer.empty() && access(linkTokenizer.c_str(), F_OK) == 0) {
            setenv("SD_QWEN35_TOKENIZER", linkTokenizer.c_str(), 1);
        } else if (access(ownTokenizer.c_str(), F_OK) == 0) {
            setenv("SD_QWEN35_TOKENIZER", ownTokenizer.c_str(), 1);
        } else if (access(sharedTokenizer.c_str(), F_OK) == 0) {
            setenv("SD_QWEN35_TOKENIZER", sharedTokenizer.c_str(), 1);
        }
    } else if (modelKind == DIT_MODEL_FLUX1 || modelKind == DIT_MODEL_SD15 || modelKind == DIT_MODEL_SDXL) {
        llmCandidates = {};
    } else if (modelKind == DIT_MODEL_KREA2) {
        llmCandidates = {
            modelDir + "/Qwen_Qwen3-VL-4B-Instruct-Q4_0.gguf",
            kreaDir + "/Qwen_Qwen3-VL-4B-Instruct-Q4_0.gguf",
        };
    } else if (modelKind == DIT_MODEL_ANIMA) {
        llmCandidates = {
            findModelEncoder(modelDir),
            modelDir + "/qwen_3_06b_base.safetensors",
            animaDir + "/qwen_3_06b_base.safetensors",
        };
    } else if (modelKind == DIT_MODEL_IDEOGRAM4) {
        // Ideogram 4 reads 13 hidden layers of Qwen3-VL-8B: the Qwen components' encoder.
        llmCandidates = {
            findModelEncoder(modelDir),
            modelDir + "/Qwen_Qwen3-VL-8B-Instruct-Q4_0.gguf",
            qwenDir + "/Qwen_Qwen3-VL-8B-Instruct-Q4_0.gguf",
        };
    } else if (modelKind == DIT_MODEL_H3_IMAGE) {
        // Qwen3-VL 4B read through ClipProj: the uncensored fine-tune MiniMax H3 video shares
        // (video_models/.encoders), else one in the folder, else Krea 2's.
        std::string unredacted;
        if (!sharedDir.empty()) {
            const size_t slash = sharedDir.find_last_of('/');
            if (slash != std::string::npos) {
                unredacted = sharedDir.substr(0, slash) + "/video_models/.encoders/qwen3-vl-4b-unredacted.gguf";
            }
        }
        llmCandidates = {
            modelDir + "/llm.gguf",
            unredacted,
            modelDir + "/Qwen_Qwen3-VL-4B-Instruct-Q4_0.gguf",
            kreaDir + "/Qwen_Qwen3-VL-4B-Instruct-Q4_0.gguf",
        };
        std::string adapter;
        for (const std::string& dirPath : {linkDir, modelDir}) {
            if (dirPath.empty() || !adapter.empty()) continue;
            if (DIR* dir = opendir(dirPath.c_str())) {
                while (struct dirent* entry = readdir(dir)) {
                    std::string lower(entry->d_name);
                    std::transform(lower.begin(), lower.end(), lower.begin(), ::tolower);
                    if (lower.find("clipproj") != std::string::npos && hasWeightExtension(lower)) {
                        adapter = dirPath + "/" + entry->d_name;
                        break;
                    }
                }
                closedir(dir);
            }
        }
        if (adapter.empty()) {
            gLastError = "MiniMax H3 Image needs clipproj.safetensors in its folder";
            LOGE("%s", gLastError.c_str());
            unloadEngineLocked();
            return JNI_FALSE;
        }
        setenv("FANCY_H3_TEXT_ADAPTER", adapter.c_str(), 1);
    } else if (modelKind == DIT_MODEL_QWEN_IMAGE_2_1) {
        llmCandidates = {
            modelDir + "/Qwen_Qwen3-VL-8B-Instruct-Q4_0.gguf",
            qwenDir + "/Qwen_Qwen3-VL-8B-Instruct-Q4_0.gguf",
        };
    } else if (modelKind == DIT_MODEL_FLUX2_KLEIN && hasMarker(modelDir, "KLEIN9B")) {
        llmCandidates = {
            findModelEncoder(modelDir),
            qwenDir + "/Qwen_Qwen3-8B-Q4_0.gguf",
        };
    } else if (modelKind == DIT_MODEL_FLUX2_KLEIN && hasMarker(modelDir, "KLEIN3")) {
        llmCandidates = {
            findModelEncoder(modelDir),
            kreaDir + "/Qwen_Qwen3-VL-4B-Instruct-Q4_0.gguf",
        };
    } else {
        llmCandidates = {
            findModelEncoder(modelDir),
            modelDir + "/llm.gguf",
            sharedDir + "/llm.gguf",
        };
    }
    if (!linkEncoder.empty() && !llmCandidates.empty()) {
        llmCandidates.insert(llmCandidates.begin(), linkEncoder);
    }
    for (const auto& candidate : llmCandidates) {
        if (!candidate.empty() && access(candidate.c_str(), F_OK) == 0) {
            llmPath = candidate;
            break;
        }
    }

    std::string t5Path;
    std::string clipPath;
    if (modelKind == DIT_MODEL_FLUX1) {
        const std::vector<std::string> t5Candidates = {
            linkEncoder.empty() || linkEncoder.find("clip") != std::string::npos ? std::string() : linkEncoder,
            findModelEncoder(modelDir),
            modelDir + "/t5-v1_1-xxl-encoder-Q4_0.gguf",
            chromaDir + "/t5-v1_1-xxl-encoder-Q4_0.gguf",
        };
        for (const auto& candidate : t5Candidates) {
            if (!candidate.empty() && access(candidate.c_str(), F_OK) == 0) {
                t5Path = candidate;
                break;
            }
        }
        const std::vector<std::string> clipCandidates = {
            inLinkDir("clip_l.safetensors"),
            modelDir + "/clip_l.safetensors",
            chromaDir + "/clip_l.safetensors",
        };
        for (const auto& candidate : clipCandidates) {
            if (!candidate.empty() && access(candidate.c_str(), F_OK) == 0) {
                clipPath = candidate;
                break;
            }
        }
    }

    const char* primaryVae = (modelKind == DIT_MODEL_Z_IMAGE) ? "ae.safetensors" : "vae.safetensors";
    const char* secondaryVae = (modelKind == DIT_MODEL_Z_IMAGE) ? "vae.safetensors" : "ae.safetensors";
    if (modelKind == DIT_MODEL_FLUX1) {
        primaryVae = "ae.safetensors";
        secondaryVae = "vae.safetensors";
    }

    std::string vaePath;
    std::vector<std::string> vaeCandidates;
    if (modelKind == DIT_MODEL_QWEN_IMAGE_2_1) {
        vaeCandidates = {
            modelDir + "/qwen_image_2.1_vae_bf16.safetensors",
            qwenDir + "/qwen_image_2.1_vae_bf16.safetensors",
        };
    } else if (modelKind == DIT_MODEL_KREA2) {
        vaeCandidates = {
            modelDir + "/qwen_image_vae.safetensors",
            kreaDir + "/qwen_image_vae.safetensors",
        };
    } else if (modelKind == DIT_MODEL_IDEOGRAM4) {
        // The FLUX.2 VAE: the DiT base suite's, else the MOSS components' copy.
        vaeCandidates = {
            modelDir + "/vae.safetensors",
            sharedDir + "/vae.safetensors",
            mossDir + "/flux2-vae.safetensors",
        };
    } else if (modelKind == DIT_MODEL_H3_IMAGE) {
        vaeCandidates = {
            modelDir + "/vae.safetensors",
            modelDir + "/minimax_h3_image_vae_fp16.safetensors",
        };
    } else if (modelKind == DIT_MODEL_MOSS) {
        vaeCandidates = {
            modelDir + "/flux2-vae.safetensors",
            mossDir + "/flux2-vae.safetensors",
        };
    } else if (modelKind == DIT_MODEL_ANIMA) {
        vaeCandidates = {
            modelDir + "/qwen_image_vae.safetensors",
            animaDir + "/qwen_image_vae.safetensors",
        };
    } else if (modelKind == DIT_MODEL_FLUX1) {
        vaeCandidates = {
            modelDir + "/flux1_ae.safetensors",
            chromaDir + "/flux1_ae.safetensors",
            modelDir + "/ae.safetensors",
            chromaDir + "/ae.safetensors",
            sharedDir + "/ae.safetensors",
        };
    } else if (modelKind == DIT_MODEL_SD15 || modelKind == DIT_MODEL_SDXL) {
        vaeCandidates = {
            modelDir + "/vae.safetensors",
            modelDir + "/vae.pt",
        };
    } else {
        vaeCandidates = {
            modelDir + "/" + primaryVae,
            sharedDir + "/" + primaryVae,
            modelDir + "/" + secondaryVae,
            sharedDir + "/" + secondaryVae,
        };
    }
    if (!linkDir.empty()) {
        vaeCandidates.insert(vaeCandidates.begin(), {inLinkDir(primaryVae), inLinkDir(secondaryVae)});
    }
    for (const auto& candidate : vaeCandidates) {
        if (!candidate.empty() && access(candidate.c_str(), F_OK) == 0) {
            vaePath = candidate;
            break;
        }
    }

    // Video models keep every component in one folder (their own download, or a linked
    // Nightmare-style folder): dit.gguf [+ dit_high.gguf], the text encoder, and either a
    // full VAE or a tiny video autoencoder that decodes instead of it.
    const bool isVideo = (modelKind == DIT_MODEL_WAN || modelKind == DIT_MODEL_MINIMAX_H3 ||
                          modelKind == DIT_MODEL_LINGBOT || modelKind == DIT_MODEL_HUNYUAN_VIDEO);
    std::string highNoisePath;
    std::string taePath;
    std::string audioVaePath;
    std::string videoVisionPath;
    unsetenv("FANCY_VIDEO_AS_REFERENCE");
    if (isVideo) {
        const std::string videoDir = linkDir.empty() ? modelDir : linkDir;
        auto firstExisting = [](std::initializer_list<std::string> candidates) -> std::string {
            for (const auto& candidate : candidates) {
                if (!candidate.empty() && access(candidate.c_str(), F_OK) == 0) return candidate;
            }
            return {};
        };
        auto findByKeyword = [&videoDir](const char* keyword) -> std::string {
            DIR* dir = opendir(videoDir.c_str());
            if (!dir) return {};
            std::string found;
            while (struct dirent* entry = readdir(dir)) {
                std::string name(entry->d_name);
                std::string lower = name;
                std::transform(lower.begin(), lower.end(), lower.begin(), ::tolower);
                if (hasWeightExtension(name) && lower.find(keyword) != std::string::npos) {
                    found = videoDir + "/" + name;
                    break;
                }
            }
            closedir(dir);
            return found;
        };
        // An "UNREDACTED" marker swaps Qwen3-VL 4B for its uncensored fine-tune, kept once in
        // video_models/.encoders and shared by MiniMax H3 and LingBot.
        std::string unredactedEncoder;
        if (access((modelDir + "/UNREDACTED").c_str(), F_OK) == 0) {
            const size_t slash = modelDir.find_last_of('/');
            if (slash != std::string::npos) {
                const std::string candidate = modelDir.substr(0, slash) + "/.encoders/qwen3-vl-4b-unredacted.gguf";
                if (access(candidate.c_str(), F_OK) == 0) unredactedEncoder = candidate;
            }
        }
        diffModelPath = firstExisting({videoDir + "/dit.gguf", videoDir + "/dit.safetensors",
                                       videoDir + "/dit_low.gguf"});
        highNoisePath = firstExisting({videoDir + "/dit_high.gguf", videoDir + "/dit_high.safetensors"});
        {
            // Wan 2.2 I2V A14B hands over to the low-noise expert at sigma 0.9 (Wan-AI's
            // config); the engine default 0.875 is the T2V value.
            std::string lowerDir = videoDir;
            std::transform(lowerDir.begin(), lowerDir.end(), lowerDir.begin(), ::tolower);
            gVideoMoeBoundary = (!highNoisePath.empty() && lowerDir.find("i2v") != std::string::npos) ? 0.9f : 0.0f;
        }
        vaePath = firstExisting({videoDir + "/vae.safetensors", videoDir + "/vae.gguf",
                                 findByKeyword("wan2.2_vae"), findByKeyword("wan_2.1_vae"),
                                 findByKeyword("hunyuanvideo15_vae")});
        taePath = firstExisting({videoDir + "/tae.safetensors", findByKeyword("taew")});
        if (modelKind == DIT_MODEL_WAN) {
            llmPath.clear();
            t5Path = firstExisting({videoDir + "/umt5.gguf", videoDir + "/umt5.safetensors",
                                    findByKeyword("umt5"), videoDir + "/t5.gguf"});
        } else if (modelKind == DIT_MODEL_LINGBOT || modelKind == DIT_MODEL_HUNYUAN_VIDEO) {
            // LingBot reads Qwen3-VL 4B (Krea 2's encoder can be lent); HunyuanVideo 1.5 reads
            // Qwen2.5-VL 7B plus ByT5 for glyph text, passed as the T5 encoder.
            unsetenv("FANCY_H3_TEXT_ADAPTER");
            if (modelKind == DIT_MODEL_LINGBOT) {
                t5Path.clear();
                llmPath = firstExisting({unredactedEncoder, videoDir + "/llm.gguf", linkEncoder,
                                         kreaDir + "/Qwen_Qwen3-VL-4B-Instruct-Q4_0.gguf"});
            } else {
                llmPath = firstExisting({videoDir + "/llm.gguf", linkEncoder});
                t5Path = firstExisting({videoDir + "/byt5.safetensors", videoDir + "/byt5.gguf",
                                        findByKeyword("byt5")});
                if (t5Path.empty()) {
                    gLastError = "ByT5 glyph encoder not found in " + videoDir + " (expected byt5.safetensors)";
                    LOGE("%s", gLastError.c_str());
                    unloadEngineLocked();
                    return JNI_FALSE;
                }
            }
            if (llmPath.empty()) {
                gLastError = "Text encoder not found in " + videoDir + " (expected llm.gguf)";
                LOGE("%s", gLastError.c_str());
                unloadEngineLocked();
                return JNI_FALSE;
            }
        } else {
            t5Path.clear();
            // H3 reads a small Qwen3-VL through a ClipProj adapter; the 4B is Krea 2's encoder,
            // so an installed Krea 2 can lend it when the folder has none.
            llmPath = firstExisting({unredactedEncoder, videoDir + "/llm.gguf", linkEncoder,
                                     kreaDir + "/Qwen_Qwen3-VL-4B-Instruct-Q4_0.gguf"});
            audioVaePath = firstExisting({videoDir + "/audio_vae.safetensors", videoDir + "/audio_vae.gguf"});
            // H3 Reference: the Ref2VA DiT reads the picture through Qwen3-VL's vision tower.
            const bool h3Reference = access((modelDir + "/H3REF").c_str(), F_OK) == 0 ||
                                     access((videoDir + "/llm_vision.gguf").c_str(), F_OK) == 0 ||
                                     !findByKeyword("ref2v").empty();
            if (h3Reference) {
                videoVisionPath = firstExisting({videoDir + "/llm_vision.gguf", findByKeyword("mmproj")});
                setenv("FANCY_VIDEO_AS_REFERENCE", "1", 1);
            }
            const std::string adapter = firstExisting({videoDir + "/clipproj.safetensors", findByKeyword("clipproj")});
            if (adapter.empty()) {
                unsetenv("FANCY_H3_TEXT_ADAPTER");
            } else {
                setenv("FANCY_H3_TEXT_ADAPTER", adapter.c_str(), 1);
            }
            if (llmPath.empty()) {
                gLastError = "MiniMax H3 text encoder not found in " + videoDir + " (expected llm.gguf)";
                LOGE("%s", gLastError.c_str());
                unloadEngineLocked();
                return JNI_FALSE;
            }
            if (adapter.empty()) {
                LOGI("No clipproj.safetensors beside H3; the text encoder must be H3's own 32B");
            }
        }
        clipPath.clear();
        // A full VAE decodes when present; the tiny autoencoder then only drives previews.
        if (vaePath.empty() && taePath.empty()) {
            gLastError = "Video VAE not found in " + videoDir + " (expected vae.safetensors or tae.safetensors)";
            LOGE("%s", gLastError.c_str());
            unloadEngineLocked();
            return JNI_FALSE;
        }
        if (modelKind == DIT_MODEL_WAN && t5Path.empty()) {
            gLastError = "UMT5 text encoder not found in " + videoDir + " (expected umt5.gguf)";
            LOGE("%s", gLastError.c_str());
            unloadEngineLocked();
            return JNI_FALSE;
        }
    }

    if (diffModelPath.empty() || access(diffModelPath.c_str(), F_OK) != 0) {
        LOGE("DiT diffusion model not found in %s", modelDir.c_str());
        gLastError = "DiT diffusion model not found in " + modelDir;
        unloadEngineLocked();
        return JNI_FALSE;
    }
    const bool isMonolithic = (modelKind == DIT_MODEL_SD15 || modelKind == DIT_MODEL_SDXL);
    const bool fluxNoLlm = (modelKind == DIT_MODEL_FLUX1 || modelKind == DIT_MODEL_WAN);
    if (!isMonolithic && (llmPath.empty() || access(llmPath.c_str(), F_OK) != 0)) {
        if (!fluxNoLlm) {
            LOGE("DiT text encoder not found (checked %s and %s)", modelDir.c_str(), sharedDir.c_str());
            gLastError = "DiT text encoder not found in " + modelDir;
            unloadEngineLocked();
            return JNI_FALSE;
        }
        llmPath.clear();
    }
    if (!isMonolithic && fluxNoLlm && (t5Path.empty() || access(t5Path.c_str(), F_OK) != 0)) {
        LOGE("DiT T5 encoder not found (checked %s)", modelDir.c_str());
        gLastError = "DiT T5 encoder not found in " + modelDir;
        unloadEngineLocked();
        return JNI_FALSE;
    }
    if (!isMonolithic && !isVideo && (vaePath.empty() || access(vaePath.c_str(), F_OK) != 0)) {
        LOGE("DiT VAE not found (checked %s and %s)", modelDir.c_str(), sharedDir.c_str());
        gLastError = "DiT VAE not found in " + modelDir;
        unloadEngineLocked();
        return JNI_FALSE;
    }

    std::string visionPath;
    // Video models generate from text (and a start frame for Wan); the vision tower stays unloaded.
    if (!isMonolithic && !isVideo) {
        const std::vector<std::string> visionCandidates = {
            inLinkDir("llm_vision.gguf"),
            findVisionModel(linkDir),
            findVisionModel(modelDir),
            modelDir + "/mmproj-Qwen_Qwen3-VL-8B-Instruct-f16.gguf",
            qwenDir + "/mmproj-Qwen_Qwen3-VL-8B-Instruct-f16.gguf",
            sharedDir + "/mmproj-Qwen_Qwen3-VL-8B-Instruct-f16.gguf",
            findVisionModel(qwenDir),
            modelDir + "/mmproj.gguf",
            qwenDir + "/mmproj.gguf",
            sharedDir + "/mmproj.gguf",
        };
        for (const auto& candidate : visionCandidates) {
            if (!candidate.empty() && access(candidate.c_str(), F_OK) == 0) {
                visionPath = candidate;
                break;
            }
        }
    }

    if (isVideo && !videoVisionPath.empty()) visionPath = videoVisionPath;
    LOGI("Loading DiT kind=%d diff=%s llm=%s vision=%s t5=%s vae=%s", kindInt, diffModelPath.c_str(), llmPath.c_str(), visionPath.c_str(), t5Path.c_str(), vaePath.c_str());

    dit_ctx_params params{};
    params.kind = modelKind;
    if (isMonolithic) {
        params.model_path = diffModelPath.c_str();
        params.diffusion_model_path = nullptr;
    } else {
        params.model_path = nullptr;
        params.diffusion_model_path = diffModelPath.c_str();
    }
    params.llm_path = llmPath.empty() ? nullptr : llmPath.c_str();
    params.llm_vision_path = visionPath.empty() ? nullptr : visionPath.c_str();
    params.t5xxl_path = t5Path.empty() ? nullptr : t5Path.c_str();
    params.clip_l_path = clipPath.empty() ? nullptr : clipPath.c_str();
    params.clip_g_path = nullptr;
    params.vae_path = vaePath.empty() ? nullptr : vaePath.c_str();
    params.taesd_path = taePath.empty() ? nullptr : taePath.c_str();
    params.tae_decodes = isVideo && vaePath.empty() && !taePath.empty();
    params.high_noise_diffusion_model_path = highNoisePath.empty() ? nullptr : highNoisePath.c_str();
    params.audio_vae_path = audioVaePath.empty() ? nullptr : audioVaePath.c_str();
    if (isVideo) {
        LOGI("Video components: high=%s tae=%s (decodes=%d) audio_vae=%s", highNoisePath.c_str(),
             taePath.c_str(), params.tae_decodes ? 1 : 0, audioVaePath.c_str());
    }
    std::string selectedDevice = backendSpec;
    const auto assignment = selectedDevice.find('=');
    if (assignment != std::string::npos) {
        const auto comma = selectedDevice.find(',', assignment);
        selectedDevice = selectedDevice.substr(assignment + 1, comma == std::string::npos ? std::string::npos : comma - assignment - 1);
    }
    if (selectedDevice.empty()) {
        if (gEngineApi->has_device && gEngineApi->has_device("HTP0")) {
            selectedDevice = "HTP0";
            LOGI("Auto selected Hexagon because HTP0 is available");
        } else if (gEngineApi->has_device && gEngineApi->has_device("GPUOpenCL")) {
            selectedDevice = "GPUOpenCL";
            LOGI("Auto selected GPUOpenCL because OpenCL is available");
        } else {
            selectedDevice = "CPU";
            LOGI("Auto selected CPU");
        }
    }
    const char* noHmx = getenv("GGML_HEXAGON_NHMX");
    std::string pinnedBackend;
    std::string autoFitBackend;
    std::string paramsBackend;
    if (selectedDevice == "CPU" || selectedDevice == "cpu") {
        pinnedBackend = "CPU";
        paramsBackend = "all=disk";
    } else if (selectedDevice == "HTP0") {
        // Wan, LingBot and HunyuanVideo keep their VAE (and tiny preview/decode autoencoder) on the CPU.
        // Their frames reach each convolution as one batch, which the NPU's direct kernel refuses; the
        // batch then runs on the CPU against weights the NPU had repacked into its own tile layout, and
        // the video comes out scrambled. On the CPU the weights stay in their plain layout. Hunyuan's NPU
        // VAE also stopped on the replicate-padding copies around its 3D convolutions.
        const bool vaeOnCpu = (noHmx && noHmx[0] == '0') || modelKind == DIT_MODEL_HUNYUAN_VIDEO ||
                              modelKind == DIT_MODEL_WAN || modelKind == DIT_MODEL_LINGBOT;
        pinnedBackend = vaeOnCpu
            ? "diffusion=HTP0,te=HTP0,vae=CPU"
            : "diffusion=HTP0,te=HTP0,vae=HTP0";
        paramsBackend = "all=disk";
    } else if (selectedDevice == "GPUOpenCL") {
        pinnedBackend = "GPUOpenCL";
        paramsBackend = "all=disk";
    } else if (!selectedDevice.empty()) {
        pinnedBackend = selectedDevice;
        paramsBackend = "all=disk";
    }
    params.backend = pinnedBackend.empty() ? nullptr : pinnedBackend.c_str();
    params.params_backend = paramsBackend.empty() ? nullptr : paramsBackend.c_str();
    params.auto_fit_backend = autoFitBackend.empty() ? nullptr : autoFitBackend.c_str();
    params.auto_fit_max_ram_gib = 0.f;
    const char* maxVram = nullptr;
    if (selectedDevice == "HTP0") {
        maxVram = getenv("DIT_MAX_VRAM_GIB");
    } else if (selectedDevice == "GPUOpenCL") {
        maxVram = getenv("DIT_OPENCL_MAX_VRAM_GIB");
        if (!maxVram || !maxVram[0]) {
            maxVram = getenv("DIT_MAX_VRAM_GIB");
        }
        if (!maxVram || !maxVram[0]) {
            maxVram = "2.0";
        }
    }
    params.max_vram_gib = maxVram && maxVram[0] ? maxVram : nullptr;
    params.n_threads = threads > 0 ? threads : 4;
    params.flash_attn = true;
    params.vae_conv_direct = true;
    if (!autoFitBackend.empty()) {
        LOGI("DiT auto-fit preferred device: %s", autoFitBackend.c_str());
    } else if (!pinnedBackend.empty()) {
        LOGI("Using DiT backend: %s", pinnedBackend.c_str());
    } else {
        LOGI("DiT auto-fit across available GPUs");
    }

    gDitCtx = gEngineApi->create(&params);
    if (!gDitCtx) {
        const char* err = gEngineApi->last_error(nullptr);
        LOGE("Failed to create DiT context: %s", err ? err : "unknown error");
        gLastError = std::string("Failed to create DiT context: ") + (err ? err : "unknown error");
        std::string engineLog;
        {
            std::lock_guard<std::mutex> logLock(gEngineDiagnosticLogMutex);
            engineLog = gEngineDiagnosticLog;
        }
        if (!engineLog.empty()) {
            gLastError += " | engine log: ";
            gLastError += engineLog;
        }
        unloadEngineLocked();
        return JNI_FALSE;
    }

    LOGI("DiT context successfully created for kind=%d", kindInt);
    gModelKind = kindInt;
    return JNI_TRUE;
}

const char* ditSamplerName(const std::string& sampler) {
    if (sampler == "EULER") return "euler";
    if (sampler == "EULER_A") return "euler_a";
    if (sampler == "HEUN") return "heun";
    if (sampler == "DPM2") return "dpm2";
    if (sampler == "DPMPP_2S_A") return "dpm++2s_a";
    if (sampler == "DPMPP_2M") return "dpm++2m";
    if (sampler == "DPMPP_2M_SDE") return "dpm++2m_sde";
    if (sampler == "DDIM") return "ddim_trailing";
    if (sampler == "LCM") return "lcm";
    if (sampler == "LMS") return "lms";
    if (sampler == "ER_SDE") return "er_sde";
    if (sampler == "EULER_CFG_PP") return "euler_cfg_pp";
    if (sampler == "EULER_A_CFG_PP") return "euler_a_cfg_pp";
    return nullptr;
}

const char* ditSchedulerName(const std::string& scheduler) {
    if (scheduler == "NORMAL") return "discrete";
    if (scheduler == "KARRAS") return "karras";
    if (scheduler == "EXPONENTIAL") return "exponential";
    if (scheduler == "SGM_UNIFORM") return "sgm_uniform";
    if (scheduler == "SIMPLE") return "simple";
    if (scheduler == "BETA") return "beta";
    if (scheduler == "AYS") return "ays";
    if (scheduler == "GITS") return "gits";
    if (scheduler == "KL_OPTIMAL") return "kl_optimal";
    if (scheduler == "BONG_TANGENT") return "bong_tangent";
    return nullptr;
}

JNIEXPORT jboolean JNICALL
Java_com_mrj_fancyai_sd_DitDiffusion_nativeGenerate(
    JNIEnv* env,
    jobject /* thiz */,
    jstring promptStr,
    jstring negativePromptStr,
    jint width,
    jint height,
    jint steps,
    jfloat cfgScale,
    jfloat guidance,
    jlong seed,
    jobject sourceBitmap,
    jobject maskBitmap,
    jobjectArray referenceBitmaps,
    jfloat denoiseStrength,
    jobject outputBitmap,
    jobject progressCallback,
    jobject previewCallback,
    jstring samplerStr,
    jstring schedulerStr,
    jstring cacheModeStr,
    jint clipSkip,
    jobjectArray loraPaths,
    jfloatArray loraStrengths) {
    std::lock_guard<std::mutex> lock(gEngineMutex);
    gCancelled.store(false);
    {
        std::lock_guard<std::mutex> logLock(gEngineDiagnosticLogMutex);
        gEngineDiagnosticLog.clear();
    }

    if (!gDitCtx || !gEngineApi) {
        LOGE("nativeGenerate called without valid DiT context");
        gLastError = "Generate called without valid DiT context";
        return JNI_FALSE;
    }

    const char* prompt = promptStr ? env->GetStringUTFChars(promptStr, nullptr) : "";
    const char* negativePrompt = negativePromptStr ? env->GetStringUTFChars(negativePromptStr, nullptr) : "";
    const char* samplerChars = samplerStr ? env->GetStringUTFChars(samplerStr, nullptr) : nullptr;
    const char* schedulerChars = schedulerStr ? env->GetStringUTFChars(schedulerStr, nullptr) : nullptr;
    const char* cacheModeChars = cacheModeStr ? env->GetStringUTFChars(cacheModeStr, nullptr) : nullptr;

    std::vector<uint8_t> initRgb;
    int initW = 0;
    int initH = 0;
    if (sourceBitmap) {
        copyBitmapToRgb(env, sourceBitmap, initRgb, initW, initH);
    }

    std::vector<uint8_t> maskData;
    int maskW = 0;
    int maskH = 0;
    if (maskBitmap) {
        copyBitmapToMask(env, maskBitmap, maskData, maskW, maskH);
    }

    std::vector<std::vector<uint8_t>> refRgbBuffers;
    std::vector<const uint8_t*> refRgbPointers;
    std::vector<int> refWidths;
    std::vector<int> refHeights;

    if (referenceBitmaps) {
        jsize refCount = env->GetArrayLength(referenceBitmaps);
        if (refCount > 0) {
            refRgbBuffers.resize(refCount);
            refRgbPointers.resize(refCount);
            refWidths.resize(refCount);
            refHeights.resize(refCount);
            int validCount = 0;
            for (jsize i = 0; i < refCount; ++i) {
                jobject refBm = env->GetObjectArrayElement(referenceBitmaps, i);
                if (refBm) {
                    int rw = 0, rh = 0;
                    if (copyBitmapToRgb(env, refBm, refRgbBuffers[validCount], rw, rh)) {
                        refRgbPointers[validCount] = refRgbBuffers[validCount].data();
                        refWidths[validCount] = rw;
                        refHeights[validCount] = rh;
                        validCount++;
                    }
                    env->DeleteLocalRef(refBm);
                }
            }
            if (validCount > 0) {
                refRgbBuffers.resize(validCount);
                refRgbPointers.resize(validCount);
                refWidths.resize(validCount);
                refHeights.resize(validCount);
            } else {
                refRgbBuffers.clear();
                refRgbPointers.clear();
                refWidths.clear();
                refHeights.clear();
            }
        }
    }

    dit_gen_params params{};
    params.prompt = prompt;
    params.negative_prompt = negativePrompt;
    params.clip_skip = clipSkip;
    params.width = width;
    params.height = height;
    params.steps = steps;
    params.cfg_scale = cfgScale;
    params.guidance = (guidance > 0.0f) ? guidance : distilledGuidanceForKind(gModelKind);
    params.seed = seed;
    params.sample_method = samplerChars ? ditSamplerName(samplerChars) : nullptr;
    // Ideogram 4 samples on its own logit-normal schedule (the engine's default for it).
    params.scheduler = (schedulerChars && gModelKind != DIT_MODEL_IDEOGRAM4 && gModelKind != DIT_MODEL_H3_IMAGE)
                           ? ditSchedulerName(schedulerChars)
                           : nullptr;
    params.init_image_rgb = initRgb.empty() ? nullptr : initRgb.data();
    params.init_width = initW;
    params.init_height = initH;
    params.denoise_strength = denoiseStrength;
    if (!maskData.empty()) {
        params.mask_image = maskData.data();
        params.mask_width = maskW;
        params.mask_height = maskH;
    }
    if (!refRgbPointers.empty()) {
        params.reference_images_rgb = refRgbPointers.data();
        params.reference_widths = refWidths.data();
        params.reference_heights = refHeights.data();
        params.reference_image_count = static_cast<int>(refRgbPointers.size());
    }
    params.cache_mode = cacheModeChars;

    std::vector<std::string> loraPathStrs;
    std::vector<dit_lora_spec> loraSpecs;
    if (loraPaths) {
        jsize count = env->GetArrayLength(loraPaths);
        jfloat* strengths = loraStrengths ? env->GetFloatArrayElements(loraStrengths, nullptr) : nullptr;
        jsize strengthCount = loraStrengths ? env->GetArrayLength(loraStrengths) : 0;
        loraPathStrs.reserve(count);
        loraSpecs.reserve(count);
        for (jsize i = 0; i < count; ++i) {
            auto loraStr = reinterpret_cast<jstring>(env->GetObjectArrayElement(loraPaths, i));
            if (loraStr) {
                const char* c = env->GetStringUTFChars(loraStr, nullptr);
                if (c && c[0] != '\0') {
                    loraPathStrs.emplace_back(c);
                    float str = (strengths && i < strengthCount) ? strengths[i] : 1.0f;
                    loraSpecs.push_back({loraPathStrs.back().c_str(), str});
                }
                if (c) env->ReleaseStringUTFChars(loraStr, c);
                env->DeleteLocalRef(loraStr);
            }
        }
        if (strengths) env->ReleaseFloatArrayElements(loraStrengths, strengths, JNI_ABORT);
    }
    if (!loraSpecs.empty()) {
        params.loras = loraSpecs.data();
        params.lora_count = static_cast<int>(loraSpecs.size());
    }

    const long long pixelCount = (long long)width * (long long)height;
    if (pixelCount > 786432LL) {
        params.vae_tile_size = 64;
        params.vae_tile_overlap = 0.125f;
    } else {
        params.vae_tile_size = 0;
        params.vae_tile_overlap = 0.0f;
    }

    ProgressBridgeContext progressContext{env, progressCallback, nullptr, steps, previewCallback, nullptr};
    if (progressCallback) {
        jclass cbClass = env->GetObjectClass(progressCallback);
        if (cbClass) {
            progressContext.onProgressMethod = env->GetMethodID(cbClass, "onProgress", "(I)V");
            env->DeleteLocalRef(cbClass);
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
            }
        }
    }
    if (previewCallback) {
        jclass cbClass = env->GetObjectClass(previewCallback);
        if (cbClass) {
            progressContext.onPreviewMethod = env->GetMethodID(cbClass, "onPreview", "(Landroid/graphics/Bitmap;)V");
            env->DeleteLocalRef(cbClass);
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
            }
        }
    }
    const bool previewsEnabled = previewCallback && progressContext.onPreviewMethod;
    gEngineApi->set_preview_interval(gDitCtx, previewsEnabled ? 1 : 0);

    uint8_t* outRgb = nullptr;
    int outWidth = 0;
    int outHeight = 0;
    int outChannels = 3;

    {
        std::lock_guard<std::mutex> cancelLock(gCancelMutex);
        gActiveEngineApi = gEngineApi;
        gActiveDitCtx = gDitCtx;
        if (gCancelled.load() && gEngineApi->cancel) {
            gEngineApi->cancel(gDitCtx);
        }
    }

    const bool ok = gEngineApi->generate(
        gDitCtx,
        &params,
        &progressBridge,
        previewsEnabled ? &previewBridge : nullptr,
        &progressContext,
        &outRgb,
        &outWidth,
        &outHeight,
        &outChannels);

    {
        std::lock_guard<std::mutex> cancelLock(gCancelMutex);
        gActiveEngineApi = nullptr;
        gActiveDitCtx = nullptr;
    }

    if (promptStr) env->ReleaseStringUTFChars(promptStr, prompt);
    if (negativePromptStr) env->ReleaseStringUTFChars(negativePromptStr, negativePrompt);
    if (samplerStr) env->ReleaseStringUTFChars(samplerStr, samplerChars);
    if (schedulerStr) env->ReleaseStringUTFChars(schedulerStr, schedulerChars);
    if (cacheModeStr) env->ReleaseStringUTFChars(cacheModeStr, cacheModeChars);

    if (!ok || !outRgb) {
        const char* err = gEngineApi->last_error(gDitCtx);
        std::string detail = err ? err : (gCancelled.load() ? "cancelled" : "unknown");
        std::string engineLog;
        {
            std::lock_guard<std::mutex> logLock(gEngineDiagnosticLogMutex);
            engineLog = gEngineDiagnosticLog;
        }
        if (!engineLog.empty()) {
            detail += " | engine: ";
            detail += engineLog;
        }
        LOGE("DiT generation failed: %s", detail.c_str());
        gLastError = std::string("DiT generation failed: ") + detail;
        return JNI_FALSE;
    }

    const bool copied = copyRgbToBitmap(env, outputBitmap, outRgb, outWidth, outHeight, outChannels);
    gEngineApi->free_image(outRgb);

    if (!copied) {
        LOGE("Failed to copy generated DiT output to Bitmap");
        return JNI_FALSE;
    }

    return JNI_TRUE;
}

// Generates a video with the loaded video model. Frames are written back to back as raw
// RGB8 to framesPath; sound, when the model makes any, as interleaved float32 to audioPath.
// Returns {width, height, frameCount, audioSamplesPerChannel, audioChannels, audioRate},
// or null on failure (see nativeLastError).
JNIEXPORT jintArray JNICALL
Java_com_mrj_fancyai_sd_DitDiffusion_nativeGenerateVideo(
    JNIEnv* env,
    jobject /* thiz */,
    jstring promptStr,
    jstring negativePromptStr,
    jint width,
    jint height,
    jint frames,
    jint fps,
    jint steps,
    jfloat cfgScale,
    jfloat flowShift,
    jlong seed,
    jobject startBitmap,
    jobject endBitmap,
    jstring samplerStr,
    jstring schedulerStr,
    jstring cacheModeStr,
    jobjectArray loraPaths,
    jfloatArray loraStrengths,
    jstring framesPathStr,
    jstring audioPathStr,
    jobject progressCallback,
    jobject previewCallback) {
    std::lock_guard<std::mutex> lock(gEngineMutex);
    gCancelled.store(false);
    {
        std::lock_guard<std::mutex> logLock(gEngineDiagnosticLogMutex);
        gEngineDiagnosticLog.clear();
    }
    if (!gDitCtx || !gEngineApi) {
        gLastError = "Video generation called without a loaded model";
        return nullptr;
    }
    if (gModelKind != DIT_MODEL_WAN && gModelKind != DIT_MODEL_MINIMAX_H3 &&
        gModelKind != DIT_MODEL_LINGBOT && gModelKind != DIT_MODEL_HUNYUAN_VIDEO) {
        gLastError = "The loaded model is not a video model";
        return nullptr;
    }
    if (!gEngineApi->generate_video) {
        gLastError = "This engine build cannot generate video";
        return nullptr;
    }

    const std::string prompt = jstringOrEmpty(env, promptStr);
    const std::string negativePrompt = jstringOrEmpty(env, negativePromptStr);
    const std::string sampler = jstringOrEmpty(env, samplerStr);
    const std::string scheduler = jstringOrEmpty(env, schedulerStr);
    const std::string cacheMode = jstringOrEmpty(env, cacheModeStr);
    const std::string framesPath = jstringOrEmpty(env, framesPathStr);
    const std::string audioPath = jstringOrEmpty(env, audioPathStr);
    if (framesPath.empty()) {
        gLastError = "No output path for video frames";
        return nullptr;
    }

    std::vector<uint8_t> startRgb;
    int startW = 0;
    int startH = 0;
    if (startBitmap) copyBitmapToRgb(env, startBitmap, startRgb, startW, startH);
    std::vector<uint8_t> endRgb;
    int endW = 0;
    int endH = 0;
    if (endBitmap) copyBitmapToRgb(env, endBitmap, endRgb, endW, endH);

    dit_video_params params{};
    params.moe_boundary = gVideoMoeBoundary;
    params.prompt = prompt.c_str();
    params.negative_prompt = negativePrompt.c_str();
    params.width = width;
    params.height = height;
    params.steps = steps;
    params.cfg_scale = cfgScale;
    params.seed = seed;
    const char* samplerName = ditSamplerName(sampler);
    params.sample_method = samplerName ? samplerName : (sampler.empty() ? nullptr : sampler.c_str());
    const char* schedulerName = ditSchedulerName(scheduler);
    params.scheduler = schedulerName ? schedulerName : (scheduler.empty() ? nullptr : scheduler.c_str());
    params.flow_shift = flowShift;
    params.video_frames = frames;
    params.fps = fps;
    params.cache_mode = cacheMode.empty() ? nullptr : cacheMode.c_str();
    if (!startRgb.empty()) {
        params.init_image_rgb = startRgb.data();
        params.init_width = startW;
        params.init_height = startH;
    }
    if (!endRgb.empty()) {
        params.end_image_rgb = endRgb.data();
        params.end_width = endW;
        params.end_height = endH;
    }
    // Video VAEs decode every frame at once; tile anything above ~480p.
    if (static_cast<long long>(width) * height > 480LL * 832LL) {
        params.vae_tile_size = 64;
        params.vae_tile_overlap = 0.125f;
    }

    std::vector<std::string> loraPathStrs;
    std::vector<dit_lora_spec> loraSpecs;
    if (loraPaths) {
        const jsize count = env->GetArrayLength(loraPaths);
        jfloat* strengths = loraStrengths ? env->GetFloatArrayElements(loraStrengths, nullptr) : nullptr;
        const jsize strengthCount = loraStrengths ? env->GetArrayLength(loraStrengths) : 0;
        loraPathStrs.reserve(count);
        for (jsize i = 0; i < count; ++i) {
            auto loraStr = reinterpret_cast<jstring>(env->GetObjectArrayElement(loraPaths, i));
            std::string path = jstringOrEmpty(env, loraStr);
            if (loraStr) env->DeleteLocalRef(loraStr);
            if (path.empty()) continue;
            loraPathStrs.push_back(std::move(path));
            loraSpecs.push_back({loraPathStrs.back().c_str(),
                                 (strengths && i < strengthCount) ? strengths[i] : 1.0f});
        }
        if (strengths) env->ReleaseFloatArrayElements(loraStrengths, strengths, JNI_ABORT);
    }
    if (!loraSpecs.empty()) {
        params.loras = loraSpecs.data();
        params.lora_count = static_cast<int>(loraSpecs.size());
    }

    ProgressBridgeContext progressContext{env, progressCallback, nullptr, steps, previewCallback, nullptr};
    progressContext.acceptAnyTotal = true;
    if (progressCallback) {
        jclass cbClass = env->GetObjectClass(progressCallback);
        if (cbClass) {
            progressContext.onProgressMethod = env->GetMethodID(cbClass, "onProgress", "(I)V");
            env->DeleteLocalRef(cbClass);
            if (env->ExceptionCheck()) env->ExceptionClear();
        }
    }
    if (previewCallback) {
        jclass cbClass = env->GetObjectClass(previewCallback);
        if (cbClass) {
            progressContext.onPreviewMethod = env->GetMethodID(cbClass, "onPreview", "(Landroid/graphics/Bitmap;)V");
            env->DeleteLocalRef(cbClass);
            if (env->ExceptionCheck()) env->ExceptionClear();
        }
    }
    const bool previewsEnabled = previewCallback && progressContext.onPreviewMethod;
    gEngineApi->set_preview_interval(gDitCtx, previewsEnabled ? 1 : 0);

    {
        std::lock_guard<std::mutex> cancelLock(gCancelMutex);
        gActiveEngineApi = gEngineApi;
        gActiveDitCtx = gDitCtx;
        if (gCancelled.load() && gEngineApi->cancel) gEngineApi->cancel(gDitCtx);
    }

    uint8_t* outFrames = nullptr;
    int outWidth = 0;
    int outHeight = 0;
    int outFrameCount = 0;
    float* outAudio = nullptr;
    int audioSamples = 0;
    int audioChannels = 0;
    int audioRate = 0;
    const bool ok = gEngineApi->generate_video(
        gDitCtx, &params, &progressBridge, previewsEnabled ? &previewBridge : nullptr,
        &progressContext, &outFrames, &outWidth, &outHeight, &outFrameCount,
        &outAudio, &audioSamples, &audioChannels, &audioRate);

    {
        std::lock_guard<std::mutex> cancelLock(gCancelMutex);
        gActiveEngineApi = nullptr;
        gActiveDitCtx = nullptr;
    }

    auto releaseOutputs = [&]() {
        if (outFrames) gEngineApi->free_image(outFrames);
        if (outAudio && gEngineApi->free_audio) gEngineApi->free_audio(outAudio);
        outFrames = nullptr;
        outAudio = nullptr;
    };

    if (!ok || !outFrames || outFrameCount < 1 || outWidth <= 0 || outHeight <= 0) {
        const char* err = gEngineApi->last_error(gDitCtx);
        std::string detail = err && err[0] ? err : (gCancelled.load() ? "cancelled" : "unknown");
        std::string engineLog;
        {
            std::lock_guard<std::mutex> logLock(gEngineDiagnosticLogMutex);
            engineLog = gEngineDiagnosticLog;
        }
        if (!engineLog.empty()) {
            detail += " | engine: ";
            detail += engineLog;
        }
        LOGE("Video generation failed: %s", detail.c_str());
        gLastError = "Video generation failed: " + detail;
        releaseOutputs();
        return nullptr;
    }

    const size_t frameBytes = static_cast<size_t>(outWidth) * static_cast<size_t>(outHeight) * 3;
    FILE* framesFile = fopen(framesPath.c_str(), "wb");
    const bool framesWritten = framesFile &&
        writeAll(framesFile, outFrames, frameBytes * static_cast<size_t>(outFrameCount));
    if (framesFile && fclose(framesFile) != 0) {
        gLastError = "Could not finish writing video frames";
        releaseOutputs();
        return nullptr;
    }
    if (!framesWritten) {
        gLastError = "Could not write video frames to " + framesPath;
        releaseOutputs();
        return nullptr;
    }

    if (outAudio && audioSamples > 0 && audioChannels > 0 && !audioPath.empty()) {
        FILE* audioFile = fopen(audioPath.c_str(), "wb");
        const bool audioWritten = audioFile &&
            writeAll(audioFile, outAudio,
                     static_cast<size_t>(audioSamples) * static_cast<size_t>(audioChannels) * sizeof(float));
        const bool audioClosed = !audioFile || fclose(audioFile) == 0;
        if (!audioWritten || !audioClosed) {
            LOGE("Could not write generated audio to %s; keeping the silent video", audioPath.c_str());
            audioSamples = 0;
            audioChannels = 0;
            audioRate = 0;
        }
    } else {
        audioSamples = 0;
        audioChannels = 0;
        audioRate = 0;
    }
    releaseOutputs();

    const jint result[6] = {outWidth, outHeight, outFrameCount, audioSamples, audioChannels, audioRate};
    jintArray array = env->NewIntArray(6);
    if (!array) return nullptr;
    env->SetIntArrayRegion(array, 0, 6, result);
    return array;
}

JNIEXPORT jboolean JNICALL
Java_com_mrj_fancyai_sd_DitDiffusion_nativeConvert(
    JNIEnv* env,
    jobject /* thiz */,
    jstring inputPathStr,
    jstring vaePathStr,
    jstring outputPathStr,
    jint outputType,
    jstring tensorTypeRulesStr,
    jstring imatrixPathStr) {
    std::lock_guard<std::mutex> lock(gEngineMutex);
    const char* inputPath = inputPathStr ? env->GetStringUTFChars(inputPathStr, nullptr) : nullptr;
    const char* vaePath = vaePathStr ? env->GetStringUTFChars(vaePathStr, nullptr) : nullptr;
    const char* outputPath = outputPathStr ? env->GetStringUTFChars(outputPathStr, nullptr) : nullptr;
    const char* tensorTypeRules = tensorTypeRulesStr ? env->GetStringUTFChars(tensorTypeRulesStr, nullptr) : nullptr;
    const char* imatrixPath = imatrixPathStr ? env->GetStringUTFChars(imatrixPathStr, nullptr) : nullptr;

    bool cleanupHandle = false;
    void* handle = gEngineHandle;
    const dit_engine_api* api = gEngineApi;
    if (!api) {
        handle = dlopen("libdit_engine.so", RTLD_NOW | RTLD_LOCAL);
        if (handle) {
            auto getApiFn = reinterpret_cast<dit_engine_get_api_fn>(dlsym(handle, DIT_ENGINE_ENTRY_SYMBOL));
            if (getApiFn) {
                api = getApiFn(DIT_ENGINE_ABI_VERSION);
            }
            cleanupHandle = true;
        }
    }

    bool success = false;
    if (api && api->convert_model && inputPath && outputPath) {
        LOGI("Starting model conversion: %s -> %s (type=%d rules=%s imatrix=%s)",
             inputPath, outputPath, outputType,
             tensorTypeRules ? tensorTypeRules : "",
             imatrixPath && imatrixPath[0] ? imatrixPath : "none");
        try {
            success = api->convert_model(inputPath, vaePath, outputPath, outputType, tensorTypeRules, imatrixPath);
        } catch (const std::exception& e) {
            gLastError = std::string("Model conversion failed: ") + e.what();
            LOGE("%s", gLastError.c_str());
            success = false;
        } catch (...) {
            gLastError = "Model conversion failed: unknown exception";
            LOGE("%s", gLastError.c_str());
            success = false;
        }
        LOGI("Model conversion finished: %d", success ? 1 : 0);
    } else {
        LOGE("Cannot convert model: api=%p convert_model=%p input=%p output=%p",
             api, api ? reinterpret_cast<void*>(api->convert_model) : nullptr, inputPath, outputPath);
    }

    if (cleanupHandle && handle) {
        dlclose(handle);
    }
    if (inputPath) env->ReleaseStringUTFChars(inputPathStr, inputPath);
    if (vaePath) env->ReleaseStringUTFChars(vaePathStr, vaePath);
    if (outputPath) env->ReleaseStringUTFChars(outputPathStr, outputPath);
    if (tensorTypeRules) env->ReleaseStringUTFChars(tensorTypeRulesStr, tensorTypeRules);
    if (imatrixPath) env->ReleaseStringUTFChars(imatrixPathStr, imatrixPath);
    return success ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_mrj_fancyai_sd_DitDiffusion_nativeImatrixStart(
    JNIEnv* env,
    jobject /* thiz */) {
    std::lock_guard<std::mutex> lock(gEngineMutex);
    bool cleanupHandle = false;
    void* handle = gEngineHandle;
    const dit_engine_api* api = gEngineApi;
    if (!api) {
        handle = dlopen("libdit_engine.so", RTLD_NOW | RTLD_LOCAL);
        if (handle) {
            auto getApiFn = reinterpret_cast<dit_engine_get_api_fn>(dlsym(handle, DIT_ENGINE_ENTRY_SYMBOL));
            if (getApiFn) {
                api = getApiFn(DIT_ENGINE_ABI_VERSION);
            }
            cleanupHandle = true;
        }
    }
    bool success = false;
    if (api && api->imatrix_begin) {
        success = api->imatrix_begin();
    } else {
        LOGE("Cannot start imatrix collection: api=%p imatrix_begin=%p",
             api, api ? reinterpret_cast<void*>(api->imatrix_begin) : nullptr);
        gLastError = "imatrix collection is not available in this engine build";
    }
    if (cleanupHandle && handle) {
        dlclose(handle);
    }
    return success ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_mrj_fancyai_sd_DitDiffusion_nativeImatrixSave(
    JNIEnv* env,
    jobject /* thiz */,
    jstring outPathStr) {
    std::lock_guard<std::mutex> lock(gEngineMutex);
    const char* outPath = outPathStr ? env->GetStringUTFChars(outPathStr, nullptr) : nullptr;

    bool cleanupHandle = false;
    void* handle = gEngineHandle;
    const dit_engine_api* api = gEngineApi;
    if (!api) {
        handle = dlopen("libdit_engine.so", RTLD_NOW | RTLD_LOCAL);
        if (handle) {
            auto getApiFn = reinterpret_cast<dit_engine_get_api_fn>(dlsym(handle, DIT_ENGINE_ENTRY_SYMBOL));
            if (getApiFn) {
                api = getApiFn(DIT_ENGINE_ABI_VERSION);
            }
            cleanupHandle = true;
        }
    }

    bool success = false;
    if (api && api->imatrix_end) {
        success = api->imatrix_end(outPath);
        if (!success) {
            gLastError = "failed to save imatrix file";
        }
    } else {
        LOGE("Cannot save imatrix: api=%p imatrix_end=%p",
             api, api ? reinterpret_cast<void*>(api->imatrix_end) : nullptr);
        gLastError = "imatrix collection is not available in this engine build";
    }
    if (cleanupHandle && handle) {
        dlclose(handle);
    }
    if (outPath) env->ReleaseStringUTFChars(outPathStr, outPath);
    return success ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jobject JNICALL
Java_com_mrj_fancyai_sd_DitDiffusion_nativeUpscale(
    JNIEnv* env,
    jobject /* thiz */,
    jstring esrganPathStr,
    jobject inputBitmap,
    jint upscaleFactor,
    jint tileSize,
    jstring backendStr) {
    std::lock_guard<std::mutex> lock(gEngineMutex);
    const char* esrganPath = esrganPathStr ? env->GetStringUTFChars(esrganPathStr, nullptr) : nullptr;
    const char* backend = backendStr ? env->GetStringUTFChars(backendStr, nullptr) : nullptr;

    bool cleanupHandle = false;
    void* handle = gEngineHandle;
    const dit_engine_api* api = gEngineApi;
    if (!api) {
        handle = dlopen("libdit_engine.so", RTLD_NOW | RTLD_LOCAL);
        if (handle) {
            auto getApiFn = reinterpret_cast<dit_engine_get_api_fn>(dlsym(handle, DIT_ENGINE_ENTRY_SYMBOL));
            if (getApiFn) {
                api = getApiFn(DIT_ENGINE_ABI_VERSION);
            }
            cleanupHandle = true;
        }
    }

    jobject resultBitmap = nullptr;
    if (api && api->upscale && esrganPath && inputBitmap) {
        std::vector<uint8_t> inRgb;
        int inW = 0, inH = 0;
        if (copyBitmapToRgb(env, inputBitmap, inRgb, inW, inH) && inW > 0 && inH > 0) {
            const char* effectiveBackend = (backend && backend[0]) ? backend : "default";
            LOGI("Starting ESRGAN upscale: %s (%dx%d, factor=%d, tile=%d, backend=%s)",
                 esrganPath, inW, inH, upscaleFactor, tileSize, effectiveBackend);
            uint8_t* outRgb = nullptr;
            int outW = 0, outH = 0;
            const bool ok = api->upscale(
                esrganPath,
                inRgb.data(),
                inW,
                inH,
                static_cast<uint32_t>(upscaleFactor),
                tileSize,
                0,
                effectiveBackend,
                &outRgb,
                &outW,
                &outH);
            if (ok && outRgb && outW > 0 && outH > 0) {
                LOGI("ESRGAN upscale succeeded: %dx%d -> %dx%d", inW, inH, outW, outH);
                jclass bitmapClass = env->FindClass("android/graphics/Bitmap");
                jclass configClass = env->FindClass("android/graphics/Bitmap$Config");
                if (bitmapClass && configClass) {
                    jfieldID argb8888Field = env->GetStaticFieldID(configClass, "ARGB_8888", "Landroid/graphics/Bitmap$Config;");
                    jobject argb8888 = argb8888Field ? env->GetStaticObjectField(configClass, argb8888Field) : nullptr;
                    jmethodID createBitmapMethod = env->GetStaticMethodID(
                        bitmapClass,
                        "createBitmap",
                        "(IILandroid/graphics/Bitmap$Config;)Landroid/graphics/Bitmap;");
                    if (createBitmapMethod && argb8888) {
                        jobject newBm = env->CallStaticObjectMethod(bitmapClass, createBitmapMethod, outW, outH, argb8888);
                        if (newBm && copyRgbToBitmap(env, newBm, outRgb, outW, outH, 3)) {
                            resultBitmap = newBm;
                        } else if (newBm) {
                            LOGE("Failed to copy upscaled RGB into Bitmap");
                        }
                    }
                }
                api->free_image(outRgb);
            } else {
                const char* err = api->last_error ? api->last_error(nullptr) : "upscale failed";
                gLastError = err ? err : "ESRGAN upscale failed";
                LOGE("ESRGAN upscale failed: %s", gLastError.c_str());
            }
        } else {
            gLastError = "Failed to extract RGB from input bitmap";
            LOGE("%s", gLastError.c_str());
        }
    } else {
        gLastError = "Cannot upscale: engine API or parameters invalid";
        LOGE("Cannot upscale: api=%p upscale=%p path=%p inputBitmap=%p",
             api, api ? reinterpret_cast<void*>(api->upscale) : nullptr, esrganPath, inputBitmap);
    }

    if (cleanupHandle && handle) {
        dlclose(handle);
    }
    if (esrganPath) env->ReleaseStringUTFChars(esrganPathStr, esrganPath);
    if (backend) env->ReleaseStringUTFChars(backendStr, backend);
    return resultBitmap;
}

}  // extern "C"
