#!/usr/bin/env python3
"""Keep UDP batching within Android x86's Bionic socketcall ABI.

Pinned github.com/sagernet/sing uses direct Linux recvmmsg/sendmmsg traps.
Android x86 seccomp permits their socketcall suboperations (19/20), as used
by Bionic and golang.org/x/net, rather than direct traps 337/345.
No device security policy is changed. Other target ABIs keep upstream code.
"""
from pathlib import Path
import sys

UPSTREAM = '''func mmsgSyscall(trap uintptr, fd int, msgvec []mmsghdr, flags int) (int, syscall.Errno) {
\tr0, _, errno := unix.Syscall6(trap, uintptr(fd), uintptr(unsafe.Pointer(&msgvec[0])), uintptr(len(msgvec)), uintptr(flags), 0, 0)
\tif errno != 0 {
\t\treturn 0, errno
\t}
\treturn int(r0), 0
}
'''

GENERIC = '''//go:build (linux && (!android || !386)) || netbsd

package bufio

import (
    "syscall"
    "unsafe"
    "golang.org/x/sys/unix"
)

''' + UPSTREAM

ANDROID_386 = '''//go:build android && 386

package bufio

import (
    "runtime"
    "syscall"
    "unsafe"
    "golang.org/x/sys/unix"
)

// Match Bionic x86 socketcall: recvmmsg=19, sendmmsg=20. Do not issue the
// direct Linux syscall numbers: Android's seccomp kills the entire worker.
func mmsgSyscall(trap uintptr, fd int, msgvec []mmsghdr, flags int) (int, syscall.Errno) {
    var operation uintptr
    switch trap {
    case unix.SYS_RECVMMSG:
        operation = 19
    case unix.SYS_SENDMMSG:
        operation = 20
    default:
        return 0, syscall.EINVAL
    }
    n, errno := android386Socketcall(operation, uintptr(fd),
        uintptr(unsafe.Pointer(&msgvec[0])), uintptr(len(msgvec)), uintptr(flags))
    // The syscall argument vector contains integers, not GC-visible pointers.
    runtime.KeepAlive(msgvec)
    if errno != 0 {
        return 0, errno
    }
    return int(n), 0
}

// Match the pointer-lifetime contract of Go's syscall wrappers: the message
// vector must escape the movable goroutine stack before conversion to integers.
//go:uintptrescapes
func android386Socketcall(operation, fd, messages, count, flags uintptr) (uintptr, syscall.Errno) {
    args := [6]uintptr{fd, messages, count, flags, 0, 0}
    n, _, errno := syscall.Syscall(unix.SYS_SOCKETCALL, operation,
        uintptr(unsafe.Pointer(&args[0])), 0)
    return n, errno
}
'''


def patch(root):
    folder = Path(root) / "common/bufio"
    source = folder / "packet_batch_mmsg.go"
    generic = folder / "packet_batch_mmsg_syscall.go"
    android = folder / "packet_batch_mmsg_syscall_android_386.go"
    text = source.read_text()
    if UPSTREAM not in text:
        assert generic.read_text() == GENERIC and android.read_text() == ANDROID_386, "Unexpected partial/upstream patch"
        return
    assert text.count(UPSTREAM) == 1, "Pinned sing UDP syscall implementation changed"
    assert not generic.exists() and not android.exists(), "Unexpected syscall helper already exists"
    generic.write_text(GENERIC)
    android.write_text(ANDROID_386)
    source.write_text(text.replace(UPSTREAM, ""))


if __name__ == "__main__":
    patch(sys.argv[1])
    print("Pinned sing Android x86 socketcall compatibility patch applied")
