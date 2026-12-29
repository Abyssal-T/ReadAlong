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

The first implementation milestone is a safe chunk-capture hook at the streaming boundary. It must preserve normal playback and must not write or export any audio until the user explicitly starts a capture job. See [TARGET_ANALYSIS.md](TARGET_ANALYSIS.md) for the verified 1.7.42 code path and unresolved questions.

## Build target

Use the official [Morphe patches template](https://github.com/MorpheApp/morphe-patches-template) and its `buildAndroid` task to generate an `.mpp` bundle. Apply that bundle to the user's original, unmodified ElevenReader APK with Morphe Desktop/Manager. Do not commit the APK, app decompilation, account data, or generated audio to this repository.
