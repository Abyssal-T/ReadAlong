# ElevenReader 1.7.42 target analysis

This document records observations from the user-provided APK/decompiler output. It is not a claim that the patch is already implemented.

## Confirmed stream model

### Audio chunk object

Class: `io.elevenlabs.data.model.response.EnrichedAudioChunk`

Observed fields/accessors:

- `Alignment alignment`
- `String audio`
- `boolean isFinal`
- `List<WebSocketSpeaker> speakers`
- `boolean isModeratedText`
- `getAudio()`, `getAlignment()`, `isFinal()`, `getSpeakers()`

The audio payload is represented as a string and decoded by the app with `hh1.b(audio)` into its internal byte-buffer type.

### Live stream session

Class: `io.elevenlabs.data.services.WssStreamingSession`

The constructor selects a chunk source based on the URI:

- `offlineRead://...` uses `OfflineChunkFlowFactory`.
- Other URIs use `StreamingApiChunkFlowFactory`.

The session collects `EnrichedAudioChunk` values in `WssStreamingSession.AnonymousClass1.AnonymousClass4.emit(...)`. It decodes the audio payload, appends audio bytes to its internal queue, updates alignment timing, tracks speakers, and observes the final-chunk flag.

This collector is the strongest currently identified candidate for a capture hook because it sees the structured chunk and its alignment before the session's audio queue is consumed by the player.

### Offline download subsystem

Relevant classes:

- `io.elevenlabs.data.services.OfflineReadsServiceImpl`
- `io.elevenlabs.data.worker.OfflineReadsDownloader`
- `io.elevenlabs.data.services.OfflineChunkFlowFactory`
- `io.elevenlabs.domain.model.OfflineChapterData`

The offline downloader contains chapter conversion/download methods and database-backed offline-read records. The inspected methods accept ElevenReader read identifiers, chapter identifiers/indices, voice identifiers, and download settings. The decompiler could not reconstruct several coroutine method bodies, so the exact service request sequence remains to be verified from smali.

**Not established:** that this offline-download subsystem accepts a locally imported EPUB as an arbitrary text source. It must not be treated as the solution until that path is demonstrated.

## Proposed implementation order

1. Fingerprint the exact `WssStreamingSession` chunk collector in the 1.7.42 APK and add a no-op-compatible hook.
2. Implement opt-in chunk persistence in an app-private directory. Record the source read/chapter identity, chunk order, final marker, and alignment alongside each chunk.
3. Determine how a user-imported EPUB is represented in the app's streaming request and whether the normal generation API accepts arbitrary imported chapter text.
4. Add a resumable chapter queue only after the source-text and request path are confirmed.
5. Add an M4B assembly/export stage that validates every chapter, preserves chapter boundaries, embeds metadata/cover art, and writes to a user-selected destination.
6. Validate on the target phone, including interruption/restart, storage pressure, long books, and incomplete/failed chapter handling.

## Constraints and open questions

- A chunk-capture hook only saves audio that ElevenReader actually generates. It does not by itself make the service generate faster than playback or create an API for arbitrary EPUB chapters.
- Generation throughput, quota behavior, supported imported-book paths, and whether chapter generation can run without real-time playback must be measured on the account/app flow.
- The patch must respect account entitlements, quota, service limits, and any content protections. It must not bypass DRM, subscription checks, paywalls, or credits.
- The user expects a book-scale workflow (thousands of chapters and hundreds of hours). The design therefore needs bounded queues, incremental disk writes, restart recovery, and M4B assembly that does not load the whole book into memory.
