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
from worker import main


class WorkerTests(unittest.TestCase):
    def test_worker_validates_encrypted_payload_without_printing_text(self):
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
                self.assertEqual(main(), 0)
            result = json.loads(output.getvalue())
            self.assertTrue(result["valid"])
            self.assertNotIn("PRIVATE TEST TEXT", output.getvalue())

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
                with self.assertRaises(SystemExit) as result:
                    main()
                self.assertEqual(result.exception.code, 2)


if __name__ == "__main__":
    unittest.main()
