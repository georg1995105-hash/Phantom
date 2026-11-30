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


def apk_identity(path, sdk):
    text = command(str(sdk / "apksigner"), "verify", "--print-certs", str(path))
    certs = re.findall(r"Signer #[0-9]+ certificate SHA-256 digest: ([0-9a-f]{64})", text)
    assert len(certs) == 1, "Expected exactly one verified APK signer"
    package = command(str(sdk / "aapt"), "dump", "badging", str(path)).splitlines()[0]
    fields = dict(re.findall(r"([A-Za-z][A-Za-z0-9]*)='([^']*)'", package))
    assert fields.get("name") == "xyz.wraithnet.phantom", package
    assert fields.get("versionCode", "").isdigit(), package
    return certs[0], fields["versionName"], int(fields["versionCode"])


def certificate(path, sdk):
    return apk_identity(path, sdk)[0]


def version(value):
    match = re.fullmatch(r"v?([0-9]+)\.([0-9]+)\.([0-9]+)(?:-beta\.[0-9]+)?", value)
    assert match, f"Unsupported candidate version: {value}"
    return tuple(map(int, match.groups()))


def device_free_bytes():
    # Android toybox df uses KiB with -k. Existing app/installer bytes are
    # already excluded from available space; do not add them a second time.
    fields = command("adb", "shell", "df", "-k", DEVICE_ROOT).splitlines()[-1].split()
    assert len(fields) >= 6 and fields[-3].isdigit(), "Cannot read emulator free space"
    return int(fields[-3]) * 1024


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


def release_metadata():
    """Use the read-only Actions token for the fixed metadata API only.

    Never forward it on HTTP redirects or attach it to public APK downloads.
    A metadata error remains a failed gate; all baseline checks are unchanged.
    """
    request = urllib.request.Request(
        f"https://api.github.com/repos/{REPO}/releases?per_page=20",
        headers={"Accept": "application/vnd.github+json", "User-Agent": "Phantom-CI-OTA-proof"},
    )
    token = os.environ.get("PHANTOM_OTA_METADATA_TOKEN")
    if token:
        request.add_unredirected_header("Authorization", "Bearer " + token)
    with urllib.request.urlopen(request, timeout=30) as response:
        body = response.read(2 * 1024 * 1024 + 1)
    assert len(body) <= 2 * 1024 * 1024, "Release metadata exceeds the size limit"
    return json.loads(body)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("target", type=Path)
    parser.add_argument("--require-official-target", action="store_true")
    parser.add_argument("--evidence", type=Path, default=Path("ota-evidence/host.json"))
    args = parser.parse_args()
    sdk = Path(os.environ["ANDROID_HOME"]) / "build-tools/35.0.0"
    target_cert, target_version, target_code = apk_identity(args.target, sdk)
    target_sha256 = digest(args.target)
    target_bytes = args.target.stat().st_size
    assert 1024 < target_bytes < LIMIT, "Unsupported candidate APK size"
    if args.require_official_target:
        assert target_cert == OFFICIAL_CERT, "Candidate is not officially signed"
    releases = sorted((r for r in release_metadata() if not r["draft"] and not r["prerelease"]
                       and re.fullmatch(r"v[0-9]+\.[0-9]+\.[0-9]+", r["tag_name"])
                       and version(r["tag_name"]) < version(target_version)
                       and not any(a.get("digest") == "sha256:" + target_sha256 for a in r["assets"])),
                      key=lambda r: version(r["tag_name"]), reverse=True)[:3]
    assert len(releases) == 3, "Three supported previous stable baselines are required"
    receipt = dict(schema=1, scope="official-signed" if target_cert == OFFICIAL_CERT else "ci-temp-signed",
                   target_sha256=target_sha256, target_bytes=target_bytes,
                   target_certificate_sha256=target_cert, target_version=target_version,
                   target_version_code=target_code, bases=[])
    # This path belongs only to this proof on the disposable emulator.
    command("adb", "shell", "rm", "-rf", DEVICE_ROOT)
    command("adb", "shell", "mkdir", "-p", DEVICE_ROOT)
    assets = []
    for release in releases:
        matches = [a for a in release["assets"]
                   if a["name"] == "phantom-universal-release.apk" and a.get("state") == "uploaded"]
        assert len(matches) == 1, f"Missing unambiguous universal APK in {release['tag_name']}"
        asset = matches[0]
        assert 1024 < asset["size"] < LIMIT
        assets.append(asset)
    # make_patch requires a patch below 80% of target bytes. Reserve all three
    # shell fixtures plus one Android copy of base/patch/reconstructed output.
    # The corruption test flips a byte in-place and does not create another APK.
    patch_upper_bound = (target_bytes * 8 + 9) // 10
    fixture_upper_bound = sum(a["size"] for a in assets) + len(assets) * patch_upper_bound
    work_upper_bound = max(a["size"] for a in assets) + patch_upper_bound + target_bytes
    reserve = 64 * 1024 * 1024
    available = device_free_bytes()
    required = fixture_upper_bound + work_upper_bound + reserve
    receipt["device_space"] = dict(available_before=available, required_upper_bound=required,
                                   fixture_upper_bound=fixture_upper_bound,
                                   android_work_upper_bound=work_upper_bound, reserve_bytes=reserve)
    assert available >= required, f"OTA proof needs {required} emulator bytes; available {available}"
    args.evidence.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="phantom-ota-proof-") as directory:
        folder = Path(directory)
        for index, (release, asset) in enumerate(zip(releases, assets)):
            expected = asset["digest"].removeprefix("sha256:")
            base, patch = folder / f"base-{index}.apk", folder / f"patch-{index}.phdelta"
            elapsed = download(asset["browser_download_url"], base, asset["size"], expected)
            base_cert, base_version, base_code = apk_identity(base, sdk)
            assert base_cert == OFFICIAL_CERT, "Previous APK certificate mismatch"
            assert base_version == release["tag_name"][1:], "Release tag differs from APK version"
            assert base_code < target_code, "Baseline is not an older installable version"
            metrics = folder / "metrics.json"
            assert make_patch(str(base), str(args.target), str(patch), metrics_output=str(metrics)), (
                f"No effective delta for supported baseline {release['tag_name']}")
            item = dict(tag=release["tag_name"], base_sha256=expected, base_bytes=base.stat().st_size,
                        base_version_code=base_code, base_certificate_sha256=base_cert,
                        patch_sha256=digest(patch), patch_bytes=patch.stat().st_size,
                        host_download_seconds=elapsed, host_delta_metrics=json.loads(metrics.read_text()))
            receipt["bases"].append(item)
            for path in (base, patch):
                command("adb", "push", str(path), f"{DEVICE_ROOT}/{path.name}")
                path.unlink()
            print("PHANTOM_OTA_HOST " + json.dumps(item, sort_keys=True), flush=True)
        receipt["device_space"]["actual_fixture_bytes"] = sum(
            item["base_bytes"] + item["patch_bytes"] for item in receipt["bases"])
        receipt["device_space"]["actual_android_work_peak_bytes"] = max(
            item["base_bytes"] + item["patch_bytes"] + target_bytes for item in receipt["bases"])
        manifest = folder / "manifest.json"
        manifest.write_text(json.dumps(receipt, indent=2, sort_keys=True) + "\n", encoding="utf-8")
        command("adb", "push", str(manifest), DEVICE_ROOT + "/manifest.json")
        shutil.copyfile(manifest, args.evidence)
    print(f"Prepared {len(receipt['bases'])} Android OTA proofs ({receipt['scope']})", flush=True)


if __name__ == "__main__":
    main()
