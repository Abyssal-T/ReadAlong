import base64
import contextlib
import hashlib
import io
import json
import os
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

from payload_crypto import AAD
from job_contract import JobContractError
from worker import main, require_implemented_operation


class WorkerTests(unittest.TestCase):
    def test_m4b_assembly_is_a_supported_worker_operation(self):
        require_implemented_operation("assemble-m4b")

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
                with self.assertRaisesRegex(JobContractError, "Unsupported operation"):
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


if __name__ == "__main__":
    unittest.main()
