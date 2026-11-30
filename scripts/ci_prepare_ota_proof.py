#!/usr/bin/env python3
"""Stage recent signed release -> candidate deltas for the Android decoder.

Runs only on disposable CI emulators. Public delivery timing is recorded on the
host; the instrumentation test records reconstruction/hash timing on Android.
No source, package, digest or signing check is disabled for this test.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import time
import urllib.request

from build_apk_delta import make_patch

REPO = "georg1995105-hash/Phantom"
OFFICIAL_CERT = "86bc0b32349dec451d94ed402a1addc1ad3ec6084439cb8dc05aee88e5d8a4ca"
DEVICE_ROOT = "/data/local/tmp/phantom-ota-proof"
LIMIT = 250 * 1024 * 1024


def command(*args):
    return subprocess.check_output(args, text=True, stderr=subprocess.STDOUT).strip()


def digest(path):
    h = hashlib.sha256()
    with open(path, "rb") as source:
        for chunk in iter(lambda: source.read(128 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def certificate(path, sdk):
    text = command(str(sdk / "apksigner"), "verify", "--print-certs", str(path))
    certs = re.findall(r"Signer #[0-9]+ certificate SHA-256 digest: ([0-9a-f]{64})", text)
    assert len(certs) == 1, "Expected exactly one verified APK signer"
    package = command(str(sdk / "aapt"), "dump", "badging", str(path)).splitlines()[0]
    assert "package: name='xyz.wraithnet.phantom'" in package, package
    return certs[0]


def download(url, output, length, expected):
    assert url.startswith(f"https://github.com/{REPO}/releases/download/v")
    assert re.fullmatch(r"[0-9a-f]{64}", expected) and 1024 < length < LIMIT
    started = time.monotonic()
    received = 0
    with urllib.request.urlopen(url, timeout=60) as response, open(output, "wb") as target:
        while True:
            block = response.read(128 * 1024)
            if not block:
                break
            received += len(block)
            assert received <= length, "Release body exceeded authenticated length"
            target.write(block)
    elapsed = time.monotonic() - started
    assert received == length and digest(output) == expected, "Release digest/length mismatch"
    return elapsed


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("target", type=Path)
    parser.add_argument("--require-official-target", action="store_true")
    parser.add_argument("--evidence", type=Path, default=Path("ota-evidence/host.json"))
    args = parser.parse_args()
    sdk = Path(os.environ["ANDROID_HOME"]) / "build-tools/35.0.0"
    target_cert = certificate(args.target, sdk)
    target_sha256 = digest(args.target)
    if args.require_official_target:
        assert target_cert == OFFICIAL_CERT, "Candidate is not officially signed"
    request = urllib.request.Request(
        f"https://api.github.com/repos/{REPO}/releases?per_page=20",
        headers={"Accept": "application/vnd.github+json", "User-Agent": "Phantom-CI-OTA-proof"},
    )
    with urllib.request.urlopen(request, timeout=30) as response:
        body = response.read(2 * 1024 * 1024 + 1)
    assert len(body) <= 2 * 1024 * 1024
    releases = sorted((r for r in json.loads(body) if not r["draft"] and not r["prerelease"]
                       and re.fullmatch(r"v[0-9]+\.[0-9]+\.[0-9]+", r["tag_name"])
                       and not any(a.get("digest") == "sha256:" + target_sha256 for a in r["assets"])),
                      key=lambda r: r["published_at"], reverse=True)[:3]
    assert len(releases) == 3, "Three supported previous stable baselines are required"
    receipt = dict(schema=1, scope="official-signed" if target_cert == OFFICIAL_CERT else "ci-temp-signed",
                   target_sha256=target_sha256, target_bytes=args.target.stat().st_size,
                   target_certificate_sha256=target_cert, bases=[])
    # This path belongs only to this proof on the disposable emulator.
    command("adb", "shell", "rm", "-rf", DEVICE_ROOT)
    command("adb", "shell", "mkdir", "-p", DEVICE_ROOT)
    args.evidence.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="phantom-ota-proof-") as directory:
        folder = Path(directory)
        for index, release in enumerate(releases):
            asset = next(a for a in release["assets"] if a["name"] == "phantom-universal-release.apk")
            expected = asset["digest"].removeprefix("sha256:")
            base, patch = folder / f"base-{index}.apk", folder / f"patch-{index}.phdelta"
            elapsed = download(asset["browser_download_url"], base, asset["size"], expected)
            assert certificate(base, sdk) == OFFICIAL_CERT, "Previous APK certificate mismatch"
            metrics = folder / "metrics.json"
            assert make_patch(str(base), str(args.target), str(patch), metrics_output=str(metrics)), (
                f"No effective delta for supported baseline {release['tag_name']}")
            item = dict(tag=release["tag_name"], base_sha256=expected, base_bytes=base.stat().st_size,
                        patch_sha256=digest(patch), patch_bytes=patch.stat().st_size,
                        host_download_seconds=elapsed, host_delta_metrics=json.loads(metrics.read_text()))
            receipt["bases"].append(item)
            for path in (base, patch):
                command("adb", "push", str(path), f"{DEVICE_ROOT}/{path.name}")
                path.unlink()
            print("PHANTOM_OTA_HOST " + json.dumps(item, sort_keys=True), flush=True)
        manifest = folder / "manifest.json"
        manifest.write_text(json.dumps(receipt, indent=2, sort_keys=True) + "\n", encoding="utf-8")
        command("adb", "push", str(manifest), DEVICE_ROOT + "/manifest.json")
        shutil.copyfile(manifest, args.evidence)
    print(f"Prepared {len(receipt['bases'])} Android OTA proofs ({receipt['scope']})", flush=True)


if __name__ == "__main__":
    main()
