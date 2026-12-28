import hashlib
import math
from pathlib import Path
import shutil
import subprocess
import struct
import tempfile
import unittest
import wave

from m4b_assembler import M4BAssemblyError, assemble_m4b


def make_wav(path: Path, duration_ms: int, frequency: float) -> None:
    sample_rate = 24_000
    frame_count = sample_rate * duration_ms // 1000
    with wave.open(str(path), "wb") as output:
        output.setnchannels(1)
        output.setsampwidth(2)
        output.setframerate(sample_rate)
        frames = bytearray()
        for index in range(frame_count):
            value = int(3_000 * math.sin(2 * math.pi * frequency * index / sample_rate))
            frames.extend(struct.pack("<h", value))
        output.writeframes(frames)


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    digest.update(path.read_bytes())
    return digest.hexdigest()


def adts_payload(data: bytes) -> bytes:
    payload = bytearray()
    offset = 0
    while offset + 7 <= len(data):
        if data[offset] != 0xFF or (data[offset + 1] & 0xF6) != 0xF0:
            raise AssertionError("Invalid ADTS frame sync")
        header_size = 7 if (data[offset + 1] & 1) else 9
        frame_size = ((data[offset + 3] & 0x03) << 11) | (data[offset + 4] << 3) | ((data[offset + 5] & 0xE0) >> 5)
        if frame_size <= header_size or offset + frame_size > len(data):
            raise AssertionError("Invalid ADTS frame length")
        payload.extend(data[offset + header_size:offset + frame_size])
        offset += frame_size
    if offset != len(data):
        raise AssertionError("Trailing bytes after ADTS frames")
    return bytes(payload)


@unittest.skipUnless(shutil.which("ffmpeg") and shutil.which("ffprobe"), "FFmpeg is not installed")
class M4BAssemblerTests(unittest.TestCase):
    def test_creates_aac_m4b_with_embedded_chapters_and_metadata(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            audio = []
            specs = [
                ("chapter-1", "Chapter One", 0, 0, 500, 440.0),
                ("chapter-1", "Chapter One", 0, 1, 500, 550.0),
                ("chapter-2", "Chapter Two", 1, 0, 500, 660.0),
            ]
            for index, (chapter_id, chapter_title, chapter_ordinal, segment_ordinal, duration, frequency) in enumerate(specs):
                path = root / f"source-{index}.wav"
                make_wav(path, duration, frequency)
                audio.append({
                    "chapter_id": chapter_id,
                    "chapter_title": chapter_title,
                    "chapter_ordinal": chapter_ordinal,
                    "segment_ordinal": segment_ordinal,
                    "path": str(path),
                    "sha256": sha256(path),
                })

            output = root / "finished-book.m4b"
            result = assemble_m4b(
                audio,
                {
                    "title": "A Test Audiobook",
                    "artist": "ReadAlong",
                    "album": "Generator Test",
                    "genre": "Audiobook",
                    "date": "2026",
                },
                output,
            )
            self.assertTrue(output.is_file())
            self.assertGreater(result["bytes"], 0)
            self.assertEqual(result["audio_codec"], "aac")
            self.assertEqual(result["sample_rate"], 24_000)
            self.assertEqual(result["channels"], 1)
            self.assertEqual(result["chapter_count"], 2)
            self.assertGreaterEqual(result["duration_ms"], 1_400)
            self.assertEqual(result["sha256"], sha256(output))

    def test_appends_source_aac_without_reencoding_and_merges_continued_chapter(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            source_wav = root / "original.wav"
            make_wav(source_wav, 2_000, 330.0)
            source_metadata = root / "source.ffmeta"
            source_metadata.write_text(
                ";FFMETADATA1\\n"
                "title=Original audiobook\\n"
                "[CHAPTER]\\nTIMEBASE=1/1000\\nSTART=0\\nEND=1000\\ntitle=Chapter One\\n"
                "[CHAPTER]\\nTIMEBASE=1/1000\\nSTART=1000\\nEND=2000\\ntitle=Chapter Two\\n",
                encoding="utf-8",
            )
            source_m4b = root / "original.m4b"
            subprocess.run([
                "ffmpeg", "-nostdin", "-hide_banner", "-loglevel", "error", "-y",
                "-i", str(source_wav), "-i", str(source_metadata),
                "-map", "0:a:0", "-map_metadata", "1", "-map_chapters", "1",
                "-c:a", "aac", "-b:a", "96k", "-movflags", "+faststart", "-f", "ipod",
                str(source_m4b),
            ], check=True, capture_output=True)
            generated_wav = root / "continuation.wav"
            make_wav(generated_wav, 1_000, 550.0)
            output = root / "continued-book.m4b"
            result = assemble_m4b(
                [{
                    "chapter_id": "chapter-2",
                    "chapter_title": "Chapter Two",
                    "chapter_ordinal": 0,
                    "source_chapter_ordinal": 35,
                    "segment_ordinal": 0,
                    "path": str(generated_wav),
                    "sha256": sha256(generated_wav),
                }],
                {"title": "Continued audiobook"},
                output,
                source_audio_path=source_m4b,
                continuation_start_chapter_ordinal=35,
                continuation_starts_mid_chapter=True,
            )
            self.assertEqual(result["source_audio_sha256"], sha256(source_m4b))
            self.assertGreaterEqual(result["source_duration_ms"], 1_900)
            self.assertLess(result["source_duration_ms"], 2_200)
            self.assertEqual(result["generated_chapter_count"], 1)
            self.assertEqual(result["chapter_count"], 2, "The continuation should extend the existing final chapter")
            self.assertGreater(result["duration_ms"], result["source_duration_ms"])

            source_adts = root / "source.aac"
            final_adts = root / "final.aac"
            subprocess.run([
                "ffmpeg", "-nostdin", "-hide_banner", "-loglevel", "error", "-y",
                "-i", str(source_m4b), "-map", "0:a:0", "-c:a", "copy", "-f", "adts", str(source_adts),
            ], check=True, capture_output=True)
            subprocess.run([
                "ffmpeg", "-nostdin", "-hide_banner", "-loglevel", "error", "-y",
                "-i", str(output), "-map", "0:a:0", "-c:a", "copy", "-f", "adts", str(final_adts),
            ], check=True, capture_output=True)
            original_packets = adts_payload(source_adts.read_bytes())
            final_packets = adts_payload(final_adts.read_bytes())
            self.assertTrue(final_packets.startswith(original_packets),
                            "The original AAC frame payloads must remain byte-for-byte at the start of the continuation")

    def test_rejects_audio_that_does_not_match_its_checkpoint_hash(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            path = root / "segment.wav"
            make_wav(path, 300, 440.0)
            with self.assertRaises(M4BAssemblyError):
                assemble_m4b([{
                    "chapter_id": "chapter-1",
                    "chapter_title": "Chapter One",
                    "chapter_ordinal": 0,
                    "segment_ordinal": 0,
                    "path": str(path),
                    "sha256": "0" * 64,
                }], {"title": "Test"}, root / "out.m4b")

    def test_rejects_missing_segment_ordinals(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            path = root / "segment.wav"
            make_wav(path, 300, 440.0)
            with self.assertRaises(M4BAssemblyError):
                assemble_m4b([{
                    "chapter_id": "chapter-1",
                    "chapter_title": "Chapter One",
                    "chapter_ordinal": 0,
                    "segment_ordinal": 1,
                    "path": str(path),
                    "sha256": sha256(path),
                }], {"title": "Test"}, root / "out.m4b")


if __name__ == "__main__":
    unittest.main()
