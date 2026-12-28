"""Entry point for authenticated encrypted job-payload validation."""
from __future__ import annotations

import argparse
import hashlib
import json
import ijson
import os
from pathlib import Path, PurePosixPath
import shutil
import sys
import tempfile
import urllib.parse
import urllib.request
import zipfile
from typing import Any

from job_contract import JobContractError, MAX_PAYLOAD_BYTES, validate_payload
from payload_crypto import PayloadCryptoError, decrypt_envelope, decrypt_asset_file
from gemini_adapter import GeminiAnalysisError, GeminiChapterAnalyzer
from m4b_assembler import M4BAssemblyError, assemble_m4b

IMPLEMENTED_OPERATIONS = {"validate-project", "analyze-chapter", "assemble-m4b"}


def require_implemented_operation(operation: str) -> None:
    if operation not in IMPLEMENTED_OPERATIONS:
        raise JobContractError(
            f"Operation {operation!r} is not connected to a worker yet; refusing to report a false success."
        )


def _sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def _safe_archive_path(root: Path, relative: str) -> Path:
    candidate = PurePosixPath(relative)
    if candidate.is_absolute() or not candidate.parts or any(part in ("", ".", "..") for part in candidate.parts):
        raise JobContractError("Export archive contains an unsafe file path")
    resolved_root = root.resolve()
    resolved = (root.joinpath(*candidate.parts)).resolve()
    if resolved_root not in resolved.parents:
        raise JobContractError("Export archive path escaped its extraction folder")
    return resolved


def _download_release_chunk(url: str, destination: Path, expected_sha256: str, expected_bytes: int) -> None:
    parsed = urllib.parse.urlsplit(url)
    if parsed.scheme != "https" or parsed.netloc != "github.com" or parsed.query or parsed.fragment:
        raise JobContractError("Export archive chunk URL is not an approved GitHub release URL")
    digest = hashlib.sha256()
    received = 0
    request = urllib.request.Request(url, headers={"User-Agent": "ReadAlong-Audiobook-Generator"})
    with urllib.request.urlopen(request, timeout=900) as response, destination.open("ab") as output:
        while True:
            chunk = response.read(1024 * 1024)
            if not chunk:
                break
            received += len(chunk)
            if received > expected_bytes:
                raise JobContractError("Export archive chunk exceeded its declared size")
            digest.update(chunk)
            output.write(chunk)
    if received != expected_bytes or digest.hexdigest().lower() != expected_sha256.lower():
        raise JobContractError("Export archive chunk size or checksum did not match the job manifest")


def _assemble_export(payload: dict[str, Any], args: argparse.Namespace) -> dict[str, Any]:
    archive = payload.get("archive")
    if not isinstance(archive, dict):
        raise JobContractError("M4B export payload is missing its encrypted archive manifest")
    expected_tag = "readalong-export-" + hashlib.sha256(args.job_id.encode("utf-8")).hexdigest()[:20]
    if archive.get("release_tag") != expected_tag or archive.get("format") != "zip":
        raise JobContractError("M4B export release tag or archive format is invalid")
    if archive.get("encryption") != "AES-256-GCM" or archive.get("magic") != "RLA1":
        raise JobContractError("M4B export encryption format is unsupported")
    if archive.get("aad") != "readalong-audiobook-generator:asset:v1":
        raise JobContractError("M4B export authentication context is invalid")
    chunks = archive.get("chunks")
    if not isinstance(chunks, list) or not chunks or len(chunks) > 32:
        raise JobContractError("M4B export archive chunk list is invalid")
    expected_total = int(archive.get("bytes", 0))
    if expected_total <= 32 or expected_total > 4 * 1024 * 1024 * 1024:
        raise JobContractError("M4B export archive size is outside the supported limit")

    result_file = Path(args.result_file or Path(tempfile.gettempdir()) / "generator-export.json")
    work_root = Path(tempfile.mkdtemp(prefix="readalong-m4b-"))
    encrypted_path = work_root / "archive.enc"
    zip_path = work_root / "archive.zip"
    extract_root = work_root / "extracted"
    extract_root.mkdir()
    try:
        total = 0
        for chunk in chunks:
            if not isinstance(chunk, dict):
                raise JobContractError("M4B export chunk entry is invalid")
            url = str(chunk.get("url", ""))
            name = str(chunk.get("name", ""))
            expected_bytes = int(chunk.get("bytes", 0))
            expected_sha = str(chunk.get("sha256", ""))
            if not name.startswith("archive-") or not name.endswith(".enc") or expected_bytes <= 0 or len(expected_sha) != 64:
                raise JobContractError("M4B export chunk metadata is invalid")
            parsed = urllib.parse.urlsplit(url)
            expected_prefix = f"/Abyssal-T/ReadAlong/releases/download/{expected_tag}/"
            if parsed.path != expected_prefix + name:
                raise JobContractError("M4B export chunk URL does not match the temporary release")
            _download_release_chunk(url, encrypted_path, expected_sha, expected_bytes)
            total += expected_bytes
        if total != expected_total or encrypted_path.stat().st_size != expected_total:
            raise JobContractError("M4B export archive total size does not match its manifest")

        key = os.environ.get("GENERATOR_PAYLOAD_KEY_B64", "")
        decrypt_asset_file(encrypted_path, zip_path, key, str(archive.get("sha256", "")))
        with zipfile.ZipFile(zip_path, "r") as bundle:
            infos = bundle.infolist()
            if "manifest.json" not in bundle.namelist() or len(infos) > 250_003:
                raise JobContractError("M4B export ZIP is missing its manifest or has too many entries")
            uncompressed_bytes = sum(info.file_size for info in infos)
            if uncompressed_bytes > 8 * 1024 * 1024 * 1024:
                raise JobContractError("M4B export ZIP expands beyond the supported size")
            for info in infos:
                if info.is_dir():
                    continue
                if info.filename == "manifest.json":
                    if info.file_size > 1024 * 1024:
                        raise JobContractError("M4B export manifest is too large")
                elif info.filename == "segments.json":
                    if info.file_size > 512 * 1024 * 1024:
                        raise JobContractError("M4B segment index is too large")
                elif info.filename == "word-timings.json":
                    if info.file_size > 8 * 1024 * 1024 * 1024:
                        raise JobContractError("M4B word-timing index is too large")
                elif info.filename.startswith("source/"):
                    if info.file_size <= 0 or info.file_size > 4 * 1024 * 1024 * 1024:
                        raise JobContractError("Original source audiobook exceeds the supported size")
                elif not info.filename.startswith("segments/") or info.file_size > 64 * 1024 * 1024:
                    raise JobContractError("M4B export ZIP contains an unexpected or oversized file")
                target = _safe_archive_path(extract_root, info.filename)
                target.parent.mkdir(parents=True, exist_ok=True)
                with bundle.open(info, "r") as source, target.open("wb") as output:
                    shutil.copyfileobj(source, output, length=1024 * 1024)

        encrypted_path.unlink(missing_ok=True)
        zip_path.unlink(missing_ok=True)
        manifest = json.loads((extract_root / "manifest.json").read_text(encoding="utf-8"))
        manifest_version = manifest.get("schema_version")
        if manifest_version not in {1, 2, 3, 4, 5} or manifest.get("project_id") != args.project_id:
            raise JobContractError("M4B export archive manifest identity does not match the job")
        metadata = manifest.get("metadata")
        if manifest_version >= 3:
            if manifest.get("segments_entry") != "segments.json" or manifest.get("word_timings_entry") != "word-timings.json":
                raise JobContractError("M4B export archive references unsupported manifest entries")
            manifest_segments = json.loads((extract_root / "segments.json").read_text(encoding="utf-8"))
        else:
            manifest_segments = manifest.get("segments")
        if not isinstance(metadata, dict) or not isinstance(manifest_segments, list) or not manifest_segments:
            raise JobContractError("M4B export manifest is missing metadata or audio segments")
        source_audio_path = None
        continuation_start_chapter_ordinal = None
        continuation_starts_mid_chapter = False
        if manifest_version >= 4:
            source_entry = str(manifest.get("source_audio_entry", ""))
            source_audio_sha = str(manifest.get("source_audio_sha256", "")).lower()
            source_audio_bytes = int(manifest.get("source_audio_bytes", 0))
            if manifest_version == 4 or source_entry:
                if source_entry != "source/source-audiobook.bin" or len(source_audio_sha) != 64 or source_audio_bytes <= 0:
                    raise JobContractError("M4B continuation manifest is missing its original audiobook asset")
                if archive.get("source_audio_sha256") != source_audio_sha or int(archive.get("source_audio_bytes", 0)) != source_audio_bytes:
                    raise JobContractError("Original source audiobook metadata does not match the job payload")
                source_audio_path = _safe_archive_path(extract_root, source_entry)
                if (not source_audio_path.is_file() or source_audio_path.stat().st_size != source_audio_bytes or
                        _sha256_file(source_audio_path).lower() != source_audio_sha):
                    raise JobContractError("Original source audiobook failed size or checksum verification")
            else:
                if source_audio_sha or source_audio_bytes != 0 or archive.get("source_audio_sha256") not in ("", None) or int(archive.get("source_audio_bytes", 0)) != 0:
                    raise JobContractError("Source-audiobook metadata is inconsistent for a source-free export")
            start_ordinal = int(manifest.get("continuation_start_chapter_ordinal", -1))
            continuation_start_chapter_ordinal = start_ordinal if start_ordinal >= 0 else None
            continuation_starts_mid_chapter = manifest.get("continuation_starts_mid_chapter") is True
        if len(manifest_segments) != int(archive.get("segment_count", -1)):
            raise JobContractError("M4B export segment count does not match its archive metadata")

        export_scope = str(manifest.get("export_scope", archive.get("export_scope", "FULL")))
        source_chapter_count = int(
            manifest.get("source_chapter_count", archive.get("source_chapter_count", archive.get("chapter_count", -1)))
        )
        source_segment_count = int(manifest.get("source_segment_count", archive.get("source_segment_count", len(manifest_segments))))
        if export_scope not in {"FULL", "COMPLETED_CHAPTERS", "CURRENT_PROGRESS"}:
            raise JobContractError("M4B export scope is not supported")
        if source_chapter_count < 1 or int(archive.get("chapter_count", -1)) < 1:
            raise JobContractError("M4B export chapter counts are invalid")
        if int(archive.get("source_chapter_count", source_chapter_count)) != source_chapter_count:
            raise JobContractError("M4B source chapter count does not match its encrypted manifest")
        if source_segment_count < len(manifest_segments) or int(archive.get("source_segment_count", source_segment_count)) != source_segment_count:
            raise JobContractError("M4B source segment count does not match its encrypted manifest")
        if str(archive.get("export_scope", export_scope)) != export_scope:
            raise JobContractError("M4B export scope does not match its encrypted manifest")
        if int(archive.get("chapter_count", -1)) > source_chapter_count:
            raise JobContractError("M4B continuation contains more generated chapters than the source EPUB")

        segments: list[dict[str, Any]] = []
        segment_manifest: list[dict[str, str]] = []
        segment_ids: set[str] = set()
        for item in manifest_segments:
            if not isinstance(item, dict):
                raise JobContractError("M4B export segment manifest entry is invalid")
            path = _safe_archive_path(extract_root, str(item.get("path", "")))
            expected_sha = str(item.get("sha256", ""))
            if not path.is_file() or len(expected_sha) != 64 or _sha256_file(path).lower() != expected_sha.lower():
                raise JobContractError("M4B export audio segment failed checksum verification")
            segment_id = str(item.get("segment_id", ""))
            if segment_id:
                if segment_id in segment_ids:
                    raise JobContractError("M4B export contains duplicate segment identities")
                segment_ids.add(segment_id)
                segment_manifest.append({
                    "id": segment_id,
                    "sha256": expected_sha,
                    "chapter_id": str(item["chapter_id"]),
                    **({
                        "timeline_start_ms": int(item["timeline_start_ms"]),
                        "duration_ms": int(item["duration_ms"]),
                        "source_block_ordinal": int(item["source_block_ordinal"]),
                        "source_char_start": int(item["source_char_start"]),
                        "source_char_end": int(item["source_char_end"]),
                    } if manifest_version >= 2 else {}),
                })
            segments.append({
                "path": str(path),
                "sha256": expected_sha,
                "chapter_id": str(item["chapter_id"]),
                "chapter_title": str(item["chapter_title"]),
                "chapter_ordinal": int(item["chapter_ordinal"]),
                "source_chapter_ordinal": int(item.get("source_chapter_ordinal", item["chapter_ordinal"])),
                "segment_ordinal": int(item["segment_ordinal"]),
            })

        result_file.parent.mkdir(parents=True, exist_ok=True)
        output_path = result_file.with_name("audiobook.m4b")
        assembly = assemble_m4b(
            segments,
            {str(k): str(v) for k, v in metadata.items()},
            output_path,
            source_audio_path=source_audio_path,
            continuation_start_chapter_ordinal=continuation_start_chapter_ordinal,
            continuation_starts_mid_chapter=continuation_starts_mid_chapter,
        )
        if assembly.get("generated_chapter_count", assembly["chapter_count"]) != int(archive.get("chapter_count", -1)):
            output_path.unlink(missing_ok=True)
            raise JobContractError("Assembled M4B generated chapter count does not match the source project")
        if export_scope == "FULL" and int(assembly["chapter_count"]) != source_chapter_count:
            output_path.unlink(missing_ok=True)
            raise JobContractError("The combined original and generated audiobook chapter count does not match the EPUB.")
        assembly["export_scope"] = export_scope
        assembly["source_chapter_count"] = source_chapter_count
        assembly["source_segment_count"] = source_segment_count
        assembly["segment_count"] = len(segments)
        source_offset_ms = int(assembly.get("source_duration_ms", 0))
        segment_by_id = {item["id"]: item for item in segment_manifest}
        assembly["segment_manifest"] = segment_manifest
        if manifest_version >= 3:
            timing_file = result_file.with_name("word-timing-manifest.json")
            temporary_timing = timing_file.with_suffix(timing_file.suffix + ".partial")
            timing_count = 0
            try:
                with temporary_timing.open("w", encoding="utf-8") as timing_output:
                    timing_output.write("[")
                    first_timing = True
                    if manifest_version >= 3:
                        def stream_timings():
                            with (extract_root / "word-timings.json").open("rb") as timing_input:
                                yield from ijson.items(timing_input, "item")
                        timing_source = stream_timings()
                    else:
                        word_timings = manifest.get("word_timings")
                        if not isinstance(word_timings, list):
                            raise JobContractError("M4B word-timing manifest is missing")
                        timing_source = iter(word_timings)
                    for timing in timing_source:
                        if not isinstance(timing, dict):
                            raise JobContractError("M4B word-timing entry is invalid")
                        owner = segment_by_id.get(str(timing.get("segment_id", "")))
                        start_ms = int(timing.get("start_ms", -1))
                        end_ms = int(timing.get("end_ms", -1))
                        block_ordinal = int(timing.get("source_block_ordinal", -1))
                        char_start = int(timing.get("source_char_start", -1))
                        char_end = int(timing.get("source_char_end", -1))
                        if (owner is None or start_ms < owner["timeline_start_ms"] or
                                end_ms <= start_ms or end_ms > owner["timeline_start_ms"] + owner["duration_ms"] or
                                block_ordinal != owner["source_block_ordinal"] or char_start < owner["source_char_start"] or
                                char_end <= char_start or char_end > owner["source_char_end"] or not str(timing.get("word", "")).strip()):
                            raise JobContractError("M4B word-timing entry is outside its source segment")
                        checked = {
                            "segment_id": owner["id"],
                            "chapter_id": owner["chapter_id"],
                            "source_block_ordinal": block_ordinal,
                            "word": str(timing["word"]),
                            "start_ms": start_ms + source_offset_ms,
                            "end_ms": end_ms + source_offset_ms,
                            "source_char_start": char_start,
                            "source_char_end": char_end,
                            "confidence": float(timing.get("confidence", 0.0)),
                        }
                        if not first_timing:
                            timing_output.write(",")
                        timing_output.write(json.dumps(checked, ensure_ascii=False, separators=(",", ":")))
                        first_timing = False
                        timing_count += 1
                    timing_output.write("]")
                if timing_count == 0:
                    raise JobContractError("M4B word-timing manifest is empty")
                os.replace(temporary_timing, timing_file)
            except Exception:
                temporary_timing.unlink(missing_ok=True)
                output_path.unlink(missing_ok=True)
                raise
            assembly["word_timing_manifest_file"] = str(timing_file)
            assembly["word_timing_manifest_bytes"] = timing_file.stat().st_size
            assembly["word_timing_manifest_sha256"] = _sha256_file(timing_file)
            assembly["timeline_duration_ms"] = source_offset_ms + int(manifest.get("timeline_duration_ms", 0))
            for segment_item in segment_manifest:
                if "timeline_start_ms" in segment_item:
                    segment_item["timeline_start_ms"] += source_offset_ms
            assembly["segment_manifest"] = segment_manifest
        elif manifest_version == 2:
            word_timings = manifest.get("word_timings")
            if not isinstance(word_timings, list):
                output_path.unlink(missing_ok=True)
                raise JobContractError("M4B word-timing manifest is missing")
            checked_timings: list[dict[str, Any]] = []
            segment_by_id = {item["id"]: item for item in segment_manifest}
            for timing in word_timings:
                if not isinstance(timing, dict):
                    raise JobContractError("M4B word-timing entry is invalid")
                owner = segment_by_id.get(str(timing.get("segment_id", "")))
                start_ms = int(timing.get("start_ms", -1))
                end_ms = int(timing.get("end_ms", -1))
                block_ordinal = int(timing.get("source_block_ordinal", -1))
                char_start = int(timing.get("source_char_start", -1))
                char_end = int(timing.get("source_char_end", -1))
                if (owner is None or start_ms < owner["timeline_start_ms"] or
                        end_ms <= start_ms or end_ms > owner["timeline_start_ms"] + owner["duration_ms"] or
                        block_ordinal != owner["source_block_ordinal"] or char_start < owner["source_char_start"] or
                        char_end <= char_start or char_end > owner["source_char_end"] or not str(timing.get("word", "")).strip()):
                    output_path.unlink(missing_ok=True)
                    raise JobContractError("M4B word-timing entry is outside its source segment")
                checked_timings.append({
                    "segment_id": owner["id"],
                    "chapter_id": owner["chapter_id"],
                    "source_block_ordinal": block_ordinal,
                    "word": str(timing["word"]),
                    "start_ms": start_ms,
                    "end_ms": end_ms,
                    "source_char_start": char_start,
                    "source_char_end": char_end,
                    "confidence": float(timing.get("confidence", 0.0)),
                })
            assembly["word_timing_manifest"] = checked_timings
            assembly["timeline_duration_ms"] = int(manifest.get("timeline_duration_ms", 0))
        result = {
            "status": "success",
            "operation": "assemble-m4b",
            "project_id": args.project_id,
            "job_id": args.job_id,
            "export": assembly,
        }
        result_file.write_text(json.dumps(result, separators=(",", ":")), encoding="utf-8")
        return result
    except (OSError, ValueError, zipfile.BadZipFile, M4BAssemblyError, PayloadCryptoError) as exc:
        raise JobContractError(f"M4B export failed validation or assembly: {exc}") from exc
    finally:
        shutil.rmtree(work_root, ignore_errors=True)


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

    elif args.operation == "assemble-m4b":
        if not args.result_file:
            raise JobContractError("assemble-m4b requires --result-file")
        result_summary = _assemble_export(payload, args)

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
    except (JobContractError, PayloadCryptoError, GeminiAnalysisError, M4BAssemblyError) as exc:
        print(f"Job payload rejected: {exc}", file=sys.stderr)
        raise SystemExit(2)
