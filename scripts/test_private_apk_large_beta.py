"""Personal Beta stream tests with throwaway keys only; no release artifacts."""
import hashlib
import importlib.util
import os
from pathlib import Path
import resource
import tempfile
import unittest
from unittest.mock import patch

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives.asymmetric import rsa

SPEC = importlib.util.spec_from_file_location("private_apk", Path(__file__).with_name("private_apk.py"))
M = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(M)
CONTEXT = b"signed" + bytes.fromhex("01" * 20)

def digest(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()

class StreamBeta(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.key = rsa.generate_private_key(public_exponent=65537, key_size=3072)

    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.source = self.root / "source.apk"
        self.encrypted = self.root / "input.enc"
        self.target = self.root / "target.apk"
        self.data = os.urandom(65536)
        self.source.write_bytes(self.data)

    def seal(self, limit=M.BETA_LIMIT):
        M.stream_beta("encrypt",self.source,self.encrypted,CONTEXT,self.key.public_key(),limit)

    def open(self, context=CONTEXT, limit=M.BETA_LIMIT):
        M.stream_beta("decrypt",self.encrypted,self.target,context,self.key,limit)

    def test_wire_compatibility_both_directions(self):
        self.encrypted.write_bytes(M.seal(self.data,CONTEXT,self.key.public_key()))
        self.open()
        self.assertEqual(self.target.read_bytes(), self.data)
        self.target.unlink(); self.encrypted.unlink()
        self.seal()
        self.assertEqual(M.unseal(self.encrypted.read_bytes(),CONTEXT,self.key),self.data)
        self.open()
        self.assertEqual(self.target.read_bytes(),self.data)
        self.assertEqual(self.target.stat().st_mode & 0o777,0o600)
        self.assertEqual(M.LIMIT,262144000)

    def test_inclusive_bound_and_reject_beyond(self):
        self.seal(len(self.data));self.open(limit=len(self.data))
        self.target.unlink();self.encrypted.unlink()
        with self.assertRaises(ValueError):self.seal(len(self.data)-1)
        self.assertFalse(self.encrypted.exists())
        self.seal()
        with self.assertRaises(ValueError):self.open(limit=len(self.data)-1)
        self.assertFalse(self.target.exists())
        with self.source.open("wb") as f:f.truncate(M.BETA_LIMIT+1)
        self.assertEqual(M.BETA_LIMIT,2_000_000_000)
        self.encrypted.unlink()
        with self.assertRaises(ValueError):self.seal()
        self.assertFalse(self.encrypted.exists())

    def test_auth_and_no_overwrite(self):
        self.seal();original=self.encrypted.read_bytes()
        with self.assertRaises(InvalidTag):self.open(context=b"unsigned"+CONTEXT[6:])
        self.assertFalse(self.target.exists())
        for at in (0,20,-20,-1):
            damaged=bytearray(original);damaged[at]^=1;self.encrypted.write_bytes(damaged)
            with self.assertRaises((InvalidTag,ValueError)):self.open()
            self.assertFalse(self.target.exists())
            self.assertEqual(list(self.root.glob(".phantom-auth-*")),[])
        self.encrypted.write_bytes(original[:20])
        with self.assertRaises(ValueError):self.open()
        self.assertFalse(self.target.exists())
        self.encrypted.write_bytes(original)
        self.target.write_bytes(b"existing")
        with self.assertRaises(FileExistsError):self.open()
        self.assertEqual(self.target.read_bytes(),b"existing")

    def test_disk_preflight_no_output(self):
        fake=type("Disk",(),{"free":0})()
        with patch.object(M.shutil,"disk_usage",return_value=fake):
            with self.assertRaises(OSError):self.seal()
        self.assertFalse(self.encrypted.exists())

    @unittest.skipUnless(os.environ.get("PHANTOM_TEST_FULL_2GB")=="1","only in isolated hosted boundary run")
    def test_actual_2_000_000_000_bytes_bounded_rss(self):
        with self.source.open("wb") as f:f.truncate(M.BETA_LIMIT)
        self.seal();self.open()
        self.assertEqual(self.target.stat().st_size,M.BETA_LIMIT)
        self.assertEqual(digest(self.source),digest(self.target))
        self.assertLessEqual(self.encrypted.stat().st_size,M.BETA_LIMIT+M.BETA_ENVELOPE_OVERHEAD)
        rss=resource.getrusage(resource.RUSAGE_SELF).ru_maxrss
        print("STREAM_BETA_2GB_OK bytes",M.BETA_LIMIT,"max_rss_KiB",rss,flush=True)
        self.assertLess(rss,256*1024)

if __name__=="__main__":unittest.main()
