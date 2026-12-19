# Third-party notices

## Qwen3 TTS Android JNI wrapper

- Upstream: https://github.com/Danmoreng/qwen3-tts-android
- License: MIT
- Pinned native runtime: https://github.com/Danmoreng/qwen3-tts.cpp/tree/4562731dc612cb87b4cd1eedac275a17d1078773
- The native runtime is included as a recursive Git submodule at `external/qwen3-tts.cpp`; its MIT license is included in that source tree.
- The small Kotlin JNI wrapper copied into this project is covered by the MIT license in `third_party/QWEN3-TTS-ANDROID-LICENSE.txt`.

## Qwen3-TTS model files

- Model repository: https://huggingface.co/CC-TM/Qwen3-TTS-GGUF/tree/9c57e72bc889ca381fe5e463dd9e22e8201e01fa
- License: Apache-2.0 (Qwen3-TTS and tokenizer model weights).
- The app downloads quantized model files directly to app-private storage; model weights are not bundled into the APK.
- Users download the 0.6B Base and 1.7B VoiceDesign Q4_K_M talkers plus the shared Q4_K_M tokenizer on demand.

## Qwen3 text-analysis model

- Model repository: https://huggingface.co/lm-kit/qwen-3-0.6b-instruct-gguf
- Model: Qwen3-0.6B Instruct Q4_K_M GGUF.
- License: Apache-2.0 (Qwen3 model weights).
- The app downloads the model on demand to app-private storage. It is not bundled into the APK or included in backups/project archives.
- The app verifies the downloaded file against SHA-256 `2b1a7ed56061ad1275847412f61e8e009ada37ef865dccc25747dcc76eea9811`.

## llama.cpp local inference runtime

- Upstream: https://github.com/ggml-org/llama.cpp
- License: MIT.
- Pinned revision: `050ee92d04c2e1f639025786dea701c70e7d4204`, included as the recursive Git submodule at `external/llama.cpp`.
- The upstream MIT license is retained in the submodule source tree.

## Existing ReadAlong components

The existing project license remains GPL-3.0. Third-party code retains its respective license and notices.
