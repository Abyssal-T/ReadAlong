import base64
import json
import unittest

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

from payload_crypto import AAD, PayloadCryptoError, decrypt_envelope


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


if __name__ == "__main__":
    unittest.main()
