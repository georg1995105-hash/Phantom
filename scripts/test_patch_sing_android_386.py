import tempfile
from pathlib import Path
import unittest

from patch_sing_android_386 import patch, UPSTREAM, GENERIC, ANDROID_386


class AndroidSocketcallPatchTest(unittest.TestCase):
    def test_scoped_patch_preserves_the_original_batch_implementation(self):
        with tempfile.TemporaryDirectory() as td:
            folder = Path(td) / "common/bufio"
            folder.mkdir(parents=True)
            original = "package bufio\n// Other upstream packet code remains unchanged.\n" + UPSTREAM
            (folder / "packet_batch_mmsg.go").write_text(original)
            patch(td)
            self.assertEqual(original.replace(UPSTREAM, ""), (folder / "packet_batch_mmsg.go").read_text())
            self.assertEqual(GENERIC, (folder / "packet_batch_mmsg_syscall.go").read_text())
            self.assertEqual(ANDROID_386, (folder / "packet_batch_mmsg_syscall_android_386.go").read_text())
            patch(td)  # A reused cloud work directory must be deterministic.

    def test_upstream_drift_is_rejected(self):
        with tempfile.TemporaryDirectory() as td:
            folder = Path(td) / "common/bufio"
            folder.mkdir(parents=True)
            (folder / "packet_batch_mmsg.go").write_text(UPSTREAM.replace("Syscall6", "ChangedSyscall"))
            with self.assertRaises((AssertionError, FileNotFoundError)):
                patch(td)
            self.assertFalse((folder / "packet_batch_mmsg_syscall_android_386.go").exists())

    def test_partial_or_modified_patch_is_not_silently_accepted(self):
        with tempfile.TemporaryDirectory() as td:
            folder = Path(td) / "common/bufio"
            folder.mkdir(parents=True)
            (folder / "packet_batch_mmsg.go").write_text(UPSTREAM)
            (folder / "packet_batch_mmsg_syscall.go").write_text("unexpected")
            with self.assertRaises(AssertionError):
                patch(td)
            self.assertEqual(UPSTREAM, (folder / "packet_batch_mmsg.go").read_text())


if __name__ == "__main__":
    unittest.main()
