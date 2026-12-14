#!/usr/bin/env python3
"""Android 17 emulator, preinstalled Beta, synthetic XHTTP peer only.

Measure physical network readiness separately from the first *new* VPN request.
An already open stream is observed separately: a new uplink need not preserve TCP.
No production profiles, raw connectivity dumps or preferences are exported.
"""
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shlex
import subprocess
import time

os.environ["STANDALONE_BETA"] = "true"
import private_upgrade as vpn
from ci_endpoint_proof import ORIGIN, tunnels

WIFI = "WIFI"
CELL = "CELLULAR"
OFFLINE = "OFFLINE"
CLOCK = time.monotonic
NC = ["adb", "shell", "-T", "toybox", "nc", "-w", "2"]


def route():
    # Physical default from ConnectivityService, not a radio toggle or VPN status.
    raw = vpn.adb("shell", "dumpsys", "connectivity")
    default = re.search(r"Active default network:\s*(\d+)", raw)
    if not default:
        return None
    for line in raw.splitlines():
        if not line.lstrip().startswith("NetworkAgentInfo{") or "network{" + default[1] + "}" not in line:
            continue
        caps = set(re.findall(r"\b\w+\b", line.partition(" nc{")[2].split("}", 1)[0]))
        if {"NOT_VPN", "INTERNET"} <= caps and "InterfaceName:" in line:
            for medium in (WIFI, CELL):
                if medium in caps:
                    return medium, int(default[1])
    return None


def wait_route(target, tun=None, timeout=40):
    deadline = CLOCK() + timeout
    while CLOCK() < deadline:
        if tun:
            assert tunnels() == tun, "TUN interface was lost or replaced during a network transition"
        current = route()
        if current and current[0] == target:
            return current
        if not current and target == OFFLINE:
            routes = vpn.adb("shell", "su", "0", "ip", "-4", "route", "show", "table", "all")
            if not re.search(r"^default .*dev (?:wlan|eth|rmnet|radio)\w*", routes, re.M):
                return None
        time.sleep(.2)
    raise AssertionError(f"Android did not establish the requested physical route: {target}")


def short_probe():
    request = b"GET /Handover HTTP/1.1\r\nHost: 198.18.0.1:34301\r\nConnection: close\r\n\r\n"
    try:
        result = subprocess.run(NC + ["-W", "2", "-q", "2", ORIGIN, "34301"],
                                input=request, capture_output=True, timeout=4)
    except subprocess.TimeoutExpired:
        return False
    return re.match(rb"HTTP/1\.[01] 204\b", result.stdout) is not None


def peer_connections():
    # The local HTTP fixture accepts the stream and waits for the remaining body.
    return {row.split()[9] for row in Path("/proc/net/tcp").read_text().splitlines()[1:]
            if row.split()[1] == "0100007F:85FD" and row.split()[3] == "01"}


def open_stream():
    payload = secrets.token_bytes(1048576)
    initial = peer_connections()
    proc = subprocess.Popen(NC + ["-W", "60", ORIGIN, "34301"], stdin=subprocess.PIPE,
                            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
    try:
        proc.stdin.write(b"POST /VpnTransfer HTTP/1.1\r\nHost: 198.18.0.1:34301\r\n"
                         b"Content-Length: 1048576\r\nConnection: close\r\n\r\n" + payload[:16384])
        proc.stdin.flush()
        deadline = CLOCK() + 6
        while CLOCK() < deadline:
            if peer_connections() - initial:
                return proc, payload
            time.sleep(.1)
        raise AssertionError("Pre-switch stream did not reach the local peer")
    except BaseException:
        proc.kill()
        proc.wait()
        raise


def finish_stream(proc, payload):
    try:
        response, _ = proc.communicate(payload[16384:], timeout=10)
        head, _, body = response.partition(b"\r\n\r\n")
        return bool(re.match(rb"HTTP/1\.[01] 200\b", head) and
                    body == hashlib.sha256(payload).digest() * 32768)
    except (BrokenPipeError, subprocess.TimeoutExpired):
        return False
    finally:
        if proc.poll() is None:
            proc.kill()
            proc.wait()


def toggle(medium, enabled):
    vpn.adb("shell", "svc", medium, "enable" if enabled else "disable")


def prove(label, start, target, tun, profile):
    actual = wait_route(target, tun)
    ready = CLOCK()
    failed = 0
    while not short_probe():
        failed += 1
        assert tunnels() == tun, "TUN changed before a successful probe"
        assert CLOCK() - ready < 30, f"{label}: no fresh TUN response within 30 s of the new route"
        time.sleep(.2)
    first = CLOCK()
    assert route() == actual, "Default route changed during the proof"
    print(f"{label}: observed route after {ready-start:.2f}s, first HTTP 204 after route "
          f"{first-ready:.2f}s, total {first-start:.2f}s, failed probes {failed}", flush=True)
    vpn.verify_tun_transfer()
    # Do not accept the previous route's stale connected state as recovery.
    deadline = ready + 50
    while CLOCK() < deadline:
        state, present = vpn.snapshot()
        assert present and tunnels() == tun, "TUN replaced after the physical route change"
        assert state.get("vpn_last_profile_ref") == profile, "Selected profile changed"
        if CLOCK() - ready >= 3 and state.get("vpn_status") == "connected":
            assert route() == actual and short_probe(), "Recovered route did not stay usable"
            return actual
        time.sleep(.3)
    raise AssertionError(f"{label}: VPN did not return to connected state")


def switch(source, target, tun, profile):
    before = wait_route(source, tun)
    assert short_probe(), "No working pre-switch tunnel"
    proc, payload = open_stream()
    try:
        start = CLOCK()
        toggle("wifi", target == WIFI)
        after = prove(f"{source} -> {target}", start, target, tun, profile)
        assert before[1] != after[1], "Android physical network ID did not change"
        survived = finish_stream(proc, payload)
        print(f"Pre-switch TCP stream survived and verified: {survived}", flush=True)
    finally:
        if proc.poll() is None:
            proc.kill()
            proc.wait()


def main():
    assert __debug__ and vpn.PKG == "xyz.wraithnet.phantom.beta"
    assert vpn.adb("shell", "getprop", "ro.kernel.qemu").strip() == "1"
    assert vpn.adb("shell", "getprop", "ro.build.version.sdk").strip() == "37"
    assert vpn.adb("shell", "id", "-u").strip() == "2000"
    assert not tunnels()
    peers = Path("peers.json")
    if not peers.exists():
        peers = Path("app/src/androidTest/assets/peers.json")
    uri = json.loads(peers.read_text())["VLESS-XHTTP"]
    assert re.fullmatch(r"vless://[a-f0-9-]+@10\.0\.2\.2:34103\?type=xhttp&security=none&path=%2Fphantom", uri)
    print("Disposable phone37 Beta", vpn.installed(), flush=True)
    toggle("data", True)
    toggle("wifi", True)
    wait_route(WIFI)
    assert not short_probe(), "Synthetic TUN-only target was directly reachable"
    vpn.adb("shell", "appops", "set", vpn.PKG, "ACTIVATE_VPN", "allow")
    vpn.adb("shell", shlex.join(["am", "start", "-W", "-n", vpn.ACTIVITY,
                                 "-a", "android.intent.action.VIEW", "-d", uri + "#PersonalUpgrade"]))
    vpn.ui("PersonalUpgrade")
    vpn.ui("Подключить VPN", click=True)
    vpn.ui("Подключено")
    _, profile = vpn.active()
    tun = tunnels()
    assert len(tun) == 1
    switch(WIFI, CELL, tun, profile)
    vpn.adb("shell", "input", "keyevent", "KEYCODE_HOME")
    vpn.adb("shell", "input", "keyevent", "KEYCODE_SLEEP")
    try:
        time.sleep(1)
        assert "mWakefulness=Asleep" in vpn.adb("shell", "dumpsys", "power")
        switch(CELL, WIFI, tun, profile)
        assert "mWakefulness=Asleep" in vpn.adb("shell", "dumpsys", "power")
    finally:
        vpn.adb("shell", "input", "keyevent", "KEYCODE_WAKEUP")
        vpn.adb("shell", "wm", "dismiss-keyguard")

    # Reverse immediately on a confirmed change, not just two svc commands.
    toggle("wifi", False)
    wait_route(CELL, tun)
    start = CLOCK()
    toggle("wifi", True)
    prove("Rapid Wi-Fi -> mobile -> Wi-Fi return", start, WIFI, tun, profile)

    toggle("data", False)
    toggle("wifi", False)
    wait_route(OFFLINE, tun)
    time.sleep(2)
    assert not short_probe(), "Unexpected TUN response with both physical routes disabled"
    assert tunnels() == tun
    start = CLOCK()
    toggle("data", True)
    prove("Offline -> mobile", start, CELL, tun, profile)
    vpn.adb("shell", "am", "start", "-W", "-n", vpn.ACTIVITY)
    vpn.ui("Отключить VPN", click=True)
    vpn.ui("Отключено")
    assert vpn.stopped()
    toggle("wifi", True)
    wait_route(WIFI)
    for _ in range(10):
        time.sleep(.5)
        assert vpn.stopped(), "Manual disconnect was overridden by a network event"
    assert not short_probe()
    print("HANDOVER PASS: XHTTP emulator only, same observed TUN, fresh traffic and manual stop. "
          "Does not prove physical carrier timing, continuous TCP or Android lockdown.", flush=True)


if __name__ == "__main__":
    if not __debug__:
        raise RuntimeError("Checks must not be disabled")
    main()
