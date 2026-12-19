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

## Existing ReadAlong components

The existing project license remains GPL-3.0. Third-party code retains its respective license and notices.
