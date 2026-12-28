import base64
import contextlib
import hashlib
import io
import json
import os
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest.mock import patch

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

from payload_crypto import AAD, ASSET_AAD, ASSET_MAGIC
from job_contract import JobContractError
from worker import main, require_implemented_operation, _assemble_export


class WorkerTests(unittest.TestCase):
    def test_m4b_assembly_is_a_supported_worker_operation(self):
        require_implemented_operation("assemble-m4b")

    def test_worker_decrypts_and_assembles_encrypted_phone_archive(self):
        key = bytes(range(32))
        key_b64 = base64.b64encode(key).decode("ascii")
        job_id = "m4b-job-1"
        project_id = "book-1"
        audio = b"fake generated audio bytes"
        audio_sha = hashlib.sha256(audio).hexdigest()
        manifest = {
            "schema_version": 2,
            "project_id": project_id,
            "export_scope": "CURRENT_PROGRESS",
            "source_chapter_count": 2,
            "source_segment_count": 3,
            "metadata": {"title": "Test audiobook", "album": "Test audiobook"},
            "segments": [{
                "segment_id": "segment-1",
                "path": "segments/segment-0000000.audio",
                "sha256": audio_sha,
                "chapter_id": "chapter-1",
                "chapter_title": "Chapter 1",
                "chapter_ordinal": 0,
                "segment_ordinal": 0,
                "timeline_start_ms": 0,
                "duration_ms": 1000,
                "source_block_ordinal": 12,
                "source_char_start": 0,
                "source_char_end": 8,
            }],
            "word_timings": [{
                "segment_id": "segment-1",
                "chapter_id": "chapter-1",
                "source_block_ordinal": 12,
                "word": "Hello",
                "start_ms": 100,
                "end_ms": 500,
                "source_char_start": 0,
                "source_char_end": 5,
                "confidence": 0.98,
            }],
            "timeline_duration_ms": 1000,
        }
        zip_buffer = io.BytesIO()
        with zipfile.ZipFile(zip_buffer, "w", compression=zipfile.ZIP_DEFLATED) as bundle:
            bundle.writestr("manifest.json", json.dumps(manifest))
            bundle.writestr("segments/segment-0000000.audio", audio)
        nonce = bytes(range(12))
        encrypted = ASSET_MAGIC + nonce + AESGCM(key).encrypt(nonce, zip_buffer.getvalue(), ASSET_AAD)
        encrypted_sha = hashlib.sha256(encrypted).hexdigest()
        tag = "readalong-export-" + hashlib.sha256(job_id.encode()).hexdigest()[:20]
        payload = {
            "archive": {
                "format": "zip",
                "encryption": "AES-256-GCM",
                "magic": "RLA1",
                "aad": "readalong-audiobook-generator:asset:v1",
                "sha256": encrypted_sha,
                "bytes": len(encrypted),
                "release_id": 42,
                "release_tag": tag,
                "chapter_count": 1,
                "segment_count": 1,
                "source_chapter_count": 2,
                "source_segment_count": 3,
                "export_scope": "CURRENT_PROGRESS",
                "chunks": [{
                    "name": "archive-000.enc",
                    "url": f"https://github.com/Abyssal-T/ReadAlong/releases/download/{tag}/archive-000.enc",
                    "sha256": encrypted_sha,
                    "bytes": len(encrypted),
                }],
            }
        }
        with tempfile.TemporaryDirectory() as directory:
            result_path = Path(directory) / "generator-result.json"
            args = type("Args", (), {
                "job_id": job_id,
                "project_id": project_id,
                "result_file": str(result_path),
            })()
            def copy_encrypted_chunk(url, destination, expected_sha, expected_bytes):
                with destination.open("ab") as output:
                    output.write(encrypted)
            fake_assembly = {
                "path": str(Path(directory) / "audiobook.m4b"),
                "sha256": "c" * 64,
                "bytes": 12,
                "duration_ms": 1000,
                "chapter_count": 1,
            }
            with patch.dict(os.environ, {"GENERATOR_PAYLOAD_KEY_B64": key_b64}), \
                 patch("worker._download_release_chunk", side_effect=copy_encrypted_chunk), \
                 patch("worker.assemble_m4b", return_value=fake_assembly):
                result = _assemble_export(payload, args)
            self.assertEqual(result["operation"], "assemble-m4b")
            self.assertEqual(result["export"]["chapter_count"], 1)
            self.assertEqual(result["export"]["export_scope"], "CURRENT_PROGRESS")
            self.assertEqual(result["export"]["source_chapter_count"], 2)
            self.assertEqual(result["export"]["source_segment_count"], 3)
            self.assertEqual(result["export"]["segment_count"], 1)
            self.assertEqual(result["export"]["segment_manifest"], [{
                "id": "segment-1", "sha256": audio_sha, "chapter_id": "chapter-1",
                "timeline_start_ms": 0, "duration_ms": 1000, "source_block_ordinal": 12,
                "source_char_start": 0, "source_char_end": 8,
            }])
            self.assertEqual(result["export"]["word_timing_manifest"], [{
                "segment_id": "segment-1", "chapter_id": "chapter-1",
                "source_block_ordinal": 12, "word": "Hello", "start_ms": 100,
                "end_ms": 500, "source_char_start": 0, "source_char_end": 5,
                "confidence": 0.98,
            }])
            self.assertEqual(result["export"]["timeline_duration_ms"], 1000)
            self.assertEqual(json.loads(result_path.read_text())["job_id"], job_id)

    def test_m4b_schema_four_streams_source_audio_and_word_timings_to_sidecar_file(self):
        key = bytes(range(32))
        key_b64 = base64.b64encode(key).decode("ascii")
        job_id = "m4b-job-stream"
        project_id = "book-stream"
        audio = b"streamed audio"
        audio_sha = hashlib.sha256(audio).hexdigest()
        source_audio = b"verified original M4B bytes"
        source_audio_sha = hashlib.sha256(source_audio).hexdigest()
        segment = {
            "segment_id": "segment-stream",
            "path": "segments/segment-0000000.audio",
            "sha256": audio_sha,
            "chapter_id": "chapter-1",
            "chapter_title": "Chapter 1",
            "chapter_ordinal": 0,
            "source_chapter_ordinal": 0,
            "segment_ordinal": 0,
            "timeline_start_ms": 0,
            "duration_ms": 20_000,
            "source_block_ordinal": 2,
            "source_char_start": 0,
            "source_char_end": 50_000,
        }
        timing = {
            "segment_id": "segment-stream",
            "chapter_id": "chapter-1",
            "source_block_ordinal": 2,
            "word": "a",
            "start_ms": 0,
            "end_ms": 1,
            "source_char_start": 0,
            "source_char_end": 1,
            "confidence": 0.9,
        }
        manifest = {
            "schema_version": 4,
            "project_id": project_id,
            "export_scope": "FULL",
            "source_chapter_count": 2,
            "source_segment_count": 1,
            "source_audio_entry": "source/source-audiobook.bin",
            "source_audio_sha256": source_audio_sha,
            "source_audio_bytes": len(source_audio),
            "continuation_start_chapter_ordinal": 0,
            "continuation_starts_mid_chapter": True,
            "metadata": {"title": "Stream test"},
            "segments_entry": "segments.json",
            "word_timings_entry": "word-timings.json",
            "timeline_duration_ms": 20_000,
        }
        zip_buffer = io.BytesIO()
        with zipfile.ZipFile(zip_buffer, "w", compression=zipfile.ZIP_DEFLATED) as bundle:
            bundle.writestr("manifest.json", json.dumps(manifest))
            bundle.writestr("segments.json", json.dumps([segment]))
            timings = [
                {
                    **timing,
                    "start_ms": index * 2,
                    "end_ms": index * 2 + 1,
                    "source_char_start": index * 5,
                    "source_char_end": index * 5 + 1,
                }
                for index in range(10_000)
            ]
            bundle.writestr("word-timings.json", json.dumps(timings))
            bundle.writestr("source/source-audiobook.bin", source_audio)
            bundle.writestr(segment["path"], audio)
        nonce = bytes(range(12))
        encrypted = ASSET_MAGIC + nonce + AESGCM(key).encrypt(nonce, zip_buffer.getvalue(), ASSET_AAD)
        encrypted_sha = hashlib.sha256(encrypted).hexdigest()
        tag = "readalong-export-" + hashlib.sha256(job_id.encode()).hexdigest()[:20]
        payload = {"archive": {
            "format": "zip", "encryption": "AES-256-GCM", "magic": "RLA1",
            "aad": "readalong-audiobook-generator:asset:v1", "sha256": encrypted_sha,
            "bytes": len(encrypted), "release_id": 42, "release_tag": tag,
            "chapter_count": 1, "segment_count": 1, "source_chapter_count": 2,
            "source_segment_count": 1, "export_scope": "FULL",
            "source_audio_sha256": source_audio_sha, "source_audio_bytes": len(source_audio),
            "chunks": [{
                "name": "archive-000.enc",
                "url": f"https://github.com/Abyssal-T/ReadAlong/releases/download/{tag}/archive-000.enc",
                "sha256": encrypted_sha, "bytes": len(encrypted),
            }],
        }}
        with tempfile.TemporaryDirectory() as directory:
            result_path = Path(directory) / "generator-result.json"
            args = type("Args", (), {
                "job_id": job_id, "project_id": project_id, "result_file": str(result_path),
            })()
            def copy_encrypted_chunk(url, destination, expected_sha, expected_bytes):
                with destination.open("ab") as output:
                    output.write(encrypted)
            fake_assembly = {
                "path": str(Path(directory) / "audiobook.m4b"),
                "sha256": "d" * 64, "bytes": 15, "duration_ms": 50_000, "chapter_count": 2,
                "generated_chapter_count": 1, "source_duration_ms": 30_000,
            }
            captured_source_audio = {}
            def fake_assemble(*call_args, **call_kwargs):
                source_path = call_kwargs["source_audio_path"]
                captured_source_audio["bytes"] = source_path.read_bytes()
                return fake_assembly
            with patch.dict(os.environ, {"GENERATOR_PAYLOAD_KEY_B64": key_b64}), \
                 patch("worker._download_release_chunk", side_effect=copy_encrypted_chunk), \
                 patch("worker.assemble_m4b", side_effect=fake_assemble):
                result = _assemble_export(payload, args)
            self.assertEqual(captured_source_audio["bytes"], source_audio)
            export = result["export"]
            self.assertNotIn("word_timing_manifest", export)
            sidecar = Path(export["word_timing_manifest_file"])
            self.assertEqual(sidecar.name, "word-timing-manifest.json")
            self.assertEqual(export["word_timing_manifest_bytes"], sidecar.stat().st_size)
            self.assertEqual(export["word_timing_manifest_sha256"], hashlib.sha256(sidecar.read_bytes()).hexdigest())
            saved_timings = json.loads(sidecar.read_text())
            self.assertEqual(len(saved_timings), 10_000)
            self.assertEqual(saved_timings[0]["word"], "a")
            self.assertEqual(saved_timings[-1]["source_char_start"], 49_995)
            self.assertEqual(saved_timings[-1]["end_ms"], 49_999)
            self.assertEqual(export["timeline_duration_ms"], 50_000)
            self.assertEqual(export["chapter_count"], 2)

    def test_worker_refuses_unimplemented_generation_instead_of_reporting_success(self):
        key = bytes(range(32))
        key_b64 = base64.b64encode(key).decode("ascii")
        plaintext = json.dumps({
            "schema_version": 1,
            "project_id": "book-1",
            "job_id": "job-1",
            "operation": "generate-segment",
            "segment": {
                "segment_id": "segment-1",
                "voice_profile_id": "voice-1",
                "text": "PRIVATE TEST TEXT",
            },
        }).encode("utf-8")
        nonce = bytes(range(12))
        encrypted = AESGCM(key).encrypt(nonce, plaintext, AAD)
        envelope = json.dumps({
            "schema_version": 1,
            "encryption": "AES-256-GCM",
            "nonce": base64.b64encode(nonce).decode("ascii"),
            "ciphertext": base64.b64encode(encrypted).decode("ascii"),
        }).encode("utf-8")
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "payload.bin"
            path.write_bytes(envelope)
            argv = [
                "worker.py", "--payload-file", str(path),
                "--sha256", hashlib.sha256(envelope).hexdigest(),
                "--project-id", "book-1", "--job-id", "job-1",
                "--operation", "generate-segment",
            ]
            output = io.StringIO()
            with patch("sys.argv", argv), patch.dict(os.environ, {"GENERATOR_PAYLOAD_KEY_B64": key_b64}), contextlib.redirect_stdout(output):
                with self.assertRaisesRegex(JobContractError, "not connected"):
                    main()
            self.assertNotIn("PRIVATE TEST TEXT", output.getvalue())


    def test_worker_executes_gemini_and_writes_result_file_without_logging_text(self):
        key = bytes(range(32))
        key_b64 = base64.b64encode(key).decode("ascii")
        plaintext = json.dumps({
            "schema_version": 1,
            "project_id": "book-1",
            "job_id": "job-1",
            "operation": "analyze-chapter",
            "chapter": {
                "chapter_id": "chapter-1",
                "title": "First chapter",
                "text": "PRIVATE CHAPTER TEXT",
                "known_cast": [],
            },
        }).encode("utf-8")
        nonce = bytes(range(12))
        encrypted = AESGCM(key).encrypt(nonce, plaintext, AAD)
        envelope = json.dumps({
            "schema_version": 1,
            "encryption": "AES-256-GCM",
            "nonce": base64.b64encode(nonce).decode("ascii"),
            "ciphertext": base64.b64encode(encrypted).decode("ascii"),
        }).encode("utf-8")
        analysis = {
            "chapter_id": "chapter-1",
            "entities": [],
            "dialogue": [],
            "unresolved_references": [],
        }
        with tempfile.TemporaryDirectory() as directory:
            payload_path = Path(directory) / "payload.bin"
            result_path = Path(directory) / "generator-result.json"
            payload_path.write_bytes(envelope)
            argv = [
                "worker.py", "--payload-file", str(payload_path),
                "--sha256", hashlib.sha256(envelope).hexdigest(),
                "--project-id", "book-1", "--job-id", "job-1",
                "--operation", "analyze-chapter", "--result-file", str(result_path),
            ]
            output = io.StringIO()
            fake = type("FakeGemini", (), {
                "analyze_chunk": lambda self, **kwargs: analysis,
            })()
            with patch("sys.argv", argv), patch.dict(os.environ, {"GENERATOR_PAYLOAD_KEY_B64": key_b64}), patch("worker.GeminiChapterAnalyzer", return_value=fake), contextlib.redirect_stdout(output):
                self.assertEqual(main(), 0)
            self.assertEqual(json.loads(result_path.read_text()), analysis)
            self.assertNotIn("PRIVATE CHAPTER TEXT", output.getvalue())
            self.assertEqual(json.loads(output.getvalue())["entity_count"], 0)

    def test_worker_rejects_bad_encrypted_checksum(self):
        key_b64 = base64.b64encode(bytes(range(32))).decode("ascii")
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "payload.bin"
            path.write_bytes(b"not an envelope")
            argv = [
                "worker.py", "--payload-file", str(path), "--sha256", "0" * 64,
                "--project-id", "book-1", "--job-id", "job-1",
                "--operation", "validate-project",
            ]
            with patch("sys.argv", argv), patch.dict(os.environ, {"GENERATOR_PAYLOAD_KEY_B64": key_b64}):
                with self.assertRaises(JobContractError):
                    main()


    def test_m4b_schema_five_assembles_without_source_audiobook(self):
        key = bytes(range(32))
        key_b64 = base64.b64encode(key).decode("ascii")
        job_id, project_id = "m4b-no-source", "book-no-source"
        audio = b"generated audio bytes"
        audio_sha = hashlib.sha256(audio).hexdigest()
        segment = {
            "segment_id": "segment-1", "path": "segments/segment-0000000.audio",
            "sha256": audio_sha, "chapter_id": "chapter-1", "chapter_title": "Chapter 1",
            "chapter_ordinal": 0, "source_chapter_ordinal": 0, "segment_ordinal": 0,
            "timeline_start_ms": 0, "duration_ms": 1000,
            "source_block_ordinal": 0, "source_char_start": 0, "source_char_end": 5,
        }
        timing = {
            "segment_id": "segment-1", "chapter_id": "chapter-1", "source_block_ordinal": 0,
            "word": "Hello", "start_ms": 100, "end_ms": 500,
            "source_char_start": 0, "source_char_end": 5, "confidence": 0.9,
        }
        manifest = {
            "schema_version": 5, "project_id": project_id, "export_scope": "COMPLETED_CHAPTERS",
            "source_chapter_count": 3, "source_segment_count": 1,
            "source_audio_entry": "", "source_audio_sha256": "", "source_audio_bytes": 0,
            "continuation_start_chapter_ordinal": 0, "continuation_starts_mid_chapter": False,
            "metadata": {"title": "Source-free audiobook"},
            "segments_entry": "segments.json", "word_timings_entry": "word-timings.json",
            "timeline_duration_ms": 1000,
        }
        zip_buffer = io.BytesIO()
        with zipfile.ZipFile(zip_buffer, "w", compression=zipfile.ZIP_DEFLATED) as bundle:
            bundle.writestr("manifest.json", json.dumps(manifest))
            bundle.writestr("segments.json", json.dumps([segment]))
            bundle.writestr("word-timings.json", json.dumps([timing]))
            bundle.writestr(segment["path"], audio)
        nonce = bytes(range(12))
        encrypted = ASSET_MAGIC + nonce + AESGCM(key).encrypt(nonce, zip_buffer.getvalue(), ASSET_AAD)
        encrypted_sha = hashlib.sha256(encrypted).hexdigest()
        tag = "readalong-export-" + hashlib.sha256(job_id.encode()).hexdigest()[:20]
        payload = {"archive": {
            "format": "zip", "encryption": "AES-256-GCM", "magic": "RLA1",
            "aad": "readalong-audiobook-generator:asset:v1", "sha256": encrypted_sha,
            "bytes": len(encrypted), "release_tag": tag, "chapter_count": 1,
            "segment_count": 1, "source_chapter_count": 3, "source_segment_count": 1,
            "source_audio_sha256": "", "source_audio_bytes": 0,
            "export_scope": "COMPLETED_CHAPTERS",
            "chunks": [{
                "name": "archive-000.enc",
                "url": f"https://github.com/Abyssal-T/ReadAlong/releases/download/{tag}/archive-000.enc",
                "sha256": encrypted_sha, "bytes": len(encrypted),
            }],
        }}
        with tempfile.TemporaryDirectory() as directory:
            result_path = Path(directory) / "result.json"
            args = type("Args", (), {"job_id": job_id, "project_id": project_id, "result_file": str(result_path)})()
            def copy_chunk(url, destination, expected_sha, expected_bytes):
                with destination.open("ab") as output:
                    output.write(encrypted)
            fake_assembly = {
                "path": str(Path(directory) / "audiobook.m4b"), "sha256": "e" * 64,
                "bytes": 100, "duration_ms": 1000, "chapter_count": 1,
                "generated_chapter_count": 1, "source_duration_ms": 0,
            }
            captured = {}
            def assemble(*args, **kwargs):
                captured["source_audio_path"] = kwargs["source_audio_path"]
                return fake_assembly
            with patch.dict(os.environ, {"GENERATOR_PAYLOAD_KEY_B64": key_b64}), \\
                 patch("worker._download_release_chunk", side_effect=copy_chunk), \\
                 patch("worker.assemble_m4b", side_effect=assemble):
                result = _assemble_export(payload, args)
            self.assertIsNone(captured["source_audio_path"])
            self.assertEqual(result["export"]["chapter_count"], 1)
            self.assertEqual(result["export"]["source_chapter_count"], 3)



if __name__ == "__main__":
    unittest.main()
