#!/usr/bin/env python3
"""Read-only proof that the installed signed app materialized its own geo assets.

The caller authenticates the APK and performs ordinary VPN START/STOP. This
helper never writes private files, grants permissions, or starts application
components. Legacy files may also be checked after an in-place upgrade.
"""
import hashlib
from pathlib import Path
import re
import shlex
import subprocess
import time
import zipfile


PACKAGE = "xyz.wraithnet.phantom"
ASSET_ROOT = f"/data/user/0/{PACKAGE}/files/xray-assets"
NAMES = ("geoip.dat", "geosite.dat")


def _adb(*args, missing_ok=False, timeout=5):
    result = subprocess.run(["adb", *args], capture_output=True, text=True, timeout=timeout)
    if missing_ok and result.returncode == 1 and not result.stdout.strip() and not result.stderr.strip():
        return None
    if result.returncode:
        raise AssertionError("Read-only geo-assets command failed: " +
                             repr(args) + ": " + (result.stderr or result.stdout).strip())
    return result.stdout.strip()


def verify_runtime_assets(apk: Path, version_code: int, *, legacy: bool = False,
                          wait_seconds: float = 15.0) -> dict:
    """Compare both actual private files with both entries of an authenticated APK.

    ``legacy=True`` checks the unversioned .47 layout, including unchanged old
    files after OTA. Otherwise only the exact installed version directory is
    accepted. A missing file has a finite appearance window; malformed output,
    an operational ADB error, or a size/hash mismatch fails immediately.
    """
    if type(version_code) is not int or version_code <= 0:
        raise ValueError("A positive exact APK versionCode is required")
    if not 0 <= wait_seconds <= 30:
        raise ValueError("Geo-assets appearance deadline must be between 0 and 30 seconds")
    started = time.monotonic()
    if _adb("shell", "getprop", "ro.kernel.qemu") != "1" or _adb("shell", "id", "-u") != "0":
        raise AssertionError("Geo-assets proof requires the already-rooted disposable AVD")
    package = _adb("shell", "dumpsys", "package", PACKAGE)
    codes = re.findall(r"(?m)^\s*versionCode=(\d+)\b", package)
    if len(codes) != 1:
        raise AssertionError("Expected one installed Phantom versionCode")
    installed_code = int(codes[0])
    if installed_code < version_code or (not legacy and installed_code != version_code):
        raise AssertionError("Installed APK does not match the geo-assets version directory")

    expected = {}
    with zipfile.ZipFile(apk) as archive:
        for name in NAMES:
            entries = [entry for entry in archive.infolist() if entry.filename == "assets/" + name]
            if len(entries) != 1 or entries[0].file_size <= 0:
                raise AssertionError("APK must contain exactly one nonempty " + name)
            hasher = hashlib.sha256()
            with archive.open(entries[0]) as source:
                for chunk in iter(lambda: source.read(256 * 1024), b""):
                    hasher.update(chunk)
            expected[name] = {"bytes": entries[0].file_size, "apk_asset_sha256": hasher.hexdigest()}

    directory = ASSET_ROOT if legacy else f"{ASSET_ROOT}/{version_code}"
    paths = {name: directory + "/" + name for name in NAMES}
    exists = " && ".join(shlex.join(["test", "-f", path]) for path in paths.values())
    waiting = time.monotonic()
    deadline = waiting + wait_seconds
    while _adb("shell", exists, missing_ok=True) is None:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise AssertionError("The app did not materialize both geo assets in " + directory)
        time.sleep(min(.25, remaining))
    appeared = time.monotonic()

    assets = {}
    for name, path in paths.items():
        size = _adb("shell", "stat", "-c", "%s", path)
        hashed = _adb("shell", "sha256sum", path).split()
        if not size.isdigit() or len(hashed) != 2 or hashed[1] != path or not re.fullmatch(r"[0-9a-f]{64}", hashed[0]):
            raise AssertionError("Malformed runtime geo-assets identity for " + path)
        if int(size) != expected[name]["bytes"] or hashed[0] != expected[name]["apk_asset_sha256"]:
            raise AssertionError("Runtime geo asset does not match the accepted APK: " + path)
        assets[name] = {**expected[name], "runtime_path": path, "runtime_sha256": hashed[0]}
    return {"source_version_code": version_code, "installed_version_code": installed_code,
            "legacy_layout": legacy, "runtime_directory": directory, "assets": assets,
            "appearance_wait_seconds": appeared - waiting,
            "verification_seconds": time.monotonic() - started}
