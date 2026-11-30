#!/usr/bin/env python3
"""Require stable Android framework services before installing the candidate."""
import argparse
import json
from pathlib import Path
import re
import subprocess
import time


def shell(*args):
    return subprocess.check_output(["adb", "shell", *args], text=True,
                                   stderr=subprocess.STDOUT, timeout=5).strip()


def page_size():
    try:
        result = shell("getconf", "PAGE_SIZE")
        assert result.isdigit() and int(result) in (4096, 16384, 65536)
        return {"page_size": int(result), "page_size_source": "getconf"}
    except subprocess.CalledProcessError as error:
        if "not found" not in error.output:
            raise
    # Android 8 lacks getconf. Read the actual kernel mapping page size rather
    # than guessing from the SDK or treating missing diagnostics as success.
    values = set(re.findall(r"(?m)^KernelPageSize:\s*(\d+)\s+kB\s*$", shell("cat", "/proc/self/smaps")))
    assert len(values) == 1, "Ambiguous kernel page size"
    value = int(values.pop()) * 1024
    assert value in (4096, 16384, 65536), "Unexpected kernel page size"
    return {"page_size": value, "page_size_source": "/proc/self/smaps"}


def wait_ready(folder):
    began = time.monotonic()
    previous = None
    stable = 0
    observations = []
    while time.monotonic() - began < 90:
        record = {"elapsed_seconds": time.monotonic() - began}
        try:
            assert shell("getprop", "sys.boot_completed") == "1"
            identity = tuple(shell("pidof", name) for name in ("system_server", "surfaceflinger"))
            assert all(re.fullmatch(r"[1-9][0-9]*", pid) for pid in identity)
            for name in ("window", "activity", "package"):
                assert shell("service", "check", name) == "Service " + name + ": found"
            assert "Physical size:" in shell("wm", "size")
            assert "package:" in shell("pm", "path", "android")
            stable = stable + 1 if identity == previous else 1
            previous = identity
            record.update(system_server_pid=identity[0], surfaceflinger_pid=identity[1], stable_samples=stable)
            if stable >= 3:
                record.update(page_size())
                observations.append(record)
                (folder / "framework-readiness.json").write_text(json.dumps(observations, indent=2) + "\n")
                print(json.dumps(record, sort_keys=True))
                return
        except (AssertionError, subprocess.SubprocessError) as error:
            stable = 0
            previous = None
            record["error"] = str(error)
        observations.append(record)
        time.sleep(2)
    (folder / "framework-readiness.json").write_text(json.dumps(observations, indent=2) + "\n")
    raise AssertionError("Android framework did not become stable before candidate installation")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--evidence", type=Path, required=True)
    args = parser.parse_args()
    args.evidence.mkdir(parents=True, exist_ok=True)
    wait_ready(args.evidence)
