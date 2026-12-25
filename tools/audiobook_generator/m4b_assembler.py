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
) -> dict[str, Any]:
    if not segments:
        raise M4BAssemblyError("At least one verified audio segment is required.")
    if not shutil.which(ffmpeg) or not shutil.which(ffprobe):
        raise M4BAssemblyError("FFmpeg and FFprobe must be installed on the assembly worker.")
    if bitrate not in {"64k", "96k", "128k", "160k", "192k"}:
        raise M4BAssemblyError("Unsupported audiobook bitrate.")

    ordered = sorted(segments, key=lambda item: (int(item["chapter_ordinal"]), int(item["segment_ordinal"])))
    chapter_ids: list[str] = []
    grouped: dict[str, list[dict[str, Any]]] = {}
    chapter_ordinals: dict[str, int] = {}
    for item in ordered:
        chapter_id = str(item.get("chapter_id", ""))
        chapter_title = str(item.get("chapter_title", "")).strip()
        chapter_ordinal = int(item.get("chapter_ordinal", -1))
        if not chapter_id or not chapter_title or chapter_ordinal < 0:
            raise M4BAssemblyError("Every segment must identify its chapter, chapter ordinal, and title.")
        if chapter_id in chapter_ordinals and chapter_ordinals[chapter_id] != chapter_ordinal:
            raise M4BAssemblyError(f"Chapter {chapter_id} has inconsistent chapter ordinals.")
        chapter_ordinals[chapter_id] = chapter_ordinal
        grouped.setdefault(chapter_id, []).append(item)
        if chapter_id not in chapter_ids:
            chapter_ids.append(chapter_id)

    ordered_chapter_ordinals = [chapter_ordinals[chapter_id] for chapter_id in chapter_ids]
    if ordered_chapter_ordinals != list(range(len(chapter_ids))):
        raise M4BAssemblyError("Chapter ordinals must be unique, ordered, and contiguous from zero.")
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
        concat_file = work / "concat.txt"
        concat_lines: list[str] = []
        for index, item in enumerate(ordered):
            source = Path(str(item.get("path", ""))).resolve()
            if not source.is_file():
                raise M4BAssemblyError(f"Audio segment {index + 1} is missing.")
            expected = str(item.get("sha256", "")).lower()
            if len(expected) != 64 or _sha256(source) != expected:
                raise M4BAssemblyError(f"Audio segment {index + 1} failed SHA-256 verification.")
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

        metadata_file = work / "chapters.ffmeta"
        lines = [";FFMETADATA1"]
        for field in ("title", "artist", "album", "genre", "date", "comment"):
            value = metadata.get(field)
            if value:
                lines.append(f"{field}={_escape_ffmetadata(str(value))}")
        cumulative_ms = 0
        segment_index = 0
        for chapter_id in chapter_ids:
            chapter_segments = grouped[chapter_id]
            chapter_title = str(chapter_segments[0]["chapter_title"]).strip()
            start_ms = cumulative_ms
            for _ in chapter_segments:
                cumulative_ms += segment_durations[segment_index]
                segment_index += 1
            if cumulative_ms <= start_ms:
                raise M4BAssemblyError("Chapter has an invalid duration.")
            lines.extend([
                "[CHAPTER]",
                "TIMEBASE=1/1000",
                f"START={start_ms}",
                f"END={cumulative_ms}",
                f"title={_escape_ffmetadata(chapter_title)}",
            ])
        metadata_file.write_text("\n".join(lines) + "\n", encoding="utf-8")

        try:
            _run([
                ffmpeg, "-nostdin", "-hide_banner", "-loglevel", "error", "-y",
                "-f", "concat", "-safe", "0", "-i", str(concat_file),
                "-i", str(metadata_file),
                "-map", "0:a:0", "-map_metadata", "1", "-map_chapters", "1",
                "-ac", "1", "-ar", "24000", "-c:a", "aac", "-b:a", bitrate, "-movflags", "+faststart",
                "-f", "ipod", str(temporary_output),
            ], timeout=1800)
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
        ], timeout=60))
        streams = probe.get("streams", [])
        chapters = probe.get("chapters", [])
        duration = float(probe.get("format", {}).get("duration", 0))
        if not streams or streams[0].get("codec_name") != "aac":
            raise M4BAssemblyError("Final M4B does not contain the expected AAC audio stream.")
        if len(chapters) != len(chapter_ids):
            raise M4BAssemblyError("Final M4B chapter count does not match the source chapters.")
        if duration <= 0:
            raise M4BAssemblyError("Final M4B duration is invalid.")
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
        "audio_codec": streams[0]["codec_name"],
        "sample_rate": int(streams[0].get("sample_rate", 0)),
        "channels": int(streams[0].get("channels", 0)),
    }
