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

This branch includes the architecture contract, strict job-payload validator, manually dispatchable workflow, and the first Android persistence and dispatch slices. The generator uses a separate Room database so it cannot invalidate or destructively migrate the existing ReadAlong library database. It stores projects, chapters, cast identities, voice profiles, segments, jobs, and append-only events. Segment audio is written to app-private storage using content-addressed filenames; the file is flushed and verified before the Room checkpoint is committed. Replanning a segment with the same stable source key returns the existing row instead of resetting its completed state.

The Android app also has an AES-GCM GitHub-token vault backed by a non-exportable Android Keystore key and a narrow GitHub Actions REST client for manual workflow dispatch and recent-run polling. The client sends only project/job metadata and a short-lived HTTPS payload URL plus checksum; it never embeds credentials in the APK. Settings now exposes an initial generator setup screen to securely save the GitHub token, check recent workflow runs, and create/resume a local project from an EPUB already imported into ReadAlong. Chapter indexing reads existing EPUB TOC metadata or scans spine groups through bounded 200-block database pages; it does not load the full block list into memory. A separate chapter reader fetches only a caller-requested bounded page or a character-capped text chunk (up to 60,000 characters) inside one chapter's source range. It can resume in the middle of a source block, so later Gemini analysis can stream long chapters instead of materializing the whole book. A smaller-page instrumentation test covers page boundaries and fallback spine grouping. Instrumentation tests cover checksum rejection, local audio verification, idempotent segment planning, and token-vault save/read/clear.

The workflow runs the Python contract tests, JVM alignment tests, and compiles both the GitHub debug APK and its instrumentation-test APK; the current workflow also runs generator persistence tests on an Android emulator. Its current worker still validates contracts only; it does not generate speech. The phone now has a shared AES-256-GCM payload format, an encrypted-at-rest key vault, a pre-signed HTTPS PUT uploader, and a submission coordinator that persists job state, encrypts and uploads payloads, dispatches GitHub metadata, and suppresses duplicate submitted jobs. The worker verifies the encrypted bytes' SHA-256, authenticates/decrypts the envelope using the GitHub Actions secret, and validates the decrypted job schema without logging its contents. The generator setup screen can generate/copy the key and explains how to add it as the repository secret `GENERATOR_PAYLOAD_KEY_B64`. A concrete transfer-broker endpoint that issues the pre-signed PUT/GET URLs is still not selected or implemented. A structured Gemini Interactions API adapter is also implemented with `store=false`, bounded excerpt input, schema-constrained JSON, known-cast ID validation, and mocked tests; it defaults to `gemini-3.8-flash` but is not yet invoked by the worker. The phone repository can also create deterministic provisional speaker IDs from normalized character names; unknown gender presentation defaults to neutral, and an already confirmed cast identity is never overwritten by provisional discovery. The existing `EpubAligner` now exposes per-word anchors using the recognizer's actual `TranscriptWord` timestamps. `GeneratorSegmentAligner` can transcribe generated audio in bounded 30-second windows with ReadAlong's offline Whistle engine, map the real times to source text, enforce a minimum coverage threshold, and persist the alignment JSON. This is an on-device ASR-assisted post-processing path, not yet a dedicated forced-aligner job in GitHub Actions. Gemini worker execution/result return, Qwen GPU job execution, dedicated forced alignment, M4B export, and the production generation/cast-editing UI remain unimplemented. GitHub-hosted runners are not assumed to provide a suitable GPU for Qwen inference; the eventual worker will need a configured external inference endpoint or a separately managed GPU runner.

## Next slices

1. Configure/implement the short-lived transfer broker that returns pre-signed PUT and GET URLs, then connect its response to the existing encrypted uploader and workflow dispatcher.
2. Add Wire the Gemini adapter into bounded chapter-analysis jobs, persist the result through the temporary transfer path, and connect Gemini entity results to the deterministic provisional speaker registry and persistent chapter/cast memory.
3. Connect the Qwen VoiceDesign/Base adapter to a configured GPU worker and return the synthetic reference plus reusable prompt to the phone.
4. Add resumable segment generation and verified local result ingestion.
5. Decide whether the existing Whistle-based word timing is sufficient for production or add a dedicated forced-aligner job; then add audio QC and local M4B export.
6. Add the production UI and end-to-end tests using one chapter, one narrator, and two characters.
