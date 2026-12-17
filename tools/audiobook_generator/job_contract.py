"""Validation helpers for the GitHub audiobook worker's v1 job payload.

This module deliberately has no provider SDK dependencies. It validates bounded,
untrusted job metadata before a later worker invokes Gemini or Qwen.
"""
from __future__ import annotations

import hashlib
import json
import re
from urllib.parse import urlsplit
from pathlib import Path
from typing import Any

ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$")
OPERATIONS = {"validate-project", "analyze-chapter", "design-voice", "generate-segment", "align-segment", "assemble-m4b"}
MAX_PAYLOAD_BYTES = 2 * 1024 * 1024
MAX_TEXT_CHARS = 4_000


class JobContractError(ValueError):
    """Raised when a job payload is invalid or unsafe."""


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def validate_dispatch(project_id: str, job_id: str, operation: str,
                      payload_url: str, payload_sha256: str) -> None:
    for label, value in (("project_id", project_id), ("job_id", job_id)):
        if not ID_RE.fullmatch(value or ""):
            raise JobContractError(f"Invalid {label}")
    if operation not in OPERATIONS:
        raise JobContractError("Unsupported operation")
    if not payload_url.startswith("https://") or len(payload_url) > 2048:
        raise JobContractError("payload_url must be a bounded HTTPS URL")
    parsed = urlsplit(payload_url)
    expected_branch = "generator-payload-" + hashlib.sha256(job_id.encode("utf-8")).hexdigest()[:20]
    expected_path = f"/Abyssal-T/ReadAlong/{expected_branch}/.generator-payloads/payload.enc"
    if parsed.netloc != "raw.githubusercontent.com" or parsed.path != expected_path or parsed.query or parsed.fragment:
        raise JobContractError("payload_url must point to the expected encrypted GitHub mailbox")
    if not re.fullmatch(r"[a-fA-F0-9]{64}", payload_sha256 or ""):
        raise JobContractError("payload_sha256 must be a SHA-256 hex digest")


def validate_payload(payload: Any, expected_project_id: str,
                     expected_job_id: str, expected_operation: str) -> dict[str, Any]:
    if not isinstance(payload, dict) or payload.get("schema_version") != 1:
        raise JobContractError("Unsupported payload schema")
    if payload.get("project_id") != expected_project_id:
        raise JobContractError("Project ID does not match dispatch metadata")
    if payload.get("job_id") != expected_job_id:
        raise JobContractError("Job ID does not match dispatch metadata")
    if payload.get("operation") != expected_operation:
        raise JobContractError("Operation does not match dispatch metadata")
    if expected_operation == "analyze-chapter":
        chapter = payload.get("chapter")
        if not isinstance(chapter, dict):
            raise JobContractError("analyze-chapter requires a chapter object")
        if not ID_RE.fullmatch(str(chapter.get("chapter_id", ""))):
            raise JobContractError("Invalid chapter_id")
        title = chapter.get("title")
        text = chapter.get("text")
        if not isinstance(title, str) or len(title) > 500:
            raise JobContractError("Chapter title must be a string of at most 500 characters")
        if not isinstance(text, str) or not text.strip() or len(text) > 60_000:
            raise JobContractError("Chapter analysis text must be non-empty and at most 60,000 characters")
        chunk = payload.get("chunk")
        if chunk is not None:
            if not isinstance(chunk, dict):
                raise JobContractError("Chapter chunk cursor must be an object")
            for field in ("block_offset", "char_offset", "next_block_offset", "next_char_offset", "chunk_index"):
                if not isinstance(chunk.get(field), int) or chunk[field] < 0:
                    raise JobContractError(f"Chapter chunk cursor field {field} must be a non-negative integer")
            if not isinstance(chunk.get("end_reached"), bool):
                raise JobContractError("Chapter chunk cursor requires end_reached")
        known_cast = chapter.get("known_cast", [])
        if not isinstance(known_cast, list) or len(known_cast) > 100:
            raise JobContractError("Known cast context must contain at most 100 entries")
        for item in known_cast:
            if not isinstance(item, dict) or not ID_RE.fullmatch(str(item.get("speaker_id", ""))):
                raise JobContractError("Known cast entries require a valid speaker_id")
            if not isinstance(item.get("canonical_name"), str) or not item["canonical_name"].strip() or len(item["canonical_name"]) > 200:
                raise JobContractError("Known cast entries require a bounded canonical_name")
            if len(json.dumps(item, ensure_ascii=False)) > 4_000:
                raise JobContractError("Known cast entry exceeds the 4,000-character limit")
    if expected_operation == "generate-segment":
        segment = payload.get("segment")
        if not isinstance(segment, dict):
            raise JobContractError("generate-segment requires a segment object")
        if not ID_RE.fullmatch(str(segment.get("segment_id", ""))):
            raise JobContractError("Invalid segment_id")
        text = segment.get("text")
        if not isinstance(text, str) or not text.strip() or len(text) > MAX_TEXT_CHARS:
            raise JobContractError("Segment text must be non-empty and at most 4,000 characters")
        if not ID_RE.fullmatch(str(segment.get("voice_profile_id", ""))):
            raise JobContractError("Invalid voice_profile_id")
    return payload


def load_payload(path: str | Path, expected_sha256: str,
                 expected_project_id: str, expected_job_id: str,
                 expected_operation: str) -> dict[str, Any]:
    raw = Path(path).read_bytes()
    if len(raw) > MAX_PAYLOAD_BYTES:
        raise JobContractError("Payload exceeds the 2 MiB limit")
    if sha256_bytes(raw).lower() != expected_sha256.lower():
        raise JobContractError("Payload checksum mismatch")
    try:
        payload = json.loads(raw)
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise JobContractError("Payload is not valid UTF-8 JSON") from exc
    return validate_payload(payload, expected_project_id, expected_job_id, expected_operation)
