#!/usr/bin/env python3
"""Android 17 emulator, preinstalled Beta, synthetic XHTTP peer only.

Measure physical network readiness separately from the first *new* VPN request.
An already open stream is observed separately: a new uplink need not preserve TCP.
No production profiles, raw connectivity dumps or preferences are exported.
"""
import concurrent.futures
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shlex
import subprocess
import time
import threading

os.environ["STANDALONE_BETA"] = "true"
import private_upgrade as vpn
from ci_endpoint_proof import ORIGIN, tunnels, physical_entry_payloads, physical_entry_probe, screen_is_off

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
    scan_at = CLOCK() + 6
    while CLOCK() < deadline:
        if tun:
            assert tunnels() == tun, "TUN interface was lost or replaced during a network transition"
        current = route()
        if current and current[0] == target:
            return current
        if target == WIFI and CLOCK() > scan_at:
            print("Requested emulator Wi-Fi rescan while awaiting association", flush=True)
            vpn.adb("shell", "cmd", "wifi", "start-scan")
            scan_at = CLOCK() + 12
        if not current and target == OFFLINE:
            routes = vpn.adb("shell", "su", "0", "ip", "-4", "route", "show", "table", "all")
            if not re.search(r"^default .*dev (?:wlan|eth|rmnet|radio)\w*", routes, re.M):
                return None
        time.sleep(.2)
    for line in vpn.adb("shell", "dumpsys", "connectivity").splitlines():
        if line.lstrip().startswith(("NetworkAgentInfo{", "Active default network:")):
            print("Route diagnostics", re.findall(r"Active default network: [0-9]+|network\{[0-9]+\}|\b(?:WIFI|ETHERNET|CELLULAR|INTERNET|NOT_VPN|VALIDATED|VPN|wlan[0-9]+|radio[0-9]+)\b", line)[:12])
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
    assert first - ready <= 30, "TUN response exceeded 30 seconds"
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


def download(signal):
    with subprocess.Popen(NC + ["-W", "25", ORIGIN, "34301"], stdin=subprocess.PIPE,
                          stdout=subprocess.PIPE, stderr=subprocess.DEVNULL) as proc:
        try:
            proc.stdin.write(b"GET /HandoverDownload HTTP/1.1\r\nHost: 198.18.0.1:34301\r\nConnection: close\r\n\r\n")
            proc.stdin.flush()
            prefix = proc.stdout.read(4096)
            assert prefix.startswith(b"HTTP/1.0 200") and b"\0" * 2048 in prefix
            signal.set()
            body = prefix.partition(b"\r\n\r\n")[2]
            body += proc.stdout.read(1048576 - len(body))
            return body == b"".join(bytes([chunk]) * 16384 for chunk in range(64))
        finally:
            if proc.poll() is None:
                proc.kill()


def check_direct_path(done):
    attempts = 0
    while not done.is_set() or attempts < 3:
        physical_entry_probe()
        attempts += 1
        time.sleep(.25)
    return attempts


def stale_wifi(tun, profile):
    # Disposable emulator only. Keep the Wi-Fi association but interrupt
    # outgoing IPv4 data on its interface until mobile takes over.
    assert vpn.adb("shell", "getprop", "ro.kernel.qemu").strip() == "1"
    toggle("data", False)
    wifi = wait_route(WIFI, tun)
    assert short_probe()
    rule = ["OUTPUT", "-o", "wlan0", "-p", "tcp", "-j", "DROP"]
    vpn.adb("shell", "su", "0", "iptables", "-I", *rule)
    try:
        assert not short_probe(), "Wi-Fi impairment did not interrupt test traffic"
        assert route() == wifi and tunnels() == tun, "Associated Wi-Fi was lost"
        print("Associated Wi-Fi, TCP unavailable, original TUN retained", flush=True)
        start = CLOCK()
        toggle("data", True)
        toggle("wifi", False)
        prove("Unusable Wi-Fi -> mobile", start, CELL, tun, profile)
    finally:
        vpn.adb("shell", "su", "0", "iptables", "-D", *rule)


def switch(source, target, tun, profile):
    before = wait_route(source, tun)
    assert short_probe(), "No working pre-switch tunnel"
    with concurrent.futures.ThreadPoolExecutor(2) as pool:
        signal = threading.Event()
        incoming = pool.submit(download, signal)
        assert signal.wait(8), "No pre-switch download"
        proc, payload = open_stream()
        done = threading.Event()
        try:
            baseline = physical_entry_payloads()
            guard = pool.submit(check_direct_path, done)
            start = CLOCK()
            toggle("wifi", target == WIFI)
            after = prove(f"{source} -> {target}", start, target, tun, profile)
            assert before[1] != after[1], "Android physical network ID did not change"
            survived = finish_stream(proc, payload)
            done.set()
            print("Direct path samples", guard.result(), flush=True)
            assert physical_entry_payloads() == baseline, "Direct payload arrived during handover"
            print(f"No direct probe arrived. Old streams verified: upload={survived}, "
                  f"download={incoming.result()}", flush=True)
        finally:
            done.set()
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
    toggle("wifi", False)
    wait_route(CELL)
    count = physical_entry_payloads()
    physical_entry_probe()
    time.sleep(.3)
    assert physical_entry_payloads() > count, "Direct cellular control failed"
    toggle("wifi", True)
    wait_route(WIFI)
    assert not short_probe(), "Synthetic TUN-only target was directly reachable"
    count = physical_entry_payloads()
    physical_entry_probe()
    time.sleep(.3)
    assert physical_entry_payloads() > count, "Direct listener positive control failed"
    vpn.adb("shell", "appops", "set", vpn.PKG, "ACTIVATE_VPN", "allow")
    vpn.adb("shell", shlex.join(["am", "start", "-W", "-n", vpn.ACTIVITY,
                                 "-a", "android.intent.action.VIEW", "-d", uri + "#PersonalUpgrade"]))
    vpn.ui("PersonalUpgrade")
    vpn.ui("Подключить VPN", click=True)
    vpn.ui("Подключено")
    _, profile = vpn.active()
    tun = tunnels()
    assert len(tun) == 1
    vpn.adb("shell", "input", "keyevent", "KEYCODE_HOME")
    vpn.adb("shell", "svc", "power", "stayon", "false")
    vpn.adb("shell", "input", "keyevent", "KEYCODE_SLEEP")
    try:
        deadline = CLOCK() + 10
        while CLOCK() < deadline and not screen_is_off():
            time.sleep(.25)
        assert screen_is_off(), "Android did not enter Asleep"
        switch(WIFI, CELL, tun, profile)
        assert screen_is_off(), "Android woke up during the background switch"
        print("Background and screen off confirmed", flush=True)
    finally:
        vpn.adb("shell", "input", "keyevent", "KEYCODE_WAKEUP")
        vpn.adb("shell", "wm", "dismiss-keyguard")

    # Android can defer scanning for a new AP while asleep. Exercise the
    # reverse handover in the background with the screen now awake.
    switch(CELL, WIFI, tun, profile)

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
    start = CLOCK()
    toggle("wifi", True)
    # Verify an actual fresh request before impairing this new Wi-Fi path.
    prove("Mobile -> Wi-Fi before impairment", start, WIFI, tun, profile)
    stale_wifi(tun, profile)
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
