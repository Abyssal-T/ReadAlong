import hashlib
import json
import tempfile
import unittest
from pathlib import Path

from job_contract import JobContractError, load_payload, validate_dispatch, validate_payload


class JobContractTests(unittest.TestCase):
    def test_dispatch_accepts_valid_metadata(self):
        branch = "generator-payload-" + hashlib.sha256(b"job-1").hexdigest()[:20]
        url = f"https://raw.githubusercontent.com/Abyssal-T/ReadAlong/{branch}/.generator-payloads/payload.enc"
        validate_dispatch("book-1", "job-1", "analyze-chapter", url, "a" * 64)

    def test_dispatch_rejects_non_https_url(self):
        with self.assertRaises(JobContractError):
            validate_dispatch("book-1", "job-1", "generate-segment",
                              "http://example.com/job", "a" * 64)

    def test_dispatch_rejects_external_https_host(self):
        with self.assertRaises(JobContractError):
            validate_dispatch("book-1", "job-1", "generate-segment",
                              "https://attacker.example/payload", "a" * 64)

    def test_dispatch_rejects_another_jobs_mailbox(self):
        other_branch = "generator-payload-" + hashlib.sha256(b"another-job").hexdigest()[:20]
        url = f"https://raw.githubusercontent.com/Abyssal-T/ReadAlong/{other_branch}/.generator-payloads/payload.enc"
        with self.assertRaises(JobContractError):
            validate_dispatch("book-1", "job-1", "generate-segment", url, "a" * 64)

    def test_dispatch_rejects_unknown_operation(self):
        with self.assertRaises(JobContractError):
            validate_dispatch("book-1", "job-1", "run-shell",
                              "https://example.com/job", "a" * 64)

    def test_payload_checksum_and_identity(self):
        payload = {
            "schema_version": 1,
            "project_id": "book-1",
            "job_id": "job-1",
            "operation": "generate-segment",
            "segment": {
                "segment_id": "chapter-1-segment-1",
                "voice_profile_id": "narrator-main",
                "text": "A short test passage."
            }
        }
        raw = json.dumps(payload).encode()
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "payload.json"
            path.write_bytes(raw)
            result = load_payload(path, hashlib.sha256(raw).hexdigest(),
                                  "book-1", "job-1", "generate-segment")
            self.assertEqual(result["segment"]["text"], "A short test passage.")
            with self.assertRaises(JobContractError):
                load_payload(path, "0" * 64, "book-1", "job-1", "generate-segment")

    def test_payload_rejects_mismatched_job(self):
        payload = {"schema_version": 1, "project_id": "book-1",
                   "job_id": "wrong", "operation": "validate-project"}
        raw = json.dumps(payload).encode()
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "payload.json"
            path.write_bytes(raw)
            with self.assertRaises(JobContractError):
                load_payload(path, hashlib.sha256(raw).hexdigest(),
                             "book-1", "job-1", "validate-project")

    def test_analyze_chapter_accepts_bounded_excerpt_and_known_cast(self):
        from job_contract import validate_payload
        payload = {
            "schema_version": 1,
            "project_id": "book-1",
            "job_id": "job-1",
            "operation": "analyze-chapter",
            "chapter": {
                "chapter_id": "chapter-1",
                "title": "First Chapter",
                "text": "A short chapter excerpt.",
                "known_cast": [{"speaker_id": "cast-narrator", "canonical_name": "Narrator"}],
            },
        }
        self.assertEqual(
            validate_payload(payload, "book-1", "job-1", "analyze-chapter")["chapter"]["chapter_id"],
            "chapter-1",
        )

    def test_analyze_chapter_rejects_oversized_excerpt(self):
        from job_contract import validate_payload
        payload = {
            "schema_version": 1,
            "project_id": "book-1",
            "job_id": "job-1",
            "operation": "analyze-chapter",
            "chapter": {"chapter_id": "chapter-1", "title": "Chapter", "text": "x" * 60_001},
        }
        with self.assertRaises(JobContractError):
            validate_payload(payload, "book-1", "job-1", "analyze-chapter")

    def test_assemble_m4b_accepts_valid_temporary_release_manifest(self):
        job_id = "m4b-job-1"
        tag = "readalong-export-" + hashlib.sha256(job_id.encode()).hexdigest()[:20]
        name = "archive-000.enc"
        payload = {
            "schema_version": 1,
            "project_id": "book-1",
            "job_id": job_id,
            "operation": "assemble-m4b",
            "archive": {
                "format": "zip",
                "encryption": "AES-256-GCM",
                "magic": "RLA1",
                "aad": "readalong-audiobook-generator:asset:v1",
                "sha256": "a" * 64,
                "bytes": 128,
                "release_id": 42,
                "release_tag": tag,
                "chapter_count": 1,
                "segment_count": 1,
                "chunks": [{
                    "name": name,
                    "url": f"https://github.com/Abyssal-T/ReadAlong/releases/download/{tag}/{name}",
                    "sha256": "b" * 64,
                    "bytes": 128,
                }],
            },
        }
        self.assertEqual(validate_payload(payload, "book-1", job_id, "assemble-m4b")["archive"]["release_tag"], tag)

    def test_assemble_m4b_rejects_external_asset_url(self):
        job_id = "m4b-job-1"
        tag = "readalong-export-" + hashlib.sha256(job_id.encode()).hexdigest()[:20]
        payload = {
            "schema_version": 1, "project_id": "book-1", "job_id": job_id,
            "operation": "assemble-m4b",
            "archive": {
                "format": "zip", "encryption": "AES-256-GCM", "magic": "RLA1",
                "aad": "readalong-audiobook-generator:asset:v1", "sha256": "a" * 64,
                "bytes": 128, "release_id": 42, "release_tag": tag,
                "chapter_count": 1, "segment_count": 1,
                "chunks": [{
                    "name": "archive-000.enc",
                    "url": "https://attacker.example/archive-000.enc",
                    "sha256": "b" * 64, "bytes": 128,
                }],
            },
        }
        with self.assertRaises(JobContractError):
            validate_payload(payload, "book-1", job_id, "assemble-m4b")

    def test_generate_segment_requires_voice_and_text(self):
        payload = {"schema_version": 1, "project_id": "book-1",
                   "job_id": "job-1", "operation": "generate-segment",
                   "segment": {"segment_id": "s1", "voice_profile_id": "v1", "text": " "}}
        raw = json.dumps(payload).encode()
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "payload.json"
            path.write_bytes(raw)
            with self.assertRaises(JobContractError):
                load_payload(path, hashlib.sha256(raw).hexdigest(),
                             "book-1", "job-1", "generate-segment")


if __name__ == "__main__":
    unittest.main()
