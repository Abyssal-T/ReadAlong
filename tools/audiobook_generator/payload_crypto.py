"""AES-256-GCM envelope decryption shared with the Android app."""
from __future__ import annotations

import base64
import json
from typing import Any

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

AAD = b"readalong-audiobook-generator:v1"
MAX_ENCRYPTED_BYTES = 3 * 1024 * 1024


class PayloadCryptoError(ValueError):
    """Raised when an encrypted job envelope cannot be authenticated."""


def decrypt_envelope(raw: bytes, key_base64: str) -> bytes:
    if not raw or len(raw) > MAX_ENCRYPTED_BYTES:
        raise PayloadCryptoError("Encrypted payload is empty or exceeds 3 MiB")
    try:
        envelope: Any = json.loads(raw)
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise PayloadCryptoError("Encrypted payload envelope is not valid JSON") from exc
    if not isinstance(envelope, dict) or envelope.get("schema_version") != 1:
        raise PayloadCryptoError("Unsupported encrypted payload envelope")
    if envelope.get("encryption") != "AES-256-GCM":
        raise PayloadCryptoError("Unsupported payload encryption")
    try:
        key = base64.b64decode(key_base64, validate=True)
        nonce = base64.b64decode(envelope["nonce"], validate=True)
        ciphertext = base64.b64decode(envelope["ciphertext"], validate=True)
    except (KeyError, TypeError, ValueError) as exc:
        raise PayloadCryptoError("Encrypted payload encoding is invalid") from exc
    if len(key) != 32 or len(nonce) != 12 or len(ciphertext) < 16:
        raise PayloadCryptoError("Encrypted payload key, nonce, or ciphertext length is invalid")
    try:
        return AESGCM(key).decrypt(nonce, ciphertext, AAD)
    except Exception as exc:
        # Do not expose cryptographic internals or any plaintext in diagnostics.
        raise PayloadCryptoError("Encrypted payload authentication failed") from exc
