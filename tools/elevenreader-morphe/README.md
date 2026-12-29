# ElevenReader Morphe patches

Experimental Morphe patch project for the ElevenReader Android app. This work is kept on the `elevenreader-morphe-patches` branch and does not change ReadAlong's main branch.

## Target

- App: ElevenReader Android
- Inspected build: 1.7.42
- Package: `io.elevenlabs.readerapp`
- Primary device for validation: Samsung Galaxy S23 Ultra (SM-S918U)

## Goal

Add an in-app workflow that can queue the chapters of a user-imported EPUB, capture audio chunks produced by ElevenReader's own supported narration flow, persist each completed chapter with its alignment data, recover interrupted work, and assemble a chaptered M4B with metadata and cover art.

The patch must use the app's normal account, subscription, quota, and generation permissions. It must not bypass paywalls, credits, DRM, or service-side limits.

## Current status

Research/scaffolding only. No installable patched APK or Morphe `.mpp` has been produced yet.

The current implementation direction is to reuse ElevenReader's existing `downloadAllChapters` service for the selected imported read, then export the completed offline TTS cache to a chaptered M4B. This is preferable to capturing live playback because the app already has a background conversion/download pipeline and stores structured audio chunks with alignment. The built-in path explicitly blocks free-plan accounts and enforces its conversion/credit limits; the patch will preserve those checks. See [TARGET_ANALYSIS.md](TARGET_ANALYSIS.md) for the verified 1.7.42 code path and remaining validation work.

## Build target

Use the official [Morphe patches template](https://github.com/MorpheApp/morphe-patches-template) and its `buildAndroid` task to generate an `.mpp` bundle. Apply that bundle to the user's original, unmodified ElevenReader APK with Morphe Desktop/Manager. Do not commit the APK, app decompilation, account data, or generated audio to this repository.
