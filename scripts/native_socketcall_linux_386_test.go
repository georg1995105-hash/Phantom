//go:build linux && 386

package bufio

import (
    "bytes"
    "net"
    "os"
    "os/exec"
    "runtime"
    "syscall"
    "testing"
    "time"
    "unsafe"

    "golang.org/x/sys/unix"
)

func packetVector(payloads [][]byte) ([]mmsghdr, []unix.Iovec) {
    vectors := make([]unix.Iovec, len(payloads))
    messages := make([]mmsghdr, len(payloads))
    for i, payload := range payloads {
        vectors[i].Base = &payload[0]
        vectors[i].SetLen(len(payload))
        messages[i].msgHdr.Iov = &vectors[i]
        messages[i].msgHdr.Iovlen = 1
    }
    return messages, vectors
}

func testPacketBatches(t *testing.T) {
    t.Helper()
    receiver, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
    if err != nil { t.Fatal(err) }
    defer receiver.Close()
    sender, err := net.DialUDP("udp4", nil, receiver.LocalAddr().(*net.UDPAddr))
    if err != nil { t.Fatal(err) }
    defer sender.Close()
    receiver.SetReadDeadline(time.Now().Add(3 * time.Second))
    raw, err := sender.SyscallConn()
    if err != nil { t.Fatal(err) }
    writes := [][]byte{[]byte("first-datagram"), []byte("second-datagram")}
    messages, iov := packetVector(writes)
    var count int
    var errno syscall.Errno
    if err := raw.Control(func(fd uintptr) {
        count, errno = mmsgSyscall(unix.SYS_SENDMMSG, int(fd), messages, 0)
    }); err != nil { t.Fatal(err) }
    if errno != 0 || count != 2 { t.Fatalf("send batch: count=%d errno=%v", count, errno) }
    for _, want := range writes {
        b := make([]byte, 64)
        n, _, err := receiver.ReadFromUDP(b)
        if err != nil { t.Fatal(err) }
        if !bytes.Equal(b[:n], want) { t.Fatalf("datagram mismatch: %q", b[:n]) }
    }
    for _, payload := range writes {
        if _, err := receiver.WriteToUDP(payload, sender.LocalAddr().(*net.UDPAddr)); err != nil { t.Fatal(err) }
    }
    reads := [][]byte{make([]byte, 64), make([]byte, 64)}
    received, readIOV := packetVector(reads)
    if err := raw.Control(func(fd uintptr) {
        count, errno = mmsgSyscall(unix.SYS_RECVMMSG, int(fd), received, unix.MSG_DONTWAIT)
    }); err != nil { t.Fatal(err) }
    if errno != 0 || count != 2 { t.Fatalf("receive batch: count=%d errno=%v", count, errno) }
    for i, want := range writes {
        if !bytes.Equal(reads[i][:received[i].msgLen], want) { t.Fatalf("received payload mismatch") }
    }
    runtime.KeepAlive(iov)
    runtime.KeepAlive(readIOV)
    bad := []mmsghdr{{}}
    if _, errno := mmsgSyscall(unix.SYS_SENDMMSG, -1, bad, 0); errno != syscall.EBADF {
        t.Fatalf("bad descriptor must preserve EBADF, got %v", errno)
    }
}

func TestPacketBatchRoundTrip(t *testing.T) { testPacketBatches(t) }

func TestAndroidDirectSyscallDenylist(t *testing.T) {
    if mode := os.Getenv("PHANTOM_SOCKETCALL_CHILD"); mode != "" {
        runtime.LockOSThread()
        defer runtime.UnlockOSThread()
        unix.Setrlimit(unix.RLIMIT_CORE, &unix.Rlimit{})
        if err := unix.Prctl(unix.PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0); err != nil { t.Fatal(err) }
        filter := []unix.SockFilter{
            {Code: unix.BPF_LD | unix.BPF_W | unix.BPF_ABS, K: 0},
            {Code: unix.BPF_JMP | unix.BPF_JEQ | unix.BPF_K, K: unix.SYS_SENDMMSG, Jf: 1},
            {Code: unix.BPF_RET | unix.BPF_K, K: unix.SECCOMP_RET_TRAP},
            {Code: unix.BPF_JMP | unix.BPF_JEQ | unix.BPF_K, K: unix.SYS_RECVMMSG, Jf: 1},
            {Code: unix.BPF_RET | unix.BPF_K, K: unix.SECCOMP_RET_TRAP},
            {Code: unix.BPF_RET | unix.BPF_K, K: unix.SECCOMP_RET_ALLOW},
        }
        program := unix.SockFprog{Len: uint16(len(filter)), Filter: &filter[0]}
        if err := unix.Prctl(unix.PR_SET_SECCOMP, unix.SECCOMP_MODE_FILTER,
            uintptr(unsafe.Pointer(&program)), 0, 0); err != nil { t.Fatal(err) }
        runtime.KeepAlive(filter)
        if mode == "direct" {
            unix.Syscall6(unix.SYS_SENDMMSG, 0, 0, 0, 0, 0, 0)
            t.Fatal("forbidden direct syscall unexpectedly returned")
        }
        testPacketBatches(t)
        return
    }
    for _, mode := range []string{"direct", "socketcall"} {
        cmd := exec.Command(os.Args[0], "-test.run=^TestAndroidDirectSyscallDenylist$", "-test.v")
        cmd.Env = append(os.Environ(), "PHANTOM_SOCKETCALL_CHILD="+mode)
        output, err := cmd.CombinedOutput()
        if mode == "direct" {
            if err == nil || !bytes.Contains(output, []byte("SIGSYS")) {
                t.Fatalf("negative control did not reproduce SIGSYS: %v %s", err, output)
            }
        } else if err != nil {
            t.Fatalf("socketcall must transfer packets under the same denylist: %v %s", err, output)
        }
    }
}
