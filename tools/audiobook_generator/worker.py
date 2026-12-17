"""Entry point for authenticated encrypted job-payload validation."""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import sys
from typing import Any

from job_contract import JobContractError, MAX_PAYLOAD_BYTES, validate_payload
from payload_crypto import PayloadCryptoError, decrypt_envelope
from gemini_adapter import GeminiAnalysisError, GeminiChapterAnalyzer

IMPLEMENTED_OPERATIONS = {"validate-project", "analyze-chapter"}


def require_implemented_operation(operation: str) -> None:
    if operation not in IMPLEMENTED_OPERATIONS:
        raise JobContractError(
            f"Operation {operation!r} is not connected to a worker yet; refusing to report a false success."
        )


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--payload-file", required=True)
    parser.add_argument("--sha256", required=True)
    parser.add_argument("--project-id", required=True)
    parser.add_argument("--job-id", required=True)
    parser.add_argument("--operation", required=True)
    parser.add_argument("--result-file")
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
    require_implemented_operation(args.operation)

    result_summary: dict[str, Any] = {"payload_validated": True} if args.operation == "validate-project" else {}
    if args.operation == "analyze-chapter":
        if not args.result_file:
            raise JobContractError("analyze-chapter requires --result-file")
        chapter = payload["chapter"]
        analysis = GeminiChapterAnalyzer().analyze_chunk(
            chapter_id=chapter["chapter_id"],
            chapter_title=chapter["title"],
            chunk_text=chapter["text"],
            known_cast=chapter.get("known_cast", []),
        )
        if "chunk" in payload:
            analysis["chunk"] = payload["chunk"]
        result_path = Path(args.result_file)
        result_path.parent.mkdir(parents=True, exist_ok=True)
        temporary_result = result_path.with_suffix(result_path.suffix + ".partial")
        encoded_result = json.dumps(analysis, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        temporary_result.write_bytes(encoded_result)
        os.replace(temporary_result, result_path)
        result_summary = {
            "result_bytes": len(encoded_result),
            "result_sha256": hashlib.sha256(encoded_result).hexdigest(),
            "entity_count": len(analysis["entities"]),
            "dialogue_count": len(analysis["dialogue"]),
        }

    # Never print decrypted text, signed URLs, keys, or provider data.
    print(json.dumps({
        "valid": True,
        "project_id": args.project_id,
        "job_id": args.job_id,
        "operation": args.operation,
        "encrypted_bytes": len(raw),
        "plaintext_bytes": len(plaintext),
        "sha256": actual,
        **result_summary,
    }, sort_keys=True))
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except (JobContractError, PayloadCryptoError, GeminiAnalysisError) as exc:
        print(f"Job payload rejected: {exc}", file=sys.stderr)
        raise SystemExit(2)
