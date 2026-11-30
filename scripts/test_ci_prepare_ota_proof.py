#!/usr/bin/env python3
"""Regression for the read-only release metadata request, no live token needed."""
import hashlib
import io
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import urllib.error
import urllib.request

import ci_prepare_ota_proof as proof


class ReleaseMetadataTest(unittest.TestCase):
    def test_token_is_confined_to_fixed_metadata_request(self):
        expected = [{"tag_name": "v0.3.47"}]
        with patch.dict(os.environ, {"PHANTOM_OTA_METADATA_TOKEN": "synthetic-test-token"}), \
                patch.object(urllib.request, "urlopen", return_value=io.BytesIO(json.dumps(expected).encode())) as fetch:
            self.assertEqual(proof.release_metadata(), expected)
        request = fetch.call_args.args[0]
        self.assertEqual(request.full_url, f"https://api.github.com/repos/{proof.REPO}/releases?per_page=20")
        self.assertEqual(request.get_header("Authorization"), "Bearer synthetic-test-token")
        self.assertNotIn("Authorization", request.headers)
        redirect = urllib.request.HTTPRedirectHandler().redirect_request(
            request, None, 302, "Found", {}, "https://example.invalid/")
        self.assertIsNone(redirect.get_header("Authorization"))
        self.assertEqual(fetch.call_args.kwargs["timeout"], 30)

    def test_local_request_without_token_stays_unauthenticated(self):
        with patch.dict(os.environ, {}, clear=True), \
                patch.object(urllib.request, "urlopen", return_value=io.BytesIO(b"[]")) as fetch:
            self.assertEqual(proof.release_metadata(), [])
        self.assertIsNone(fetch.call_args.args[0].get_header("Authorization"))

    def test_api_failure_is_not_accepted_as_ota_success(self):
        failure = urllib.error.HTTPError("https://api.github.com/", 403, "rate limit exceeded", {}, None)
        with patch.object(urllib.request, "urlopen", side_effect=failure), self.assertRaises(urllib.error.HTTPError):
            proof.release_metadata()

    def test_metadata_size_bound_remains_enforced(self):
        with patch.object(urllib.request, "urlopen", return_value=io.BytesIO(b"x" * (2 * 1024 * 1024 + 1))), \
                self.assertRaises(AssertionError):
            proof.release_metadata()

    def test_public_asset_download_never_receives_token_and_verifies_digest(self):
        data = b"fixture" * 1024
        url = f"https://github.com/{proof.REPO}/releases/download/v0.3.47/phantom-universal-release.apk"
        expected = hashlib.sha256(data).hexdigest()
        with tempfile.TemporaryDirectory() as folder, \
                patch.dict(os.environ, {"PHANTOM_OTA_METADATA_TOKEN": "synthetic-test-token"}), \
                patch.object(urllib.request, "urlopen", return_value=io.BytesIO(data)) as fetch:
            path = Path(folder) / "baseline.apk"
            proof.download(url, path, len(data), expected)
            fetch.assert_called_once_with(url, timeout=60)
            self.assertEqual(path.read_bytes(), data)
        with tempfile.TemporaryDirectory() as folder, \
                patch.object(urllib.request, "urlopen", return_value=io.BytesIO(data)), \
                self.assertRaises(AssertionError):
            proof.download(url, Path(folder) / "bad.apk", len(data), "0" * 64)


if __name__ == "__main__":
    unittest.main()
