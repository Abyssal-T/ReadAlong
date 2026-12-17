# Audiobook generator worker contract

This directory contains the first worker-side contract layer. It does **not** synthesize speech yet.

## Encrypted GitHub transfer

The Android app's `GeneratorJobSubmission` coordinator validates job identity, persists the local checkpoint, encrypts a bounded JSON payload with AES-256-GCM, and stages only ciphertext in a temporary branch in this GitHub repository. GitHub Actions downloads the file from `raw.githubusercontent.com`, checks SHA-256, decrypts/authenticates it, and validates project/job/operation identity. A cleanup step deletes the temporary branch after the workflow job, including failed jobs.

This default path needs no Cloudflare account, object-storage account, or separate broker. The phone's fine-grained GitHub token needs **Actions: read/write** and **Contents: read/write** on this repository. The workflow token receives Contents: write solely to delete the temporary payload branch.

- Plaintext JSON limit: 2 MiB.
- Encrypted envelope limit: 3 MiB.
- Cipher: AES-256-GCM, 12-byte random nonce, 128-bit authentication tag.
- Associated data: `readalong-audiobook-generator:v1`.
- Envelope fields: `schema_version=1`, `encryption=AES-256-GCM`, Base64 `nonce`, Base64 `ciphertext`.
- Dispatch SHA-256 is calculated over the complete encrypted envelope, not the plaintext.
- The worker accepts only the exact raw GitHub URL for the dispatched job's deterministic temporary branch.

The AES key is generated/stored by the Android app's Keystore-backed vault. Copy the same Base64 key into the repository Actions secret named `GENERATOR_PAYLOAD_KEY_B64`. Do not commit it, put it in workflow inputs, or include it in logs. Only ciphertext is committed to the temporary branch.

## GitHub worker execution

The `Audiobook generator` workflow validates and downloads the encrypted payload. For `analyze-chapter`, it calls the Gemini Interactions API using the `GEMINI_API_KEY` repository secret. The model defaults to `gemini-3.8-flash`; optionally set the `GEMINI_MODEL` repository variable to override it. Requests use structured JSON output and `store=false`. The result is uploaded as a seven-day GitHub Actions artifact named `generator-result-<job_id>`. The Android app downloads that artifact, saves the JSON into its local Room chapter record, then attempts to delete the temporary artifact.

Only `validate-project` and `analyze-chapter` are executable in the remote worker today. `design-voice`, `generate-segment`, `align-segment`, and `assemble-m4b` fail closed rather than report fake success. Speech synthesis is being moved onto the Android device using the Qwen native CPU runtime.

Local test command:

```sh
python -m pip install -r requirements.txt
python -m unittest -v
```

## M4B assembly

`m4b_assembler.py` normalizes checksum-verified segment files to mono 24 kHz PCM, concatenates them in validated chapter/segment order, encodes AAC, embeds book metadata and chapter markers, then verifies the resulting M4B with FFprobe before atomically publishing it. Its integration tests use real FFmpeg and generate a small two-chapter M4B. The assembler is not yet wired into the workflow worker or the phone's export UI.

## Current implementation boundaries

- `analyze-chapter`: connected to Gemini and returns a temporary artifact that the phone imports and persists.
- Qwen3-TTS: Android now builds the native CPU runtime and includes on-device VoiceDesign (1.7B Q4_K_M) plus CustomVoice speech generation (0.6B Q4_K_M) using synthetic reference WAVs. Device-level audio quality and speed still need validation.
- Word alignment: the Android app can use the existing offline Whistle recognizer's actual word timestamps and the extended EPUB aligner; this is ASR-assisted timing, not a dedicated forced-alignment model.
- M4B: the FFmpeg assembler and real two-chapter integration tests are implemented, but the worker does not yet download segment audio and invoke it.
- The default transfer path uses encrypted temporary GitHub branches and requires only GitHub Contents/Actions permissions. The Cloudflare transfer broker remains optional.
