# ReadAlong master consolidation plan

This document is the single working inventory for the consolidated `master` branch. It is intentionally evidence-based: an item is not marked complete merely because a screen or interface exists; it must be connected, tested, and usable.

## Product direction

ReadAlong is one Android app with one library and one source of truth for books, reading progress, audio, transcript timing, character identities, voices, and generated exports. The audiobook generator extends the existing reader/player; it must not become a disconnected second app or duplicate data model.

## Consolidation rules

- Reuse existing repositories, Room databases, preferences, services, caches, and navigation before introducing new ones.
- Keep imported EPUB prose immutable. AI may analyze and annotate it, never rewrite it.
- Keep phone storage authoritative for personal books, generated audio, cast, voice profiles, progress, and recovery state.
- Keep cloud jobs bounded, resumable, encrypted, and temporary.
- Preserve user edits and confirmed identities over AI suggestions.
- Use measured acoustic word timestamps. Never fabricate evenly spaced word timing.
- Keep large imports and analysis paged/chunked; do not load a whole large book into memory.
- Every long-running operation needs visible progress, cancellation where safe, retry/recovery, and a useful failure message.
- Every destructive action needs confirmation and a recovery path where feasible.
- Accessibility labels, TalkBack semantics, keyboard/rotary navigation where applicable, and touch targets are part of feature completion.
- Do not merge or publish an installable release while build/tests fail or signing identity is unknown.

## Core areas

### Library and book management
- One library for audiobooks, EPUBs, generated books, and linked reading material.
- Search, sorting, collections, filters, import status, cover handling, duplicate detection, and resilient folder rescans.
- Per-book actions should be discoverable from the book tile, player, and reader without duplicating business logic.
- Add safe bulk operations, undo where practical, clear empty states, and robust handling for missing media.

### Reader and audio player
- Keep one shared playback service and one book-level reading state.
- Provide an explicit, always-visible switch from the reader to the audio player and back.
- Preserve the current book, chapter, audio position, reader position, and playback state when switching.
- The reader already has a Read-only / ReadAlong mode switch; do not confuse that with navigation between reader and player.
- Keep word highlighting tied to saved real timestamps and make stale/missing alignment obvious.
- Reader quality: themes, typography, spacing, margins, orientation, immersive mode, search, contents, bookmarks, selection, manual sync, export, and restoration of the last position.

### Full-cast audiobook generator
- Reuse the canonical character list already shown for the book.
- Keep stable IDs, aliases, locked identities, user notes, evidence, confidence, role, and first/last chapter.
- Require review for ambiguous speakers; never silently turn unknown dialogue into narrator speech.
- Generate stable synthetic voices per narrator/character and invalidate only affected downstream audio when a voice changes.
- Keep chapter analysis bounded and resumable; keep original source passages verifiable.
- Support pause/resume, retry, checkpoints, partial results, and clear per-chapter/per-character status.

### Audio, synchronization, and export
- Support large source audio without reading it all into memory.
- Preserve chapter boundaries, metadata, seek behavior, and timing through M4B export.
- Validate generated segments before assembly and verify output duration, chapters, size, and checksum.
- Keep word-level alignment based on actual ASR output; surface low coverage and repair options.
- Never silently shift source chapter/audio timing.

### Backup, restore, and data safety
- Provide an in-app restore flow for the existing backup format before asking the user to uninstall or replace an installed APK.
- Stage, validate paths and checksums, check available storage and schema compatibility, then commit restore atomically.
- Preserve the backup archive unchanged and retain a rollback point until restore is confirmed.
- Explain external media that must be reselected because it was not included in backup.

### Reliability and quality of life
- Consistent loading, empty, offline, permission-denied, storage-full, and failure states.
- Retry and resume for imports, model downloads, analysis, synthesis, alignment, and exports.
- Explain storage usage and provide safe cleanup of regenerable cache/temp files without deleting source books or user-created data.
- Add diagnostics export with secrets, tokens, private book text, and personal content redacted.
- Add settings search, contextual help, sensible defaults, and reset-to-default controls.
- Keep background work battery-aware and recoverable after process death/reboot.
- Test migration from real older database versions and restore on a non-production install.

## Explicitly requested navigation affordance

A direct reader/player switch is now present in both top bars:
- Reader top bar: headphones action labelled “Audio player”.
- Player top bar: book action labelled “Reader”.
- UI test tags: `switch_to_audio_player` and `switch_to_reader`.

The existing reader's Read-only / ReadAlong selector remains a separate feature.

## Validation gates

1. Static review: no duplicate source of truth, secrets, or destructive unguarded operations.
2. Unit tests: parsing, timing, identity resolution, recovery, export contracts, and navigation state.
3. Android build: GitHub ARM64 debug APK plus JVM and instrumentation test compilation.
4. Emulator/device tests: import, switch reader/player, resume playback, word highlighting, backup/restore, and large EPUB memory behavior.
5. Target-phone tests: Qwen model download, synthesis speed/heat/battery, and complete multi-chapter M4B export.
6. Signing: verify the APK certificate fingerprint against the preserved keystore before installation or update.

## Current known validation limitations

- Permanent signing secret values still need troubleshooting; this is deliberately deferred and must not block code consolidation.
- Qwen3-TTS performance and output quality need target-device testing.
- Local Qwen3 text analysis now has a native llama.cpp CPU runtime, model manager, provenance, and offline/privacy modes; inference quality, latency, memory, and thermal behavior still need target-device benchmarking.
- Portable project export/import is implemented as an additive, checksummed archive. It intentionally refuses duplicate project IDs; cross-project merge/remapping is not implemented.
- Large-EPUB and existing database migration tests need real-device coverage.
- In-app full backup export, staged validation, restart-time restore, and rollback are implemented. End-to-end restore/rollback still needs a physical-device test with an existing library before any uninstall/reinstall advice.
- A successful CI build does not replace physical-device verification.
