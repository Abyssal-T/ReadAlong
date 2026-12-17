import hashlib
import math
from pathlib import Path
import shutil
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
