import base64
import hashlib
import json
import tempfile
import unittest
from pathlib import Path

from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

from payload_crypto import AAD, ASSET_AAD, ASSET_MAGIC, PayloadCryptoError, decrypt_envelope, decrypt_asset_file


class PayloadCryptoTests(unittest.TestCase):
    def setUp(self):
        self.key = bytes(range(32))
        self.key_b64 = base64.b64encode(self.key).decode("ascii")
        self.nonce = bytes(range(12))
        self.plaintext = b'{"schema_version":1,"project_id":"p1"}'

    def envelope(self, plaintext=None, key=None):
        ciphertext = AESGCM(key or self.key).encrypt(
            self.nonce, plaintext or self.plaintext, AAD
        )
        return json.dumps({
            "schema_version": 1,
            "encryption": "AES-256-GCM",
            "nonce": base64.b64encode(self.nonce).decode("ascii"),
            "ciphertext": base64.b64encode(ciphertext).decode("ascii"),
        }).encode("utf-8")

    def test_decrypts_android_compatible_envelope(self):
        self.assertEqual(decrypt_envelope(self.envelope(), self.key_b64), self.plaintext)

    def test_rejects_tampered_ciphertext(self):
        envelope = json.loads(self.envelope())
        data = bytearray(base64.b64decode(envelope["ciphertext"]))
        data[0] ^= 1
        envelope["ciphertext"] = base64.b64encode(data).decode("ascii")
        with self.assertRaises(PayloadCryptoError):
            decrypt_envelope(json.dumps(envelope).encode(), self.key_b64)

    def test_rejects_wrong_key(self):
        wrong = base64.b64encode(bytes(reversed(range(32)))).decode("ascii")
        with self.assertRaises(PayloadCryptoError):
            decrypt_envelope(self.envelope(), wrong)

    def test_rejects_unsupported_envelope(self):
        with self.assertRaises(PayloadCryptoError):
            decrypt_envelope(b'{"schema_version":2}', self.key_b64)

    def test_stream_decrypts_android_asset_format(self):
        nonce = bytes(range(12, 24))
        plaintext = b"zip-like export payload" * 100
        encryptor = Cipher(algorithms.AES(self.key), modes.GCM(nonce)).encryptor()
        encryptor.authenticate_additional_data(ASSET_AAD)
        ciphertext = encryptor.update(plaintext) + encryptor.finalize() + encryptor.tag
        encrypted = ASSET_MAGIC + nonce + ciphertext
        with tempfile.TemporaryDirectory() as directory:
            encrypted_path = Path(directory) / "archive.enc"
            output_path = Path(directory) / "archive.zip"
            encrypted_path.write_bytes(encrypted)
            result = decrypt_asset_file(
                encrypted_path, output_path, self.key_b64, hashlib.sha256(encrypted).hexdigest()
            )
            self.assertEqual(output_path.read_bytes(), plaintext)
            self.assertEqual(result["plain_bytes"], len(plaintext))

    def test_stream_decrypt_rejects_wrong_aad_or_tag(self):
        nonce = bytes(range(12, 24))
        encryptor = Cipher(algorithms.AES(self.key), modes.GCM(nonce)).encryptor()
        encryptor.authenticate_additional_data(b"wrong context")
        ciphertext = encryptor.update(b"private audio") + encryptor.finalize() + encryptor.tag
        encrypted = ASSET_MAGIC + nonce + ciphertext
        with tempfile.TemporaryDirectory() as directory:
            encrypted_path = Path(directory) / "archive.enc"
            output_path = Path(directory) / "archive.zip"
            encrypted_path.write_bytes(encrypted)
            with self.assertRaises(Exception):
                decrypt_asset_file(
                    encrypted_path, output_path, self.key_b64, hashlib.sha256(encrypted).hexdigest()
                )
            self.assertFalse(output_path.exists())


if __name__ == "__main__":
    unittest.main()
