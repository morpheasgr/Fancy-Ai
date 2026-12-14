# Fancy AI

> **A completely private, offline-first AI world living entirely on your Android device.**  
> Characters who chat, remember, call, post, play, and create — with local AI at the center.

Fancy AI is a fully on-device ecosystem designed to run local language models, image diffusion generators, and speech synthesis directly on Android hardware without requiring an internet connection or cloud subscriptions.

---

## Screenshots

<p align="center">
  <img src="branding/screenshots/screenshot_2.png" width="31%" />
  <img src="branding/screenshots/screenshot_3.png" width="31%" />
  <img src="branding/screenshots/screenshot_4.png" width="31%" />
</p>
<p align="center">
  <img src="branding/screenshots/screenshot_5.png" width="31%" />
  <img src="branding/screenshots/screenshot_6.png" width="31%" />
  <img src="branding/screenshots/screenshot_7.png" width="31%" />
</p>

---

## Key Highlights

- **100% Offline & Private:** Your conversations, generated photos, character memories, and voice samples never leave your device.
- **On-Device LLMs:** Run open-weights language models locally via GGUF (llama.cpp) and LiteRT backends. Cloud API keys (OpenRouter, DeepSeek, Anthropic, OpenAI) remain completely optional.
- **Local Diffusion Studio (Aura):** Generate images offline using Stable Diffusion 1.5, SDXL, and FLUX.2 Klein models. Features on-device `.safetensors` to `.mnn` conversion, LCM acceleration, and ESRGAN upscaling.
- **Local Voice & Speech:** Talk with characters using on-device Speech-to-Text (Whisper, Zipformer) and realistic Text-to-Speech (Kokoro, Pocket, Supertonic).
- **Persistent Character Memory:** Instant lexical recall with multilingual keyword ranking, allowing characters to remember past conversations and context with no model download.
- **Living Character World:** Simulated messaging, multi-character group chats, simulated social networks (*Ustagram*, *Rebbit*, *Y*), and character generation.
- **Linux Terminal Subsystem:** Integrated PRoot sandboxed Linux environment and terminal emulator inside the app.

---

## Architecture & Project Structure

The project is structured into modular Android and C++/Rust libraries:

```text
├── app/          # Jetpack Compose UI, Material 3, navigation, and controllers
├── engine/       # Core LLM inference engines (llama.cpp, LiteRT) and tokenizers
├── image/        # Aura diffusion engine, on-device SafeTensor converter, ESRGAN upscaler
├── voice/        # Local STT (Whisper, Zipformer) and TTS (Kokoro, Pocket, Supertonic)
├── terminal/     # PRoot-based sandboxed Linux subsystem and terminal UI
├── vision/       # Image processing and vision pipeline
└── tools/        # DiT engine patches and model export utilities
```

---

## Hardware Acceleration

- **CPU:** Highly optimized NEON assembly paths for broad compatibility across 64-bit ARM devices (`arm64-v8a`).
- **GPU (OpenCL / Vulkan):** Supported on compatible Adreno and Mali GPUs for image diffusion and neural network layers.
- **Qualcomm Snapdragon NPU:** Support for Hexagon NPU hardware pipelines on compatible Snapdragon chipsets.

---

## Getting Started

### Prerequisites

- **JDK:** Java 21
- **Android SDK:** Platform `android-37.0`, build-tools 37.0.0 (compileSdk/targetSdk 37, minSdk 33)
- **Android NDK:** `30.0.16248370`, CMake `4.1.2` (from the SDK manager)
- **Hexagon SDK:** 6.7.0.0 Community Edition, e.g. from
  `https://github.com/snapdragon-toolchain/hexagon-sdk/releases` (unpack it and point
  `HEXAGON_SDK_ROOT` or `hexagon.sdk.dir` in `local.properties` at the versioned folder)

### Clone & Open

```bash
git clone https://github.com/marpogiii-code/Fancy-Ai.git
cd Fancy-Ai
```

### DiT engine source (FLUX.2 / Z-Image / Qwen Image)

```bash
./tools/dit_engine/fetch-source.sh
```

This fetches the pinned stable-diffusion.cpp + ggml commits. Without it the build still
succeeds, but the DiT image models will not load.

### Build via Command Line

```bash
./gradlew assembleDebug
```

The `Build APK` GitHub Actions workflow does all of the above and uploads the debug APK
as a run artifact.

---




