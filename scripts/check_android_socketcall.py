#!/usr/bin/env python3
"""Run the actual Android x86 wrapper on the Linux/i386 syscall ABI first."""
from pathlib import Path
import os
import subprocess
import sys
import tempfile


def check(patched_module):
    root = Path(patched_module)
    source = (root / "common/bufio/packet_batch_mmsg_syscall_android_386.go").read_text()
    assert source.startswith("//go:build android && 386\n")
    # Keep the implementation byte-for-byte; only the test platform selector
    # changes. The final official APK must still pass real Android TV traffic.
    source = source.replace("//go:build android && 386", "//go:build linux && 386", 1)
    with tempfile.TemporaryDirectory(prefix="phantom-socketcall-") as td:
        work = Path(td)
        (work / "go.mod").write_text("module phantom-socketcall-check\n\ngo 1.26.0\n\nrequire golang.org/x/sys v0.47.0\n")
        (work / "go.sum").write_bytes((root / "go.sum").read_bytes())
        (work / "socketcall_386.go").write_text(source)
        (work / "types_386.go").write_text(
            'package bufio\nimport "golang.org/x/sys/unix"\n'
            'type mmsghdr struct { msgHdr unix.Msghdr; msgLen uint32 }\n')
        (work / "socketcall_386_test.go").write_bytes(
            Path(__file__).with_name("native_socketcall_linux_386_test.go").read_bytes())
        env = dict(os.environ, GOOS="linux", GOARCH="386", CGO_ENABLED="0")
        env.pop("GOFLAGS", None)  # Do not inherit the libbox alternate module file.
        subprocess.run(["go", "test", "-mod=readonly", "-v", "./..."], cwd=work, env=env, check=True)


if __name__ == "__main__":
    check(sys.argv[1])
