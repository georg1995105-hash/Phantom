"""End-to-end tests with throwaway keys. No CI or release credentials are read."""

import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import rsa


HELPER = Path(__file__).with_name("private_apk.py").resolve()
SHA = "01" * 20


class PrivateApkTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        key = rsa.generate_private_key(public_exponent=65537, key_size=3072)
        cls.private = key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                                        serialization.NoEncryption()).decode()
        cls.public = key.public_key().public_bytes(serialization.Encoding.PEM,
                                                    serialization.PublicFormat.SubjectPublicKeyInfo).decode()

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.apk = self.root / "sample.apk"
        self.encrypted = self.root / "sample.apk.enc"
        self.output = self.root / "result.apk"
        self.apk.write_bytes(os.urandom(65536))

    def invoke(self, mode, role="signed", sha=SHA, *, failure=False, key=None):
        if mode == "encrypt":
            source, target = self.apk, self.encrypted
            env = {"PHANTOM_OTA_PUBLIC_KEY": self.public if key is None else key}
        else:
            source, target = self.encrypted, self.output
            env = {"PHANTOM_OTA_PRIVATE_KEY": self.private if key is None else key}
        result = subprocess.run([sys.executable, "-I", HELPER, mode, role, sha, source, target],
                                env=env, text=True, capture_output=True)
        self.assertEqual(result.returncode == 0, not failure, result.stderr)
        self.assertNotIn(self.private.splitlines()[1], result.stdout + result.stderr)

    def test_roundtrip_and_exclusive_output(self):
        for role in ("unsigned", "signed"):
            with self.subTest(role=role):
                self.invoke("encrypt", role)
                self.assertNotIn(self.apk.read_bytes(), self.encrypted.read_bytes())
                self.invoke("decrypt", role)
                self.assertEqual(self.apk.read_bytes(), self.output.read_bytes())
                self.assertEqual(self.output.stat().st_mode & 0o077, 0)
                self.output.write_bytes(b"existing")
                self.invoke("decrypt", role, failure=True)
                self.assertEqual(self.output.read_bytes(), b"existing")
                self.output.unlink()
                self.encrypted.unlink()

    def test_rejects_mismatched_metadata_or_corruption_before_writing(self):
        self.invoke("encrypt")
        self.invoke("decrypt", "unsigned", failure=True)
        self.invoke("decrypt", sha="ab" * 20, failure=True)
        self.invoke("decrypt", key="", failure=True)
        original = self.encrypted.read_bytes()
        for index in (0, 100, -20, -1):
            damaged = bytearray(original)
            damaged[index] ^= 1
            self.encrypted.write_bytes(damaged)
            self.invoke("decrypt", failure=True)
            self.assertFalse(self.output.exists())
        self.encrypted.write_bytes(original[:20])
        self.invoke("decrypt", failure=True)
        self.assertFalse(self.output.exists())

    def test_invalid_key_or_revision_never_falls_back_to_plaintext(self):
        self.invoke("encrypt", key="", failure=True)
        self.invoke("encrypt", sha="main", failure=True)
        self.assertFalse(self.encrypted.exists())


if __name__ == "__main__":
    unittest.main()
