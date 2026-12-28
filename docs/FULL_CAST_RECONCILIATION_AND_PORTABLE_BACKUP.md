# Full-Cast AI Reconciliation and Portable Project Exchange

## Goals

ReadAlong must support cloud analysis, on-device analysis, and a hybrid workflow without creating separate cast lists or separate project histories. The original EPUB is immutable source evidence. AI output is a proposal, not ground truth.

## AI provider strategy

The current cloud path is the existing GitHub Actions + Gemini chapter-analysis pipeline. Keep that path and its resumable 60,000-character chunking.

The on-device analysis path must be a separate inference provider behind the same request/result contract. It must:
- run without network access in Local-only mode;
- load model files from phone storage, never bundle multi-hundred-MB weights in the APK;
- verify model file hashes and required free storage before installation;
- support cancellation, bounded context, progress, and memory-pressure fallback;
- expose model identity/version, runtime, quantization, and hardware backend in provenance;
- never send prompts or book text to a cloud provider unless the user selected a mode that permits it.

Do not use the existing Qwen3-TTS speech model as if it were a text-analysis model. Speech synthesis and language-model analysis are separate capabilities.

### Runtime selection

The current implementation uses the pinned llama.cpp native runtime with the Qwen3 0.6B Instruct Q4_K_M GGUF model for Local-only chapter analysis and optional cloud-result verification. It uses CPU inference with one active context, a 4,096-token window, bounded excerpts, memory checks, resumable model downloads, and model SHA-256 verification. The model is downloaded separately from the APK and is excluded from backups and project archives. The runtime and model revisions are recorded in each local result's provenance.

Do not assume NPU support from the Snapdragon brand alone. Optional acceleration can be evaluated later, but CPU remains the supported fallback. The exact model/runtime combination still requires offline inference, speed, thermal, and quality validation on the target phone before release.

## Modes and execution order

- **Cloud first:** Gemini proposes initial entities, aliases, dialogue, and speaker assignments. Local analysis independently audits those results.
- **Local first:** the local model proposes results; cloud assistance is only available when explicitly enabled.
- **Hybrid:** run both providers and compare their structured outputs.
- **Local only:** no network requests for analysis; provider failure must not silently fall back to cloud.
- **Cloud only:** use the configured cloud path; local verification is optional and must be visible.

The app defaults to Local only: book text stays on the phone and no cloud fallback is permitted. Cloud first, Local first with an explicitly enabled fallback, Hybrid, and Cloud only are opt-in modes with visible provider selection.

## Reconciliation contract

Persist each provider's raw structured result separately before merging. A reconciliation record includes:
- project, chapter, chunk, and source fingerprint;
- provider name, model/runtime version, configuration, and timestamp;
- entity candidate IDs, canonical names, aliases, and source evidence;
- dialogue quote, source offsets when available, proposed speaker ID, confidence, and evidence;
- normalized field-by-field differences;
- resolution state: accepted, rejected, or needs-review;
- user correction and correction timestamp.

Never resolve conflicts by averaging confidence scores or blindly preferring the larger model. Apply these rules:

1. Confirmed user identity locks and manual speaker reviews always win.
2. Existing canonical ReadAlong cast IDs are reused; do not create a second cast roster.
3. Exact source quote validation is mandatory before a dialogue candidate can be planned.
4. A speaker ID must refer to a current non-narrator cast member.
5. High-confidence agreement may be accepted only after deterministic source and identity checks.
6. One-provider-only candidates remain provisional until evidence checks pass.
7. Conflicting speaker identities, overlapping quote spans, ambiguous aliases, and unsupported quotes require review.
8. Rejected and superseded candidates remain in the audit history; they do not overwrite confirmed decisions.
9. Corrections feed later chapter analysis as canonical cast context, without rewriting the EPUB prose.

## Portable project archive

A project export is distinct from the final M4B export. It must include:
- versioned manifest and mandatory source EPUB copy/fingerprint, so chapter offsets can be rebuilt and verified;
- original source audiobook audio and diarization/transcription checkpoints, so narrator recovery can resume after import without re-selecting the original file;
- generator project and chapter metadata;
- provider results, provenance, resumable cursors, and per-chunk comparison evidence;
- canonical cast, aliases, identity locks, voice profiles, and user corrections;
- planned segments, speaker IDs, generated audio, hashes, and real word alignments;
- generated voice assets and reusable prompts where licensing permits;
- final M4B exports and metadata.

The archive must not contain GitHub tokens, Gemini API keys, encryption keys, or other secrets. Re-link cloud credentials on the destination device.

### Import behavior

- Validate archive magic, manifest version, path traversal, entry count, expanded size, per-file size, and checksums before writing.
- Stage into a temporary project directory.
- Match source EPUB by fingerprint; report mismatches rather than silently attaching analysis to a different edition.
- Restore the source audiobook into app-private storage and reissue an internal FileProvider URI so narrator recovery remains portable.
- Refuse an existing project ID rather than overwriting or silently merging it. Import is additive and transactional.
- Preserve every identity and reference within the imported project; the source project ID is retained.
- A future merge/remap workflow must be explicit and reviewable; it is not currently part of this import path.
- Verify every audio file and alignment against its SHA-256 before marking it available.
- Commit staged data transactionally; keep the original archive and a rollback snapshot until verification succeeds.
- Support project-only export/import and full-device backup/restore as separate operations.

## Debugging and provenance

Operational logs should include lifecycle, provider selection, model load/unload, job start/finish/failure, import/export validation, reconciliation outcomes, retries, and audio/alignment verification. Never log book prose, full prompts, audio bytes, API keys, passwords, or bearer tokens. Provide an explicit opt-in diagnostic bundle if sensitive source excerpts are ever needed for a support case.

## Completion gates

- [ ] Cloud, local, and hybrid providers share one stable request/result contract.
- [ ] Local model installation, checksum validation, deletion, and offline inference work on a real supported phone.
- [ ] Provider benchmark suite measures schema validity, quote grounding, cast resolution, speaker precision/recall, memory, speed, and thermal behavior.
- [ ] Reconciliation audit history and review UI are persisted and tested.
- [ ] Project archive round-trip tests cover generated audio, word timing, cast identity, and corrections.
- [ ] Malformed, oversized, corrupt, and path-traversal archives are rejected without modifying live data.
- [ ] Full backup restore is tested with an existing library and a rollback path.
- [ ] Device-level instrumentation tests pass before release.
