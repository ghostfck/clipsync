"""End-to-end LAN encryption (AES-256-GCM, Protocol v2) and Windows DPAPI secret protection."""

from __future__ import annotations

import base64
import ctypes
from ctypes import wintypes
import hashlib
import hmac
import json
import os
import secrets
import sys
import time
from functools import lru_cache

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

PROTOCOL_VERSION = 2
KDF_SALT = b"ClipSync-LAN-E2E-v2-Salt"
KDF_ITERATIONS = 100_000
AAD_BYTES = b"clipsync-v2"
BINARY_MAGIC = b"CS2\x00"
NONCE_SIZE = 12
HTTP_AUTH_MAX_SKEW_SECONDS = 120


def generate_default_pin() -> str:
    """Generate a cryptographically random 6-digit numeric PIN for first-run setups."""
    return f"{secrets.randbelow(900_000) + 100_000}"


@lru_cache(maxsize=16)
def derive_key(pin: str) -> bytes:
    """Derive a 256-bit AES/HMAC key from the shared PIN using PBKDF2-HMAC-SHA256."""
    normalized = pin.strip()
    if not normalized:
        raise ValueError("PIN vacío: no se puede derivar clave.")
    return hashlib.pbkdf2_hmac(
        "sha256",
        normalized.encode("utf-8"),
        KDF_SALT,
        KDF_ITERATIONS,
        dklen=32,
    )


def encrypt_bytes(plaintext: bytes, pin: str) -> bytes:
    """Encrypt raw bytes into CS2\\x00 || nonce(12) || ciphertext+tag(16)."""
    key = derive_key(pin)
    nonce = os.urandom(NONCE_SIZE)
    ct = AESGCM(key).encrypt(nonce, plaintext, AAD_BYTES)
    return BINARY_MAGIC + nonce + ct


def decrypt_bytes(blob: bytes, pin: str) -> bytes:
    """Decrypt a CS2\\x00 binary blob encrypted with encrypt_bytes."""
    if not blob.startswith(BINARY_MAGIC) or len(blob) < len(BINARY_MAGIC) + NONCE_SIZE + 16:
        raise ValueError("Formato binario cifrado inválido.")
    key = derive_key(pin)
    offset = len(BINARY_MAGIC)
    nonce = blob[offset : offset + NONCE_SIZE]
    ct = blob[offset + NONCE_SIZE :]
    return AESGCM(key).decrypt(nonce, ct, AAD_BYTES)


def encrypt_json_envelope(payload: dict, pin: str) -> dict:
    """Encrypt a JSON-serializable dict into a v2 encrypted envelope."""
    raw = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    key = derive_key(pin)
    nonce = os.urandom(NONCE_SIZE)
    ct = AESGCM(key).encrypt(nonce, raw, AAD_BYTES)
    token = base64.b64encode(nonce + ct).decode("ascii")
    return {"v": PROTOCOL_VERSION, "enc": token}


def decrypt_json_envelope(envelope: dict, pin: str) -> dict:
    """Decrypt a v2 encrypted JSON envelope back into a dict."""
    if not isinstance(envelope, dict) or envelope.get("v") != PROTOCOL_VERSION:
        raise ValueError("Versión de sobre cifrado no soportada.")
    token = envelope.get("enc")
    if not isinstance(token, str) or not token:
        raise ValueError("Sobre cifrado vacío o mal formado.")
    raw_blob = base64.b64decode(token.encode("ascii"))
    if len(raw_blob) < NONCE_SIZE + 16:
        raise ValueError("Sobre cifrado truncado.")
    key = derive_key(pin)
    nonce = raw_blob[:NONCE_SIZE]
    ct = raw_blob[NONCE_SIZE:]
    plain = AESGCM(key).decrypt(nonce, ct, AAD_BYTES)
    data = json.loads(plain.decode("utf-8"))
    if not isinstance(data, dict):
        raise ValueError("El contenido descifrado no es un objeto JSON.")
    return data


def make_http_auth_header(pin: str, method: str, path: str, ts: int | None = None) -> str:
    """Build X-ClipSync-Auth header value: '<unix_ts>.<hmac_sha256_hex>'."""
    timestamp = int(time.time()) if ts is None else int(ts)
    key = derive_key(pin)
    msg = f"{timestamp}:{method.upper()}:{path}".encode("utf-8")
    sig = hmac.new(key, msg, hashlib.sha256).hexdigest()
    return f"{timestamp}.{sig}"


def verify_http_auth_header(
    header_value: str | None,
    pin: str,
    method: str,
    path: str,
    max_skew_seconds: int = HTTP_AUTH_MAX_SKEW_SECONDS,
) -> bool:
    """Verify X-ClipSync-Auth header in constant time with replay-window check."""
    if not header_value or "." not in header_value:
        return False
    ts_str, provided_sig = header_value.strip().split(".", 1)
    try:
        timestamp = int(ts_str)
    except ValueError:
        return False
    if abs(int(time.time()) - timestamp) > max_skew_seconds:
        return False
    expected = make_http_auth_header(pin, method, path, ts=timestamp).split(".", 1)[1]
    return hmac.compare_digest(provided_sig.lower(), expected.lower())


def compute_ws_auth_proof(pin: str, nonce_hex: str) -> str:
    """Compute HMAC-SHA256 proof over the server's WebSocket auth challenge nonce."""
    key = derive_key(pin)
    return hmac.new(key, nonce_hex.encode("utf-8"), hashlib.sha256).hexdigest()


def verify_ws_auth_proof(pin: str, nonce_hex: str, proof_hex: str | None) -> bool:
    """Constant-time verification of the client's WebSocket challenge proof."""
    if not proof_hex or not isinstance(proof_hex, str):
        return False
    expected = compute_ws_auth_proof(pin, nonce_hex)
    return hmac.compare_digest(proof_hex.strip().lower(), expected.lower())


def constant_time_pin_equals(provided: str | None, expected: str) -> bool:
    """Constant-time comparison for plaintext PIN fallback."""
    return hmac.compare_digest((provided or "").strip(), expected)


# ---------------------------------------------------------------------------
# Windows DPAPI secret storage (encrypts PIN at rest under current user profile)
# ---------------------------------------------------------------------------


class _DATA_BLOB(ctypes.Structure):
    _fields_ = [
        ("cbData", wintypes.DWORD),
        ("pbData", ctypes.POINTER(ctypes.c_char)),
    ]


_DPAPI_ENTROPY = b"ClipSync-DPAPI-PIN-v1"


def dpapi_protect_str(secret: str) -> str:
    """Encrypt a UTF-8 string using Windows DPAPI (CurrentUser scope) and return base64."""
    if not secret:
        return ""
    if sys.platform != "win32":  # pragma: no cover - non-Windows fallback
        return "plain:" + base64.b64encode(secret.encode("utf-8")).decode("ascii")

    crypt32 = ctypes.windll.crypt32
    kernel32 = ctypes.windll.kernel32
    data_bytes = secret.encode("utf-8")
    in_buf = ctypes.create_string_buffer(data_bytes, len(data_bytes))
    ent_buf = ctypes.create_string_buffer(_DPAPI_ENTROPY, len(_DPAPI_ENTROPY))
    in_blob = _DATA_BLOB(len(data_bytes), in_buf)
    ent_blob = _DATA_BLOB(len(_DPAPI_ENTROPY), ent_buf)
    out_blob = _DATA_BLOB()

    # CRYPTPROTECT_UI_FORBIDDEN = 0x1
    ok = crypt32.CryptProtectData(
        ctypes.byref(in_blob),
        "ClipSync PIN",
        ctypes.byref(ent_blob),
        None,
        None,
        0x1,
        ctypes.byref(out_blob),
    )
    if not ok:
        raise OSError("DPAPI CryptProtectData falló.")
    try:
        protected = ctypes.string_at(out_blob.pbData, out_blob.cbData)
        return base64.b64encode(protected).decode("ascii")
    finally:
        kernel32.LocalFree(out_blob.pbData)


def dpapi_unprotect_str(token_b64: str) -> str:
    """Decrypt a base64 DPAPI blob produced by dpapi_protect_str."""
    if not token_b64:
        return ""
    if token_b64.startswith("plain:"):
        return base64.b64decode(token_b64[6:].encode("ascii")).decode("utf-8")
    if sys.platform != "win32":  # pragma: no cover
        return ""

    crypt32 = ctypes.windll.crypt32
    kernel32 = ctypes.windll.kernel32
    raw = base64.b64decode(token_b64.encode("ascii"))
    in_buf = ctypes.create_string_buffer(raw, len(raw))
    ent_buf = ctypes.create_string_buffer(_DPAPI_ENTROPY, len(_DPAPI_ENTROPY))
    in_blob = _DATA_BLOB(len(raw), in_buf)
    ent_blob = _DATA_BLOB(len(_DPAPI_ENTROPY), ent_buf)
    out_blob = _DATA_BLOB()

    ok = crypt32.CryptUnprotectData(
        ctypes.byref(in_blob),
        None,
        ctypes.byref(ent_blob),
        None,
        None,
        0x1,
        ctypes.byref(out_blob),
    )
    if not ok:
        raise OSError("DPAPI CryptUnprotectData falló.")
    try:
        plain = ctypes.string_at(out_blob.pbData, out_blob.cbData)
        return plain.decode("utf-8")
    finally:
        kernel32.LocalFree(out_blob.pbData)
