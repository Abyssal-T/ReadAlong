"""Deterministic M4B assembly with AAC audio, embedded metadata, and chapter markers."""
from __future__ import annotations

import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import wave
from decimal import Decimal, ROUND_HALF_UP
from typing import Any


class M4BAssemblyError(RuntimeError):
    pass


def _escape_ffmetadata(value: str) -> str:
    return (value.replace("\\", "\\\\")
                 .replace("=", "\\=")
                 .replace(";", "\\;")
                 .replace("#", "\\#")
                 .replace("\r", "")
                 .replace("\n", "\\n"))


def _run(command: list[str], timeout: int = 600) -> str:
    try:
        completed = subprocess.run(
            command,
            check=True,
            capture_output=True,
            text=True,
            timeout=timeout,
        )
        return completed.stdout.strip()
    except subprocess.TimeoutExpired as exc:
        raise M4BAssemblyError("FFmpeg operation timed out.") from exc
    except (subprocess.CalledProcessError, OSError) as exc:
        raise M4BAssemblyError("FFmpeg could not process the audiobook assets.") from exc


def _sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def _duration_ms(path: Path, ffprobe: str) -> int:
    raw = _run([
        ffprobe, "-v", "error", "-show_entries", "format=duration",
        "-of", "default=noprint_wrappers=1:nokey=1", str(path),
    ], timeout=60)
    try:
        value = Decimal(raw) * 1000
        result = int(value.quantize(Decimal("1"), rounding=ROUND_HALF_UP))
    except Exception as exc:
        raise M4BAssemblyError("FFprobe returned an invalid segment duration.") from exc
    if result <= 0:
        raise M4BAssemblyError("An audio segment has no measurable duration.")
    return result


def _audio_stream_info(path: Path, ffprobe: str) -> tuple[tuple[str, int, int], int]:
    # Qwen writes mono PCM16 WAVs. Read their RIFF headers directly so a 10k-segment
    # audiobook does not spawn 10k ffprobe processes.
    try:
        with wave.open(str(path), "rb") as wav:
            if wav.getcomptype() == "NONE" and wav.getsampwidth() == 2:
                rate = wav.getframerate()
                channels = wav.getnchannels()
                frames = wav.getnframes()
                if rate > 0 and channels > 0 and frames > 0:
                    return ("pcm_s16le", rate, channels), round(frames * 1000 / rate)
    except (wave.Error, EOFError, OSError):
        pass
    probe = json.loads(_run([
        ffprobe, "-v", "error", "-select_streams", "a:0",
        "-show_entries", "format=duration:stream=codec_name,sample_rate,channels",
        "-of", "json", str(path),
    ], timeout=60))
    streams = probe.get("streams", [])
    if not streams:
        raise M4BAssemblyError("Audio segment has no readable audio stream.")
    stream = streams[0]
    try:
        signature = (
            str(stream["codec_name"]),
            int(stream["sample_rate"]),
            int(stream["channels"]),
        )
    except (KeyError, TypeError, ValueError) as exc:
        raise M4BAssemblyError("Audio segment has incomplete stream metadata.") from exc
    if signature[1] <= 0 or signature[2] <= 0:
        raise M4BAssemblyError("Audio segment has invalid sample rate or channel count.")
    try:
        duration_ms = round(float(probe.get("format", {}).get("duration", 0)) * 1000)
    except (TypeError, ValueError) as exc:
        raise M4BAssemblyError("Audio segment has invalid duration metadata.") from exc
    if duration_ms <= 0:
        raise M4BAssemblyError("Audio segment has invalid duration.")
    return signature, duration_ms


def _escape_concat_path(value: str) -> str:
    return value.replace("\\", "\\\\").replace("'", "'\\''")


def assemble_m4b(
    segments: list[dict[str, Any]],
    metadata: dict[str, str],
    output_path: str | Path,
    ffmpeg: str = "ffmpeg",
    ffprobe: str = "ffprobe",
    bitrate: str = "128k",
    source_audio_path: str | Path | None = None,
    continuation_start_chapter_ordinal: int | None = None,
    continuation_starts_mid_chapter: bool = False,
) -> dict[str, Any]:
    if not segments:
        raise M4BAssemblyError("At least one verified generated audio segment is required.")
    if not shutil.which(ffmpeg) or not shutil.which(ffprobe):
        raise M4BAssemblyError("FFmpeg and FFprobe must be installed on the assembly worker.")
    if bitrate not in {"64k", "96k", "128k", "160k", "192k"}:
        raise M4BAssemblyError("Unsupported audiobook bitrate.")

    source_path = Path(source_audio_path).resolve() if source_audio_path else None
    if source_path is not None and not source_path.is_file():
        raise M4BAssemblyError("The original source audiobook is missing.")
    ordered = sorted(segments, key=lambda item: (int(item["chapter_ordinal"]), int(item["segment_ordinal"])))
    chapter_ids: list[str] = []
    grouped: dict[str, list[dict[str, Any]]] = {}
    chapter_ordinals: dict[str, int] = {}
    source_chapter_ordinals: dict[str, int] = {}
    for item in ordered:
        chapter_id = str(item.get("chapter_id", ""))
        chapter_title = str(item.get("chapter_title", "")).strip()
        chapter_ordinal = int(item.get("chapter_ordinal", -1))
        source_chapter_ordinal = int(item.get("source_chapter_ordinal", chapter_ordinal))
        if not chapter_id or not chapter_title or chapter_ordinal < 0 or source_chapter_ordinal < 0:
            raise M4BAssemblyError("Every segment must identify its chapter, chapter ordinal, and source chapter ordinal.")
        if chapter_id in chapter_ordinals and chapter_ordinals[chapter_id] != chapter_ordinal:
            raise M4BAssemblyError(f"Chapter {chapter_id} has inconsistent chapter ordinals.")
        if chapter_id in source_chapter_ordinals and source_chapter_ordinals[chapter_id] != source_chapter_ordinal:
            raise M4BAssemblyError(f"Chapter {chapter_id} has inconsistent source chapter ordinals.")
        chapter_ordinals[chapter_id] = chapter_ordinal
        source_chapter_ordinals[chapter_id] = source_chapter_ordinal
        grouped.setdefault(chapter_id, []).append(item)
        if chapter_id not in chapter_ids:
            chapter_ids.append(chapter_id)

    ordered_chapter_ordinals = [chapter_ordinals[chapter_id] for chapter_id in chapter_ids]
    if ordered_chapter_ordinals != list(range(len(chapter_ids))):
        raise M4BAssemblyError("Generated chapter ordinals must be unique, ordered, and contiguous from zero.")
    for chapter_id, items in grouped.items():
        titles = {str(item.get("chapter_title", "")).strip() for item in items}
        if len(titles) != 1:
            raise M4BAssemblyError(f"Chapter {chapter_id} has inconsistent titles.")
        ordinals = [int(item["segment_ordinal"]) for item in items]
        if ordinals != list(range(len(ordinals))):
            raise M4BAssemblyError(f"Chapter {chapter_id} has missing or duplicate segment ordinals.")

    title = str(metadata.get("title", "")).strip()
    if not title:
        raise M4BAssemblyError("Audiobook title is required.")
    output = Path(output_path)
    output.parent.mkdir(parents=True, exist_ok=True)
    temporary_output = output.with_name(output.stem + ".partial.m4b")
    if temporary_output.exists():
        temporary_output.unlink()

    with tempfile.TemporaryDirectory(prefix="readalong-m4b-") as temp_dir:
        work = Path(temp_dir)
        segment_durations: list[int] = []
        stream_signature: tuple[str, int, int] | None = None
        concat_file = work / "generated-concat.txt"
        concat_lines: list[str] = []
        for index, item in enumerate(ordered):
            source = Path(str(item.get("path", ""))).resolve()
            if not source.is_file():
                raise M4BAssemblyError(f"Generated audio segment {index + 1} is missing.")
            expected = str(item.get("sha256", "")).lower()
            if len(expected) != 64 or _sha256(source) != expected:
                raise M4BAssemblyError(f"Generated audio segment {index + 1} failed SHA-256 verification.")
            current_signature, duration_ms = _audio_stream_info(source, ffprobe)
            if stream_signature is None:
                stream_signature = current_signature
            elif current_signature != stream_signature:
                raise M4BAssemblyError(
                    "All generated audio segments must use the same codec, sample rate, and channel layout."
                )
            segment_durations.append(duration_ms)
            concat_lines.append(f"file '{_escape_concat_path(str(source))}'")
        concat_file.write_text("\n".join(concat_lines) + "\n", encoding="utf-8")

        source_duration_ms = 0
        source_chapters: list[tuple[int, int, str]] = []
        source_audio_stream: dict[str, Any] | None = None
        source_tags: dict[str, Any] = {}
        source_has_cover = False
        source_had_chapters = False
        source_bitrate = bitrate
        if source_path is not None:
            probe = json.loads(_run([
                ffprobe, "-v", "error", "-show_chapters",
                "-show_entries",
                "format=duration:format_tags:stream=codec_type,codec_name,sample_rate,channels,bit_rate,profile,disposition:chapter=start_time,end_time:chapter_tags=title",
                "-of", "json", str(source_path),
            ], timeout=90))
            source_audio_stream = next(
                (stream for stream in probe.get("streams", []) if stream.get("codec_type") == "audio"),
                None,
            )
            if not source_audio_stream or source_audio_stream.get("codec_name") != "aac":
                raise M4BAssemblyError(
                    "The original audiobook must contain AAC audio to preserve its existing audio without re-encoding."
                )
            try:
                source_rate = int(source_audio_stream["sample_rate"])
                source_channels = int(source_audio_stream["channels"])
                source_duration_ms = int(
                    (Decimal(str(probe.get("format", {}).get("duration", "0"))) * 1000)
                    .quantize(Decimal("1"), rounding=ROUND_HALF_UP)
                )
            except (KeyError, TypeError, ValueError, ArithmeticError) as exc:
                raise M4BAssemblyError("The original audiobook has incomplete audio metadata.") from exc
            if source_rate <= 0 or source_channels not in {1, 2} or source_duration_ms <= 0:
                raise M4BAssemblyError("The original audiobook has unsupported sample rate, channels, or duration.")
            try:
                source_rate_bps = int(source_audio_stream.get("bit_rate") or 0)
            except (TypeError, ValueError):
                source_rate_bps = 0
            source_bitrate = f"{max(32_000, min(source_rate_bps or int(bitrate[:-1]) * 1000, 512_000)) // 1000}k"
            profile = str(source_audio_stream.get("profile", "")).lower()
            if profile and "lc" not in profile:
                raise M4BAssemblyError("The original audiobook uses an AAC profile that cannot be safely joined to the generated continuation.")
            source_tags = probe.get("format", {}).get("tags", {}) or {}
            source_has_cover = any(
                stream.get("codec_type") == "video" and
                bool(stream.get("disposition", {}).get("attached_pic"))
                for stream in probe.get("streams", [])
            )
            for index, chapter in enumerate(probe.get("chapters", [])):
                try:
                    start_ms = int(Decimal(str(chapter.get("start_time", "0"))) * 1000)
                    end_ms = int(Decimal(str(chapter.get("end_time", "0"))) * 1000)
                except (TypeError, ValueError, ArithmeticError):
                    continue
                chapter_title = str((chapter.get("tags") or {}).get("title") or f"Chapter {index + 1}").strip()
                clamped_end_ms = min(end_ms, source_duration_ms)
                if clamped_end_ms > start_ms >= 0:
                    source_chapters.append((start_ms, clamped_end_ms, chapter_title))
            source_had_chapters = bool(source_chapters)
            if not source_chapters:
                source_chapters = [(0, source_duration_ms, "Original audiobook")]
            else:
                source_chapters.sort(key=lambda chapter: chapter[0])
                first_start, _, first_title = source_chapters[0]
                if first_start > 0:
                    source_chapters.insert(0, (0, first_start, "Original audiobook"))
                last_start, last_end, last_title = source_chapters[-1]
                source_chapters[-1] = (last_start, source_duration_ms, last_title)

        generated_chapters: list[tuple[str, str, int, int]] = []
        segment_index = 0
        generated_cursor_ms = 0
        for chapter_id in chapter_ids:
            items = grouped[chapter_id]
            chapter_duration = sum(segment_durations[segment_index:segment_index + len(items)])
            generated_chapters.append((
                chapter_id,
                str(items[0]["chapter_title"]).strip(),
                source_chapter_ordinals[chapter_id],
                chapter_duration,
            ))
            segment_index += len(items)

        merge_first_chapter = bool(
            source_path is not None and source_had_chapters and source_chapters and generated_chapters and
            continuation_starts_mid_chapter and continuation_start_chapter_ordinal is not None and
            continuation_start_chapter_ordinal == source_chapter_ordinals[chapter_ids[0]] and
            continuation_start_chapter_ordinal == len(source_chapters) - 1
        )
        chapter_records: list[tuple[int, int, str]] = list(source_chapters)
        generated_chapter_count = len(generated_chapters)
        generated_offset_ms = source_duration_ms
        for index, (_, chapter_title, _, chapter_duration) in enumerate(generated_chapters):
            start_ms = generated_offset_ms
            end_ms = start_ms + chapter_duration
            if merge_first_chapter and index == 0:
                last_start, _, last_title = chapter_records[-1]
                chapter_records[-1] = (last_start, end_ms, last_title or chapter_title)
            else:
                chapter_records.append((start_ms, end_ms, chapter_title))
            generated_offset_ms = end_ms

        metadata_file = work / "chapters.ffmeta"
        lines = [";FFMETADATA1"]
        for field in ("title", "artist", "album", "genre", "date", "comment"):
            value = metadata.get(field) or source_tags.get(field)
            if value:
                lines.append(f"{field}={_escape_ffmetadata(str(value))}")
        for start_ms, end_ms, chapter_title in chapter_records:
            if end_ms <= start_ms:
                raise M4BAssemblyError("Audiobook chapter has an invalid duration.")
            lines.extend([
                "[CHAPTER]",
                "TIMEBASE=1/1000",
                f"START={start_ms}",
                f"END={end_ms}",
                f"title={_escape_ffmetadata(chapter_title)}",
            ])
        metadata_file.write_text("\n".join(lines) + "\n", encoding="utf-8")

        try:
            if source_path is None:
                _run([
                    ffmpeg, "-nostdin", "-hide_banner", "-loglevel", "error", "-y",
                    "-f", "concat", "-safe", "0", "-i", str(concat_file),
                    "-i", str(metadata_file),
                    "-map", "0:a:0", "-map_metadata", "1", "-map_chapters", "1",
                    "-ac", "1", "-ar", "24000", "-c:a", "aac", "-b:a", bitrate, "-movflags", "+faststart",
                    "-f", "ipod", str(temporary_output),
                ], timeout=1800)
            else:
                source_aac = work / "source-audio.aac"
                generated_aac = work / "generated-audio.aac"
                combined_aac = work / "combined-audio.aac"
                _run([
                    ffmpeg, "-nostdin", "-hide_banner", "-loglevel", "error", "-y",
                    "-i", str(source_path), "-map", "0:a:0", "-c:a", "copy", "-f", "adts", str(source_aac),
                ], timeout=1800)
                _run([
                    ffmpeg, "-nostdin", "-hide_banner", "-loglevel", "error", "-y",
                    "-f", "concat", "-safe", "0", "-i", str(concat_file), "-map", "0:a:0",
                    "-ac", str(int(source_audio_stream["channels"])),
                    "-ar", str(int(source_audio_stream["sample_rate"])),
                    "-c:a", "aac", "-profile:a", "aac_low", "-b:a", source_bitrate,
                    "-f", "adts", str(generated_aac),
                ], timeout=1800)
                with combined_aac.open("wb") as combined:
                    for part in (source_aac, generated_aac):
                        with part.open("rb") as input_stream:
                            shutil.copyfileobj(input_stream, combined, length=1024 * 1024)
                command = [
                    ffmpeg, "-nostdin", "-hide_banner", "-loglevel", "error", "-y",
                    "-i", str(combined_aac), "-i", str(metadata_file),
                ]
                if source_has_cover:
                    command.extend(["-i", str(source_path)])
                command.extend(["-map", "0:a:0"])
                if source_has_cover:
                    command.extend(["-map", "2:v:0", "-c:v", "copy", "-disposition:v:0", "attached_pic"])
                command.extend([
                    "-map_metadata", "1", "-map_chapters", "1", "-c:a", "copy",
                    "-movflags", "+faststart", "-f", "ipod", str(temporary_output),
                ])
                _run(command, timeout=1800)
        except Exception:
            temporary_output.unlink(missing_ok=True)
            raise

    if not temporary_output.is_file() or temporary_output.stat().st_size == 0:
        raise M4BAssemblyError("M4B assembly did not produce an output file.")
    try:
        probe = json.loads(_run([
            ffprobe, "-v", "error", "-show_entries",
            "format=duration:stream=codec_name,sample_rate,channels:chapter=id,start_time,end_time,tags",
            "-of", "json", str(temporary_output),
        ], timeout=90))
        streams = probe.get("streams", [])
        chapters = probe.get("chapters", [])
        duration = float(probe.get("format", {}).get("duration", 0))
        expected_chapters = len(chapter_records)
        if not streams or streams[0].get("codec_name") != "aac":
            raise M4BAssemblyError("Final M4B does not contain the expected AAC audio stream.")
        if len(chapters) != expected_chapters:
            raise M4BAssemblyError("Final M4B chapter count does not match original plus generated chapters.")
        if duration <= 0 or (source_path is not None and duration * 1000 <= source_duration_ms):
            raise M4BAssemblyError("Final M4B duration is invalid or does not extend the original audiobook.")
    except (json.JSONDecodeError, KeyError, TypeError, ValueError) as exc:
        temporary_output.unlink(missing_ok=True)
        raise M4BAssemblyError("Could not verify the final M4B container.") from exc
    except Exception:
        temporary_output.unlink(missing_ok=True)
        raise

    os.replace(temporary_output, output)
    return {
        "path": str(output),
        "sha256": _sha256(output),
        "bytes": output.stat().st_size,
        "duration_ms": int(duration * 1000),
        "chapter_count": len(chapters),
        "generated_chapter_count": generated_chapter_count,
        "source_duration_ms": source_duration_ms,
        "timeline_duration_ms": generated_offset_ms,
        "source_audio_sha256": _sha256(source_path) if source_path is not None else "",
        "audio_codec": streams[0]["codec_name"],
        "sample_rate": int(streams[0].get("sample_rate", 0)),
        "channels": int(streams[0].get("channels", 0)),
    }
