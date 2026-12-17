# Cloudflare R2 transfer broker

This optional Worker is the short-lived encrypted payload transport used by the Android submission coordinator. It stores **ciphertext only** in a private R2 bucket. The phone encrypts each job with AES-256-GCM before upload; GitHub Actions receives a six-hour HTTPS download URL and the ciphertext SHA-256.

## Deploy

1. Create a Cloudflare account and install Wrangler: `npm install -g wrangler`.
2. Run `wrangler login`.
3. Create the private R2 bucket:
   `wrangler r2 bucket create readalong-generator-payloads`.
4. Create the KV namespace:
   `wrangler kv namespace create PAYLOAD_META`.
5. Copy `wrangler.toml.example` to `wrangler.toml` and replace `REPLACE_WITH_KV_NAMESPACE_ID` with the namespace ID returned by Wrangler.
6. Generate a random broker token (at least 32 random bytes, encoded as hex or base64) and set it:
   `wrangler secret put BROKER_API_TOKEN`.
7. Deploy from this directory:
   `wrangler deploy`.
8. Add the same token to this repository's Settings → Secrets and variables → Actions as `GENERATOR_TRANSFER_BROKER_TOKEN`.
9. In ReadAlong's audiobook generator screen, enter the deployed Worker HTTPS base URL (for example, `https://readalong-generator-transfer.<your-account>.workers.dev`) and the same broker token.

The Worker exposes:
- `POST /v1/payloads` — authenticated request for a six-hour upload/download URL pair.
- `PUT /v1/objects/{id}?token=...` — one-time upload; exact byte count and SHA-256 are checked.
- `GET /v1/objects/{id}` — authenticated download for the GitHub runner (the bearer token is an Actions secret, not a workflow input).
- `DELETE /v1/payloads/{id}` — authenticated manual cleanup.

A scheduled hourly task removes expired R2 objects and their KV metadata. The Worker rejects oversized payloads (3 MiB by default), invalid job IDs, unsupported operations, duplicate uploads, expired links, and checksum mismatches. It does not log payload content or credentials.

## Security and limits

- Keep the R2 bucket private; do not enable public bucket access.
- Store `BROKER_API_TOKEN` only as a Wrangler secret and in ReadAlong's Android Keystore-backed credential vault.
- The Worker stores ciphertext, never the plaintext book text or AES key.
- The upload URL contains a random one-time upload token and expires after six hours. The download URL contains only an opaque object ID; the runner authenticates with the Actions secret, so the broker bearer token is not exposed in workflow inputs.
- The current Android encrypted job payload limit is 2 MiB plaintext / 3 MiB encrypted transfer.
- The GitHub runner must download the payload before the six-hour URL expires.
- The phone remains the permanent store for EPUBs, generated audio, alignments, and exported M4B files. R2 is only a temporary transfer hop.

For a production deployment, enable Cloudflare account-level access controls and review R2/KV usage and retention settings.
