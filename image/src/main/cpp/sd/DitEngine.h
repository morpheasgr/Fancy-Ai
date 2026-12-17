#ifndef DITENGINE_H
#define DITENGINE_H

// Stable C ABI between stable_diffusion_core and libdit_engine.so.
//
// The engine carries stable-diffusion.cpp plus the ggml Hexagon backend, which
// only build for HTP v73+ and want a newer -march than the core. Keeping them
// in a separate shared object lets the core stay buildable for every device we
// support and lets the engine ship next to the models it needs, loaded with
// dlopen from the runtime directory (the same place the QNN libraries and
// their FastRPC skels already live).
//
// Both sides must agree on DIT_ENGINE_ABI_VERSION: the core refuses an engine
// that reports a different one instead of calling through mismatched structs.

#include <cstddef>
#include <cstdint>

#ifdef __cplusplus
extern "C" {
#endif

#define DIT_ENGINE_ABI_VERSION 21

// Name of the single symbol the core resolves after dlopen.
#define DIT_ENGINE_ENTRY_SYMBOL "dit_engine_get_api"

typedef struct dit_ctx dit_ctx;

typedef struct {
  const char *path;
  float multiplier;
} dit_lora_spec;

typedef enum {
  DIT_MODEL_Z_IMAGE = 0,
  DIT_MODEL_FLUX2_KLEIN = 1,
  DIT_MODEL_QWEN_IMAGE_2_1 = 2,
  DIT_MODEL_MOSS = 3,
  DIT_MODEL_KREA2 = 4,
  DIT_MODEL_FLUX1 = 6,
  DIT_MODEL_ANIMA = 7,
  DIT_MODEL_SD15 = 8,
  DIT_MODEL_SDXL = 9,
  // Video models, generated through generate_video().
  DIT_MODEL_WAN = 10,
  DIT_MODEL_MINIMAX_H3 = 11,
  DIT_MODEL_LINGBOT = 12,
  DIT_MODEL_HUNYUAN_VIDEO = 13,
  // Image again: Ideogram 4 (Qwen3-VL-8B encoder, FLUX.2 VAE).
  DIT_MODEL_IDEOGRAM4 = 14,
  // MiniMax H3 Image (Qwen3-VL-4B through ClipProj, its own image VAE).
  DIT_MODEL_H3_IMAGE = 15,
} dit_model_kind;

typedef struct {
  dit_model_kind kind;
  // Monolithic single-checkpoint path (SD 1.5, SDXL, or single GGUF/safetensors)
  const char *model_path;
  // Weight files. llm_vision_path is only required for native image editing
  // with a vision-language text encoder (currently Qwen Image 2.1).
  const char *diffusion_model_path;
  const char *llm_path;
  const char *llm_vision_path;
  // T5-XXL text encoder for Flux-family pipelines (Flux.1, Chroma via T5CLIPEmbedder).
  // When set, llm_path may be NULL.
  const char *t5xxl_path;
  // CLIP-L text encoder for plain Flux.1 / SDXL pipelines. NULL when unused.
  const char *clip_l_path;
  // OpenCLIP-G text encoder for SDXL pipelines. NULL when unused.
  const char *clip_g_path;
  const char *vae_path;
  // Optional Tiny AutoEncoder (TAESD / TAEF1 / TAEF2 / TAEQwen) for fast latent previews.
  const char *taesd_path;
  // ggml device spec, e.g. "HTP0" for the Hexagon NPU or "CPU".
  const char *backend;
  // Where to keep model parameters, e.g. "te=disk" to stream the text encoder
  // instead of holding it resident. Empty or NULL leaves the engine default.
  const char *params_backend;
  const char *max_vram_gib;
  // Preferred GPU for auto-fit placement, e.g. "GPUOpenCL" or "HTP0".
  // NULL lets the engine choose. auto_fit_max_ram_gib 0 uses detected RAM.
  const char *auto_fit_backend;
  float auto_fit_max_ram_gib;
  int n_threads;
  bool flash_attn;
  bool vae_conv_direct;
  // Wan 2.2 A14B low-noise expert lives in diffusion_model_path; this is the
  // high-noise expert. NULL for single-expert models.
  const char *high_noise_diffusion_model_path;
  // Audio VAE for video models that generate sound (MiniMax H3). NULL when unused.
  const char *audio_vae_path;
  // When true and vae_path is NULL, taesd_path decodes the final output
  // instead of only previews (Tiny video autoencoders for Wan / H3).
  bool tae_decodes;
} dit_ctx_params;

typedef struct {
  const char *prompt;
  const char *negative_prompt;
  int clip_skip;
  int width;
  int height;
  int steps;
  float cfg_scale;
  // Distilled guidance for models that expose a guidance embedding. Other
  // architectures ignore it; this is not the same knob as cfg_scale.
  float guidance;
  int64_t seed;
  const char *sample_method;
  const char *scheduler;
  // LoRA adapters applied dynamically at runtime
  const dit_lora_spec *loras;
  int lora_count;
  // img2img: RGB8, init_width * init_height * 3 bytes, NULL for txt2img.
  const uint8_t *init_image_rgb;
  int init_width;
  int init_height;
  float denoise_strength;
  // inpaint: single-channel mask, mask_width * mask_height bytes. White
  // pixels are regenerated and black pixels retain the init image. NULL for
  // plain txt2img/img2img.
  const uint8_t *mask_image;
  int mask_width;
  int mask_height;
  // Native DiT edit conditioning. Unlike init_image_rgb these images remain
  // clean reference latents and do not shorten the sampling schedule. Any
  // count is accepted; each one lengthens the DiT sequence.
  const uint8_t *const *reference_images_rgb;
  const int *reference_widths;
  const int *reference_heights;
  int reference_image_count;
  // VAE tiling for resolutions whose full decode does not fit; 0 disables.
  int vae_tile_size;
  float vae_tile_overlap;
  // Step caching mode ("disabled", "easycache", "ucache", "dbcache",
  // "taylorseer", "cache-dit", "spectrum"). NULL or "disabled" disables caching.
  const char *cache_mode;
} dit_gen_params;

typedef struct {
  const char *prompt;
  const char *negative_prompt;
  int width;
  int height;
  int steps;
  float cfg_scale;
  int64_t seed;
  const char *sample_method;
  const char *scheduler;
  // Flow shift for flow-matching video models; 0 keeps the model default.
  float flow_shift;
  const dit_lora_spec *loras;
  int lora_count;
  // Optional start frame for image-to-video, RGB8. NULL for text-to-video.
  const uint8_t *init_image_rgb;
  int init_width;
  int init_height;
  // Optional last frame (first/last-frame interpolation), RGB8.
  const uint8_t *end_image_rgb;
  int end_width;
  int end_height;
  float strength;
  int video_frames;
  int fps;
  // Wan 2.2 A14B: sigma at which sampling hands over from the high-noise to
  // the low-noise expert; 0 keeps the engine default.
  float moe_boundary;
  int high_noise_steps;
  float high_noise_cfg_scale;
  int vae_tile_size;
  float vae_tile_overlap;
  const char *cache_mode;
} dit_video_params;

// Called for sampling and for long auxiliary work so callers can still cancel
// while weights/VAE tiles are running. total_steps is the effective sampling
// step count during sampling, and 0 during auxiliary work. Returning false
// asks the engine to cancel the generation.
typedef bool (*dit_progress_cb)(int step, int total_steps, float step_seconds,
                                void *user_data);

// Per-step preview, RGB8, only when the engine was asked for previews.
typedef void (*dit_preview_cb)(int step, const uint8_t *rgb, int width,
                               int height, void *user_data);

typedef void (*dit_log_cb)(int level, const char *text, void *user_data);

typedef struct {
  int abi_version;

  // Returns NULL on failure; the reason is available from last_error(NULL).
  dit_ctx *(*create)(const dit_ctx_params *params);
  void (*destroy)(dit_ctx *ctx);

  // Writes an interleaved RGB8/RGBA8 image into *out_pixels and its channel
  // count into *out_channels, owned by the engine until free_image(). Returns
  // false on failure or cancellation.
  bool (*generate)(dit_ctx *ctx, const dit_gen_params *params,
                   dit_progress_cb progress, dit_preview_cb preview,
                   void *user_data, uint8_t **out_pixels, int *out_width,
                   int *out_height, int *out_channels);
  void (*cancel)(dit_ctx *ctx);
  void (*free_image)(uint8_t *pixels);

  // Last failure on this context, or the last create() failure when ctx is
  // NULL. Valid until the next call on the same context.
  const char *(*last_error)(const dit_ctx *ctx);

  void (*set_log_callback)(dit_log_cb cb, void *user_data);

  // Preview cadence: 0 disables previews entirely.
  void (*set_preview_interval)(dit_ctx *ctx, int interval);

  bool (*has_device)(const char *name);

  // Converts a model (e.g. safetensors to quantized GGUF) on-device.
  // output_type corresponds to sd_type_t (e.g. 2 for Q4_0, 8 for Q8_0).
  // tensor_type_rules: optional "regex=ggml_type" overrides ("" when unused),
  // e.g. "norm=f32,bias=f32,^(img_in|txt_in)\\.=f16".
  // imatrix_path: optional imatrix file ("" when unused) applied to the quantizers.
  bool (*convert_model)(const char *input_path, const char *vae_path,
                        const char *output_path, int output_type,
                        const char *tensor_type_rules, const char *imatrix_path);

  // Importance-matrix calibration for a subsequent convert_model() call in this
  // process: imatrix_begin resets and enables activation collection (the
  // collector hooks the backend eval callback, so it gathers stats during any
  // generation). imatrix_end writes the collected stats to out_path and stops
  // collection. Stats persist in memory until the process exits, so the
  // follow-up convert_model() in the same process picks them up even with an
  // empty imatrix_path; out_path exists for cross-process reuse.
  bool (*imatrix_begin)(void);
  bool (*imatrix_end)(const char *out_path);

  // Upscales an RGB8 image using an ESRGAN/RealESRGAN model.
  // out_rgb is allocated with malloc and owned by the caller (or freed with free_image).
  // scale_factor: 0 uses model default scale; or explicit factor (e.g. 4).
  // tile_size: tile size for tiled processing to save memory (e.g. 128 or 256; <= 0 for whole image).
  // backend: ggml backend name (e.g. "GPUOpenCL" or "CPU", NULL for default).
  bool (*upscale)(const char *esrgan_path, const uint8_t *in_rgb, int in_width, int in_height,
                  uint32_t scale_factor, int tile_size, int n_threads, const char *backend,
                  uint8_t **out_rgb, int *out_width, int *out_height);

  // Generates a video. *out_frames receives out_frame_count RGB8 frames of
  // out_width x out_height stored back to back (free with free_image). When
  // the model produced sound, *out_audio receives interleaved float samples
  // (free with free_audio; out_audio_samples counts samples per channel),
  // otherwise it is set to NULL.
  bool (*generate_video)(dit_ctx *ctx, const dit_video_params *params,
                         dit_progress_cb progress, dit_preview_cb preview,
                         void *user_data, uint8_t **out_frames, int *out_width,
                         int *out_height, int *out_frame_count, float **out_audio,
                         int *out_audio_samples, int *out_audio_channels,
                         int *out_audio_rate);
  void (*free_audio)(float *samples);
} dit_engine_api;

// The engine's only exported symbol. Returns NULL when the engine cannot serve
// the requested ABI version.
const dit_engine_api *dit_engine_get_api(int requested_abi_version);

typedef const dit_engine_api *(*dit_engine_get_api_fn)(int);

#ifdef __cplusplus
}
#endif

#endif  // DITENGINE_H
