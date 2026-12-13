"""Seal Quick APKs for public Actions storage. This never replaces APK signing.

CLI: python3 -I scripts/private_apk.py encrypt|decrypt signed|unsigned SHA IN OUT
PEM via PHANTOM_OTA_PUBLIC_KEY (encrypt) or PHANTOM_OTA_PRIVATE_KEY (decrypt).
Format: magic || RSA-wrapped AES key || 12-byte nonce || ciphertext || GCM tag.
Both APK role and exact source revision are authenticated, supplied out of band.
"""

import argparse
import os
from pathlib import Path
import re

from cryptography.exceptions import InvalidTag, UnsupportedAlgorithm
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import padding, rsa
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


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("encrypt", "decrypt"))
    parser.add_argument("role", choices=("signed", "unsigned"))
    parser.add_argument("sha")
    parser.add_argument("source", type=Path)
    parser.add_argument("target", type=Path)
    args = parser.parse_args()
    if not re.fullmatch("[a-f0-9]{40}", args.sha):
        parser.error("Pass the full lowercase source SHA")
    context = args.role.encode("ascii") + bytes.fromhex(args.sha)
    if args.source.is_symlink() or not args.source.is_file() or args.source.stat().st_size > LIMIT + 1024:
        parser.error("Invalid input file")
    if args.mode == "encrypt":
        public_key = serialization.load_pem_public_key(os.environ["PHANTOM_OTA_PUBLIC_KEY"].encode())
        output = seal(args.source.read_bytes(), context, public_key)
    else:
        private_key = serialization.load_pem_private_key(
            os.environ["PHANTOM_OTA_PRIVATE_KEY"].encode(), password=None)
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
