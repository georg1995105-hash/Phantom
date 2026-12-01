"""Exercise the exact inline, trusted stable OTA manifest publisher script."""

import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


ROOT = Path(__file__).resolve().parent.parent
WORKFLOW = ROOT / ".github/workflows/quick-apk.yml"


def publisher_script():
    data = WORKFLOW.read_text(encoding="utf-8")
    begin = "          python3 - <<'PYMETA'\n"
    end = "\n          PYMETA\n"
    assert data.count(begin) == 1 and data.count(end) == 1
    code = data.split(begin, 1)[1].split(end, 1)[0]
    return "\n".join(line[10:] if line.startswith("          ") else line
                     for line in code.splitlines()) + "\n"


class ReleaseOtaMetadataTest(unittest.TestCase):
    def run_script(self, *, bad_delta=False, include_apk=True):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            asset_dir = root / "release-assets"
            delta_dir = asset_dir / "deltas"
            delta_dir.mkdir(parents=True)
            if include_apk:
                (asset_dir / "phantom-universal-release.apk").write_bytes(b"mock signed APK bytes")
            patch_name = "unexpected-patch.apkdelta" if bad_delta else "phantom-delta-from-v0.3.55.apkdelta"
            (delta_dir / patch_name).write_bytes(b"mock verified binary patch")
            (root / "notes.md").write_text("Release notes\n", encoding="utf-8")
            env = dict(os.environ, GITHUB_REPOSITORY="georg1995105-hash/Phantom",
                       TAG="v0.3.56", RUNNER_TEMP=str(root))
            result = subprocess.run([sys.executable, "-c", publisher_script()],
                                    cwd=root, env=env, text=True, capture_output=True)
            manifest = asset_dir / "phantom-ota-metadata.json"
            record = json.loads(manifest.read_text(encoding="utf-8")) if manifest.exists() else None
            return result, record, asset_dir

    def test_stable_manifest_contains_exact_verified_apk_and_delta(self):
        result, record, _ = self.run_script()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(record["tag_name"], "v0.3.56")
        self.assertFalse(record["draft"] or record["prerelease"])
        self.assertEqual(len(record["assets"]), 2)
        for entry, payload in zip(record["assets"],
                                  [b"mock signed APK bytes", b"mock verified binary patch"]):
            self.assertEqual(entry["digest"], "sha256:" + hashlib.sha256(payload).hexdigest())
            self.assertEqual(entry["size"], len(payload))
            self.assertEqual(entry["state"], "uploaded")
            self.assertEqual(entry["browser_download_url"],
                             f'https://github.com/georg1995105-hash/Phantom/releases/download/v0.3.56/{entry["name"]}')

    def test_rejects_unexpected_delta_asset_name(self):
        result, record, _ = self.run_script(bad_delta=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertIsNone(record)

    def test_missing_apk_fails_closed(self):
        result, record, _ = self.run_script(include_apk=False)
        self.assertNotEqual(result.returncode, 0)
        self.assertIsNone(record)


if __name__ == "__main__":
    unittest.main()
