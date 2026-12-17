"""Entry point for authenticated encrypted job-payload validation."""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import sys

from job_contract import JobContractError, MAX_PAYLOAD_BYTES, validate_payload
from payload_crypto import PayloadCryptoError, decrypt_envelope


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--payload-file", required=True)
    parser.add_argument("--sha256", required=True)
    parser.add_argument("--project-id", required=True)
    parser.add_argument("--job-id", required=True)
    parser.add_argument("--operation", required=True)
    args = parser.parse_args()

    raw = Path(args.payload_file).read_bytes()
    if len(raw) > 3 * 1024 * 1024:
        raise JobContractError("Encrypted payload exceeds the 3 MiB limit")
    actual = hashlib.sha256(raw).hexdigest()
    if actual.lower() != args.sha256.lower():
        raise JobContractError("Encrypted payload checksum mismatch")

    key = os.environ.get("GENERATOR_PAYLOAD_KEY_B64", "")
    if not key:
        raise JobContractError("Missing GENERATOR_PAYLOAD_KEY_B64 Actions secret")
    plaintext = decrypt_envelope(raw, key)
    if len(plaintext) > MAX_PAYLOAD_BYTES:
        raise JobContractError("Decrypted payload exceeds the 2 MiB limit")
    try:
        payload = json.loads(plaintext)
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise JobContractError("Decrypted payload is not valid UTF-8 JSON") from exc
    validate_payload(payload, args.project_id, args.job_id, args.operation)

    # Never print the decrypted text, signed URL, key, or provider data.
    print(json.dumps({
        "valid": True,
        "project_id": args.project_id,
        "job_id": args.job_id,
        "operation": args.operation,
        "encrypted_bytes": len(raw),
        "plaintext_bytes": len(plaintext),
        "sha256": actual,
    }, sort_keys=True))
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except (JobContractError, PayloadCryptoError) as exc:
        print(f"Job payload rejected: {exc}", file=sys.stderr)
        raise SystemExit(2)
