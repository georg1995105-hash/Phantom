"""Seal Quick APKs for public Actions storage. This never replaces APK signing.

CLI: python3 -I scripts/private_apk.py encrypt|decrypt signed|unsigned SHA IN OUT
PEM via PHANTOM_OTA_PUBLIC_KEY (encrypt) or PHANTOM_OTA_PRIVATE_KEY (decrypt).
Format: magic || RSA-wrapped AES key || 12-byte nonce || ciphertext || GCM tag.
Both APK role and exact source revision are authenticated, supplied out of band.
"""

import argparse
import os
import shutil
import stat
import tempfile
from pathlib import Path
import re

from cryptography.exceptions import InvalidTag, UnsupportedAlgorithm
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import padding, rsa
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

MAGIC = b"PHANTOM-OTA\x01"
LIMIT = 262144000  # same exclusive APK size limit as the publisher
OAEP = padding.OAEP(mgf=padding.MGF1(hashes.SHA256()), algorithm=hashes.SHA256(), label=None)


def seal(plaintext, context, public_key):
    if not isinstance(public_key, rsa.RSAPublicKey) or public_key.key_size not in (3072, 4096):
        raise ValueError("Expected RSA-3072 or RSA-4096")
    if not 0 < len(plaintext) < LIMIT:
        raise ValueError("Unexpected APK length")
    key = AESGCM.generate_key(bit_length=256)
    nonce = os.urandom(12)
    header = MAGIC + public_key.encrypt(key, OAEP) + nonce
    return header + AESGCM(key).encrypt(nonce, plaintext, header + context)


def unseal(blob, context, private_key):
    if not isinstance(private_key, rsa.RSAPrivateKey) or private_key.key_size not in (3072, 4096):
        raise ValueError("Expected RSA-3072 or RSA-4096")
    offset = len(MAGIC) + private_key.key_size // 8
    if not blob.startswith(MAGIC) or not 0 < len(blob) - offset - 12 - 16 < LIMIT:
        raise ValueError("Invalid envelope")
    key = private_key.decrypt(blob[len(MAGIC):offset], OAEP)
    if len(key) != 32:
        raise ValueError("Expected AES-256")
    header = blob[:offset + 12]
    return AESGCM(key).decrypt(header[-12:], blob[len(header):], header + context)


# Standalone personal Beta only. The legacy wire format, AAD and tag are
# unchanged, so old (<250 MiB) envelopes also decrypt through this path.
BETA_LIMIT = 2_000_000_000
BETA_ENVELOPE_OVERHEAD = len(MAGIC) + 512 + 12 + 16
STREAM_CHUNK = 1024 * 1024
DISK_RESERVE = 64 * 1024 * 1024


def _read_exact(source, count):
    data = source.read(count)
    if len(data) != count:
        raise ValueError("Truncated input")
    return data


def _unchanged(source, before):
    after = os.fstat(source.fileno())
    if (after.st_size, after.st_mtime_ns, after.st_ctime_ns) != (
            before.st_size, before.st_mtime_ns, before.st_ctime_ns):
        raise ValueError("Input changed during operation")


def stream_beta(mode, source_path, target_path, context, asymmetric_key, limit=BETA_LIMIT):
    """Authenticate in bounded memory; never expose or overwrite the final target."""
    if type(limit) is not int or not 1 <= limit <= BETA_LIMIT:
        raise ValueError("Unexpected Beta bound")
    fd = os.open(source_path, os.O_RDONLY | os.O_NOFOLLOW)
    temp_name = None
    try:
        with os.fdopen(fd, "rb") as source:
            before = os.fstat(source.fileno())
            if not stat.S_ISREG(before.st_mode):
                raise ValueError("Invalid input file")
            if mode == "encrypt":
                if not isinstance(asymmetric_key, rsa.RSAPublicKey) or asymmetric_key.key_size not in (3072, 4096):
                    raise ValueError("Expected RSA-3072 or RSA-4096")
                length = before.st_size
                if not 0 < length <= limit:
                    raise ValueError("Unexpected Beta APK length")
                key = AESGCM.generate_key(bit_length=256)
                nonce = os.urandom(12)
                header = MAGIC + asymmetric_key.encrypt(key, OAEP) + nonce
                cipher = Cipher(algorithms.AES(key), modes.GCM(nonce)).encryptor()
                out_size = len(header) + length + 16
            elif mode == "decrypt":
                if not isinstance(asymmetric_key, rsa.RSAPrivateKey) or asymmetric_key.key_size not in (3072, 4096):
                    raise ValueError("Expected RSA-3072 or RSA-4096")
                offset = len(MAGIC) + asymmetric_key.key_size // 8
                header = _read_exact(source, offset + 12)
                length = before.st_size - len(header) - 16
                if not header.startswith(MAGIC) or not 0 < length <= limit:
                    raise ValueError("Invalid Beta envelope")
                key = asymmetric_key.decrypt(header[len(MAGIC):offset], OAEP)
                if len(key) != 32:
                    raise ValueError("Expected AES-256")
                source.seek(before.st_size - 16)
                tag = _read_exact(source, 16)
                source.seek(len(header))
                cipher = Cipher(algorithms.AES(key), modes.GCM(header[-12:], tag)).decryptor()
                out_size = length
            else:
                raise ValueError("Unexpected mode")
            cipher.authenticate_additional_data(header + context)
            # Refuse known conflicts before touching output; link() below is the
            # race-safe no-overwrite operation. A failed authentication only
            # leaves a mode0600 temporary file until cleanup, never a final APK.
            if target_path.exists() or target_path.is_symlink():
                raise FileExistsError("Target exists")
            if shutil.disk_usage(target_path.parent).free < out_size + DISK_RESERVE:
                raise OSError("Insufficient private output space")
            out_fd, temp_name = tempfile.mkstemp(prefix=".phantom-auth-", dir=target_path.parent)
            with os.fdopen(out_fd, "wb") as target:
                os.fchmod(target.fileno(), 0o600)
                if mode == "encrypt":
                    target.write(header)
                remaining = length
                while remaining:
                    data = _read_exact(source, min(remaining, STREAM_CHUNK))
                    target.write(cipher.update(data))
                    remaining -= len(data)
                tail = cipher.finalize()  # raises InvalidTag on decrypt before final link
                target.write(tail)
                if mode == "encrypt":
                    target.write(cipher.tag)
                _unchanged(source, before)
                if target.tell() != out_size:
                    raise ValueError("Unexpected streamed output length")
                target.flush()
                os.fsync(target.fileno())
            os.link(temp_name, target_path, follow_symlinks=False)
            os.unlink(temp_name)
            temp_name = None
            # Preserve the no-overwrite guarantee while syncing the final name.
            dfd = os.open(target_path.parent, os.O_RDONLY | os.O_DIRECTORY)
            try:
                os.fsync(dfd)
            finally:
                os.close(dfd)
    finally:
        if temp_name is not None:
            try: os.unlink(temp_name)
            except FileNotFoundError: pass


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("encrypt", "decrypt"))
    parser.add_argument("role", choices=("signed", "unsigned"))
    parser.add_argument("sha")
    parser.add_argument("source", type=Path)
    parser.add_argument("target", type=Path)
    parser.add_argument("--large-beta", action="store_true", help="Standalone personal Beta streaming limit; legacy unchanged")
    args = parser.parse_args()
    if not re.fullmatch("[a-f0-9]{40}", args.sha):
        parser.error("Pass the full lowercase source SHA")
    context = args.role.encode("ascii") + bytes.fromhex(args.sha)
    bound = BETA_LIMIT + BETA_ENVELOPE_OVERHEAD if args.large_beta else LIMIT + 1024
    if args.source.is_symlink() or not args.source.is_file() or args.source.stat().st_size > bound:
        parser.error("Invalid input file")
    if args.mode == "encrypt":
        public_key = serialization.load_pem_public_key(os.environ["PHANTOM_OTA_PUBLIC_KEY"].encode())
        if args.large_beta:
            stream_beta("encrypt", args.source, args.target, context, public_key)
            return
        output = seal(args.source.read_bytes(), context, public_key)
    else:
        private_key = serialization.load_pem_private_key(
            os.environ["PHANTOM_OTA_PRIVATE_KEY"].encode(), password=None)
        if args.large_beta:
            stream_beta("decrypt", args.source, args.target, context, private_key)
            return
        output = unseal(args.source.read_bytes(), context, private_key)
    # Only open an output after authenticating the entire input. Never overwrite.
    fd = os.open(args.target, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
    with os.fdopen(fd, "wb") as target:
        target.write(output)


if __name__ == "__main__":
    try:
        main()
    except (InvalidTag, UnsupportedAlgorithm, KeyError, TypeError, ValueError, OSError):
        raise SystemExit("Private APK operation failed. Check key, revision, role and files.") from None
