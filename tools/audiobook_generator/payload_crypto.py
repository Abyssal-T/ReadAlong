"""AES-256-GCM envelope decryption shared with the Android app."""
from __future__ import annotations

import base64
import hashlib
import json
from pathlib import Path
from typing import Any

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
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


ASSET_AAD = b"readalong-audiobook-generator:asset:v1"
ASSET_MAGIC = b"RLA1"


def decrypt_asset_file(
    encrypted_path: str | Path,
    output_path: str | Path,
    key_base64: str,
    expected_sha256: str,
) -> dict[str, int | str]:
    """Authenticate and stream-decrypt the phone-created ZIP archive without loading it into RAM."""
    encrypted = Path(encrypted_path)
    output = Path(output_path)
    if not encrypted.is_file() or encrypted.stat().st_size < 32:
        raise PayloadCryptoError("Encrypted export archive is missing or truncated")
    digest = hashlib.sha256()
    with encrypted.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    actual_sha256 = digest.hexdigest()
    if actual_sha256.lower() != expected_sha256.lower():
        raise PayloadCryptoError("Encrypted export archive checksum does not match the job manifest")

    try:
        key = base64.b64decode(key_base64, validate=True)
    except (TypeError, ValueError) as exc:
        raise PayloadCryptoError("Export archive key encoding is invalid") from exc
    if len(key) != 32:
        raise PayloadCryptoError("Export archive key must be AES-256")
    total_bytes = encrypted.stat().st_size
    with encrypted.open("rb") as source:
        header = source.read(16)
        if len(header) != 16 or header[:4] != ASSET_MAGIC:
            raise PayloadCryptoError("Export archive encryption header is invalid")
        nonce = header[4:16]
        source.seek(-16, 2)
        tag = source.read(16)
        if len(tag) != 16:
            raise PayloadCryptoError("Export archive authentication tag is missing")
        ciphertext_bytes = total_bytes - 32
        source.seek(16)
        decryptor = Cipher(algorithms.AES(key), modes.GCM(nonce, tag)).decryptor()
        decryptor.authenticate_additional_data(ASSET_AAD)
        output.parent.mkdir(parents=True, exist_ok=True)
        try:
            with output.open("wb") as target:
                remaining = ciphertext_bytes
                while remaining:
                    chunk = source.read(min(1024 * 1024, remaining))
                    if not chunk:
                        raise PayloadCryptoError("Encrypted export archive ended unexpectedly")
                    remaining -= len(chunk)
                    target.write(decryptor.update(chunk))
                target.write(decryptor.finalize())
                target.flush()
            return {"sha256": actual_sha256, "encrypted_bytes": total_bytes, "plain_bytes": output.stat().st_size}
        except InvalidTag as exc:
            output.unlink(missing_ok=True)
            raise PayloadCryptoError("Export archive authentication failed") from exc
        except Exception:
            output.unlink(missing_ok=True)
            raise
