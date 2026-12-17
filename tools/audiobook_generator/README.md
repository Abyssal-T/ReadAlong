# Audiobook generator worker contract

This directory contains the first worker-side contract layer. It does **not** synthesize speech yet.

## Encrypted transfer

The Android app's `GeneratorJobSubmission` coordinator validates job identity, persists the local job checkpoint, encrypts a bounded JSON payload with AES-256-GCM, uploads the envelope to a broker-provided pre-signed HTTPS PUT URL, then dispatches only metadata to GitHub Actions. Duplicate submissions for an already submitted job are suppressed. The broker must also provide a separate, short-lived HTTPS GET URL for the GitHub runner.

- Plaintext JSON limit: 2 MiB.
- Encrypted envelope limit: 3 MiB.
- Cipher: AES-256-GCM, 12-byte random nonce, 128-bit authentication tag.
- Associated data: `readalong-audiobook-generator:v1`.
- Envelope fields: `schema_version=1`, `encryption=AES-256-GCM`, Base64 `nonce`, Base64 `ciphertext`.
- Dispatch SHA-256 is calculated over the complete encrypted envelope, not the plaintext.

The AES key is generated/stored by the Android app's Keystore-backed vault. Copy the same Base64 key into the repository Actions secret named `GENERATOR_PAYLOAD_KEY_B64`. Do not commit it, put it in workflow inputs, or include it in logs.

## GitHub worker execution

The `Audiobook generator` workflow downloads the encrypted object without echoing its signed URL, checks the supplied SHA-256, decrypts/authenticates it, and validates the project/job/operation identity. The worker never prints decrypted source text.

For `analyze-chapter`, the worker also calls the Gemini Interactions API using the `GEMINI_API_KEY` repository secret. The model defaults to `gemini-3.8-flash`; optionally set the `GEMINI_MODEL` repository variable to override it. Requests use structured JSON output and `store=false`. The result is uploaded as a seven-day GitHub Actions artifact named `generator-result-<job_id>`. The Android app downloads that artifact after the run succeeds, saves the JSON into its local Room chapter record, then attempts to delete the temporary artifact.

Only `validate-project` and `analyze-chapter` are executable today. `design-voice`, `generate-segment`, `align-segment`, and `assemble-m4b` are recognized by the dispatch contract but the worker now fails closed for them instead of reporting a misleading success. The Qwen adapter itself is implemented and tested without loading model weights, but it still needs a configured CUDA worker and a complete artifact round-trip before those operations can be enabled.

Local test command:

```sh
python -m pip install -r requirements.txt
python -m unittest -v
```

Worker entry point:

```sh
GENERATOR_PAYLOAD_KEY_B64='<same repository secret>' \
python worker.py \
  --payload-file job.encrypted.json \
  --sha256 '<sha256-of-encrypted-file>' \
  --project-id '<project-id>' \
  --job-id '<job-id>' \
  --operation generate-segment
```

## Broker contract still required

The Android uploader deliberately does not assume a particular cloud vendor. A broker must authenticate the phone and issue:
1. A pre-signed HTTPS PUT URL for one encrypted payload object.
2. A distinct pre-signed HTTPS GET URL for the workflow runner.
3. An expiry timestamp long enough for the workflow to start.

The broker/object store is temporary transport only. The phone remains the permanent project/audio store. Configure automatic deletion/short retention on the broker side. Do not send unencrypted EPUBs or audiobook audio through this path.

## M4B assembly

`m4b_assembler.py` normalizes checksum-verified segment files to mono 24 kHz PCM, concatenates them in validated chapter/segment order, encodes AAC, embeds book metadata and chapter markers, then verifies the resulting M4B with FFprobe before atomically publishing it. Its integration tests use real FFmpeg and generate a small two-chapter M4B. The assembler is not yet wired into the workflow worker or the phone's export UI.

## Current implementation boundaries

- `analyze-chapter`: connected to Gemini and returns a temporary artifact that the phone imports and persists.
- Qwen3-TTS: the exact VoiceDesign → Base reusable-prompt adapter is implemented and GPU-gated, but no CUDA runner/provider is configured and the workflow does not invoke it yet.
- Word alignment: the Android app can use the existing offline Whistle recognizer's actual word timestamps and the extended EPUB aligner; this is ASR-assisted timing, not a dedicated forced-alignment model.
- M4B: the FFmpeg assembler and real two-chapter integration tests are implemented, but the worker does not yet download segment audio and invoke it.
- The transfer broker remains an external dependency. It must issue short-lived PUT/GET URLs; the app's generic uploader and job coordinator are ready for that contract.
