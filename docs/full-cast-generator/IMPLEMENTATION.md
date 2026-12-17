# Full-Cast Audiobook Generator — Implementation Plan

This feature extends ReadAlong. It does not replace the existing player, EPUB reader, transcript display, or word-alignment system.

## Locked deployment decisions

- **Processing:** GitHub Actions. Work is submitted as small, independently retryable jobs. The phone controls and monitors production.
- **Voice creation:** Qwen3-TTS VoiceDesign is the source of every character voice. For consistency across many passages, generate and save a short synthetic reference with VoiceDesign, then create a reusable Qwen Base voice prompt from that generated reference. This is voice-design-based reuse, not cloning from an existing M4B. Existing-M4B voice cloning is not part of the selected workflow.
- **Persistent storage:** Android phone. The phone's app-private storage and Room database are authoritative for the project, cast, checkpoints, generated audio, alignments, and exports.
- **GitHub is not permanent storage.** Workflow workspaces and artifacts are temporary transfer/execution surfaces. The app must download and verify outputs before marking work complete locally.

## Production pipeline

1. Import and fingerprint a DRM-free EPUB.
2. Parse it incrementally and persist stable chapter/block/paragraph IDs on the phone.
3. Ask Gemini to analyze one bounded chapter window at a time. Persist structured analysis and story memory locally.
4. Resolve speakers against a persistent cast registry. Unnamed but potentially recurring speakers receive stable provisional IDs and deterministic provisional voice assignments. Anonymous incidental speakers use a separate neutral pool.
5. Create/reuse a Qwen VoiceDesign profile for each cast identity. Generate a short, neutral synthetic reference passage from the designed persona, then use Qwen Base to create a reusable prompt from that synthetic reference. Store the design prompt, reference WAV, reference transcript, model/provider versions, reusable-prompt metadata, and profile fingerprint on the phone. Reuse that voice prompt for every segment assigned to the character.
6. Split dialogue/narration into bounded segments with exact source text and stable IDs.
7. Dispatch each segment as an independent GitHub job. The workflow calls configured provider adapters; secrets remain in GitHub Actions secrets and are never embedded in the APK or committed.
8. Return audio and metadata. The phone verifies checksums, atomically stores the audio, then commits the segment checkpoint in Room.
9. Align generated speech against the exact source text. Store word timings against stable EPUB IDs. Never distribute duration evenly across words.
10. Run audio/text quality checks, then assemble a chapter or complete M4B from locally stored segments.

## Recovery and durability rules

- A segment is complete only after its audio is downloaded, checksum-verified, atomically moved into app-private storage, and its database row committed.
- A retry uses the same stable segment ID and idempotency key. Completed segments are skipped.
- A failed or cancelled workflow never clears completed local segments.
- Regenerating a voice invalidates only segments using that voice. Alignment-only changes do not regenerate audio. M4B rebuilds do not regenerate speech.
- Workflow artifacts are temporary. The phone must pull any available result before artifact expiration. The app's local project remains the source of truth.
- Keep an append-only event/error history sufficient to explain retries and recovery.

## Job contract (initial version)

The workflow accepts only metadata and a short-lived HTTPS payload URL. It must not accept EPUB/audio bytes as workflow-dispatch inputs. The phone will prepare a bounded, encrypted job payload and upload it to a configurable short-lived transfer endpoint. The endpoint is transport only: it must not be treated as project storage.

Required dispatch metadata:
- `project_id`
- `job_id`
- `operation`
- `payload_url`
- `payload_sha256`

The worker validates the payload digest and schema before doing any work. Do not log signed URLs, API keys, source text, or provider responses containing personal data.

## Provider boundaries

- Gemini: chapter analysis, speaker attribution, performance directions, and compact story-memory updates.
- Qwen3-TTS VoiceDesign: create each original character identity from a natural-language voice description. Qwen Base: reuse the synthetic VoiceDesign reference to preserve that identity across segments. No existing audiobook/M4B audio is used as the voice source.
- Alignment: forced alignment against the exact generated audio and original text. Alignment provider is replaceable.
- FFmpeg: chaptered M4B assembly on the workflow runner; the finished M4B is returned to the phone.

No provider API key is committed. Required GitHub secrets will be documented when each provider adapter is implemented.

## Current implementation stage

This commit establishes the architecture contract, a strict job-payload validator, and a manually dispatched GitHub workflow that runs contract tests and validates a payload. It is intentionally not represented as completed TTS generation: the phone-to-runner encrypted transfer adapter, Gemini adapter, Qwen VoiceDesign adapter, forced aligner, and M4B exporter remain the next implementation slices.

## Next slices

1. Add the Android Room entities/repositories and migration for projects, chapters, cast, voice profiles, segments, and job checkpoints.
2. Add phone-side encrypted short-lived payload transfer and GitHub workflow dispatch/status polling.
3. Add Gemini analysis and cast-resolution contracts.
4. Add Qwen VoiceDesign provider adapter, synthetic reference generation, reusable Base prompt creation, and voice preview.
5. Add resumable segment generation and local result ingestion.
6. Add forced alignment, audio QC, and local M4B export.
7. Add end-to-end tests using one chapter, one narrator, and two characters.
