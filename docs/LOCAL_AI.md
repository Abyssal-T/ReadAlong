# Local and cloud audiobook analysis

## Local runtime

- Runtime: llama.cpp, pinned to commit `050ee92d04c2e1f639025786dea701c70e7d4204`.
- GGML: reuses the app's existing GGML 0.15.3 targets so Qwen3-TTS and text analysis do not ship duplicate GGML backends.
- Model: [LM-Kit Qwen3 0.6B Instruct GGUF](https://huggingface.co/lm-kit/qwen-3-0.6b-instruct-gguf/blob/main/Qwen3-0.6B-Q4_K_M.gguf), Q4_K_M, approximately 484 MB, Apache-2.0.
- SHA-256: `2b1a7ed56061ad1275847412f61e8e009ada37ef865dccc25747dcc76eea9811`.
- Model weights are downloaded only after the user taps Download. They remain in app-private storage and are excluded from Android backup and project archives.
- The local engine uses a 4,096-token context, bounded chapter excerpts, one inference at a time, and unloads the model after each analysis to release memory. It requires at least 4 GB total device RAM and 1.25 GB currently available before loading.
- Each local result records the model hash, exact llama.cpp commit, CPU backend, context size, app/device build fingerprint, and creation time. Gemini results record the configured model and Interactions API provenance.
- Provider reconciliation retains both complete structured provider results per compared chunk, the source EPUB fingerprint, differences, and user review decisions.
- Before local providers can be selected for generation, the app runs an on-device smoke test that validates generated JSON and quote provenance. The pass is recorded against the app build and device runtime fingerprint and must be repeated after an app update, model replacement, or device migration.
- The JNI boundary converts UTF-16/UTF-8 explicitly so non-ASCII book text is preserved.

## Provider modes

- **Cloud first:** submit cloud analysis; when the local model is installed, verify the saved cloud result locally.
- **Local first:** run on-device analysis; cloud fallback occurs only when the user explicitly enables it.
- **Hybrid:** requires both providers and compares their outputs.
- **Local only:** never sends chapter text to the cloud.
- **Cloud only:** does not invoke local inference.

Cloud permission and fallback permission are independent preferences. A disabled cloud permission blocks cloud requests even when fallback is enabled.

## Validation and reconciliation

Local output must pass JSON schema checks, chapter identity checks, confidence bounds, known-cast ID checks, and verbatim dialogue-quote checks before it is saved. Local output cannot invent cast IDs. Provider comparisons retain the per-chunk evidence and user review decisions; they do not silently replace canonical identities or manually confirmed speaker assignments.

## Limitations

The 0.6B model is intentionally a small on-device analysis/verifier, not a substitute for a larger cloud model on every chapter. Its quality and throughput must be measured on real books and target devices. No performance or quality claim is made until those benchmarks pass. Hybrid verification is limited to excerpts that fit the 4K context; larger cloud chunks are saved normally and report that local verification was skipped rather than comparing different text ranges.

Builds require recursive Git submodule checkout so `external/llama.cpp` is present.
