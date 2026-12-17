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

## Manual worker validation

The `Audiobook generator` workflow downloads the encrypted object without echoing its signed URL, checks the supplied SHA-256, decrypts/authenticates it, and validates the project/job/operation identity. The worker never prints decrypted source text.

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

## Current worker scope

Supported operation names are defined in `job_contract.py`. At this stage the worker validates payloads only. Gemini analysis, Qwen VoiceDesign/TTS inference, forced alignment, and M4B assembly are not enabled.
