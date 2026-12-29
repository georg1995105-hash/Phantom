"""Hosted tests of Beta 2GB container and bounded native metadata rules."""
import hashlib
import importlib.util
import io
import os
from pathlib import Path
import struct
import tempfile
import unittest
import warnings
import zipfile

def load(name):
    spec=importlib.util.spec_from_file_location(name,Path(__file__).with_name(name+".py"))
    mod=importlib.util.module_from_spec(spec);spec.loader.exec_module(mod);return mod
P=load("personal_beta_large_policy")
E=load("audit_universal_apk")
SHA="ab"*20

def digest(path):
    with path.open("rb") as f:return hashlib.file_digest(f,"sha256").hexdigest()

class BetaPolicy(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root=Path(self.temp.name)
        self.archive=self.root/"signed.zip"
        self.output=self.root/"Phantom.apk.enc"

    def zip(self, data=b"x"*1000, source=SHA, *, extra=False, duplicate=False):
        with zipfile.ZipFile(self.archive,"w",compression=zipfile.ZIP_DEFLATED) as z:
            z.writestr("source-commit.txt",source+"\n")
            z.writestr("Phantom.apk.enc",data)
            if extra:z.writestr("evil","bad")
            if duplicate:
                with warnings.catch_warnings():
                    warnings.simplefilter("ignore");z.writestr("Phantom.apk.enc",b"again")

    def test_exact_bounds_deadlines_and_transfer(self):
        self.assertTrue(P.apk_size_ok(P.APK_MAX))
        self.assertFalse(P.apk_size_ok(P.APK_MAX+1))
        self.assertFalse(P.apk_size_ok(True))
        self.assertTrue(P.artifact_size_ok(P.ZIP_MAX))
        self.assertFalse(P.artifact_size_ok(P.ZIP_MAX+1))
        self.assertEqual(P.bounded_chunk(8,2,10),10)
        with self.assertRaises(ValueError):P.bounded_chunk(8,3,10)
        self.assertLess(P.seconds_for(P.ZIP_MAX)+P.seconds_for(P.APK_MAX,2)+600,P.TYPED_DEADLINE)
        with self.assertRaises(ValueError):P.require_space(self.root,100,free=100)
        P.require_space(self.root,100,free=100+P.DISK_RESERVE)

    def test_exact_entries_source_and_no_overwrite(self):
        self.zip()
        P.exact_envelope_zip(self.archive,self.output,SHA)
        self.assertEqual(self.output.read_bytes(),b"x"*1000)
        self.assertEqual(self.output.stat().st_mode&0o777,0o600)
        with self.assertRaises(FileExistsError):P.exact_envelope_zip(self.archive,self.output,SHA)
        self.output.unlink()
        for opts in ({"source":"cd"*20},{"extra":True},{"duplicate":True}):
            self.zip(**opts)
            with self.assertRaises(ValueError):P.exact_envelope_zip(self.archive,self.output,SHA)
            self.assertFalse(self.output.exists())

    def test_uncompressed_over_limit_and_malformed_directory(self):
        self.zip()
        with self.assertRaises(ValueError):P.exact_envelope_zip(self.archive,self.output,SHA,envelope_max=999)
        raw=bytearray(self.archive.read_bytes());at=raw.rfind(b"PK\x05\x06")
        struct.pack_into("<I",raw,at+12,P.ZIP_CD_MAX+1)
        self.archive.write_bytes(raw)
        with self.assertRaises(ValueError):P.check_directory(self.archive)
        self.assertFalse(self.output.exists())

    def test_stream_elf_preserves_alignment_logic(self):
        member=bytearray(120)
        member[:6]=b"\x7fELF\x02\x01"
        struct.pack_into("<H",member,18,183)
        struct.pack_into("<Q",member,32,64)
        struct.pack_into("<HH",member,54,56,1)
        struct.pack_into("<IIQQQQQQ",member,64,1,5,0,0,0,4096,4096,16384)
        self.assertEqual(E.elf_metadata(bytes(member)),E.elf_metadata_stream(io.BytesIO(member),len(member)))
        bad=bytearray(member);struct.pack_into("<Q",bad,64+8,1)
        for f in (lambda:E.elf_metadata(bytes(bad)),lambda:E.elf_metadata_stream(io.BytesIO(bad),len(bad))):
            with self.assertRaises(ValueError):f()

    @unittest.skipUnless(os.environ.get("PHANTOM_TEST_FULL_2GB_ZIP")=="1","only in isolated hosted boundary run")
    def test_exact_2gb_envelope_zip_stream(self):
        original=self.root/"synthetic.enc"
        with original.open("wb") as f:f.truncate(P.ENVELOPE_MAX)
        with zipfile.ZipFile(self.archive,"w",compression=zipfile.ZIP_STORED,allowZip64=True) as z:
            z.writestr("source-commit.txt",SHA+"\n")
            z.write(original,"Phantom.apk.enc")
        self.assertTrue(P.artifact_size_ok(self.archive.stat().st_size))
        P.exact_envelope_zip(self.archive,self.output,SHA)
        self.assertEqual(self.output.stat().st_size,P.ENVELOPE_MAX)
        self.assertEqual(digest(original),digest(self.output))
        print("BETA_2GB_ZIP_STREAM_OK envelope_bytes",P.ENVELOPE_MAX,"zip_bytes",self.archive.stat().st_size,flush=True)

if __name__=="__main__":unittest.main()
