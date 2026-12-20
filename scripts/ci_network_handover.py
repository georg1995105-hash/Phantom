#!/usr/bin/env python3
"""Android 17 emulator, preinstalled Beta, synthetic peers only.

Measure physical network readiness separately from the first *new* VPN request.
A new connection can never substitute for either original TCP stream.
No production profiles, raw connectivity dumps or preferences are exported.
"""
import concurrent.futures
from contextlib import ExitStack, suppress
import hashlib
import http.client
import json
import os
from pathlib import Path
import re
import secrets
import shlex
import subprocess
import time
import threading
import urllib.request

if __name__ == "__main__":
    os.environ["STANDALONE_BETA"] = "true"
import private_upgrade as vpn
from ci_endpoint_proof import ORIGIN, tunnels, physical_entry_payloads, physical_entry_probe, screen_is_off

WIFI = "WIFI"
CELL = "CELLULAR"
OFFLINE = "OFFLINE"
CLOCK = time.monotonic
NC = ["adb", "shell", "-T", "toybox", "nc", "-w", "2"]


# Restrict every selected transport to the emulator's synthetic origin.
# Neither user input nor an arbitrary peers file may direct the test elsewhere.
UDP_PORTS = {"VLESS-XHTTP-H3": "34108", "hysteria2": "34203"}
PEER_PATTERNS = {
    "VLESS-XHTTP": r"vless://[a-f0-9-]+@10\.0\.2\.2:34103\?type=xhttp&security=none&path=%2Fphantom",
    "VLESS-XHTTP-H3": (r"vless://[a-f0-9-]+@10\.0\.2\.2:34108\?type=xhttp&security=tls&path=%2Fphantom"
                        r"&sni=localhost&alpn=h3&pcs=[a-f0-9]{64}"),
    "hysteria2": r"hysteria2://[a-f0-9]{32}@10\.0\.2\.2:34203\?security=tls&sni=localhost&pcs=[a-f0-9]{64}",
}


def fixture_uri(peers, transport):
    assert transport in PEER_PATTERNS, "Unsupported handover transport"
    uri = peers[transport]
    assert re.fullmatch(PEER_PATTERNS[transport], uri), "Unexpected handover fixture URI"
    return uri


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


def control(action, token):
    # The test driver and peer run on the same host. Only coordination runs
    # here; both payloads always use separate Android shell sockets.
    req = urllib.request.Request("http://127.0.0.1:34301/Handover" + action,
                                 headers={"X-Handover": token},
                                 method="GET" if action == "Ready" else "POST")
    with urllib.request.urlopen(req, timeout=3) as reply:
        if action == "Ready" and reply.status == 202:
            return False
        assert reply.status == 204, "Handover peer control failed"
        return True


def check_response(code, response, expected):
    head, separator, body = response.partition(b"\r\n\r\n")
    assert code == 0, f"nc exited with {code}"
    assert separator and re.match(rb"HTTP/1\.[01] 200\b", head), "Missing successful HTTP response"
    assert len(body) == len(expected), f"Truncated or extra data: {len(body)} of {len(expected)} bytes"
    assert body == expected, "Content mismatch on original TCP stream"
    return True


def download(proc, token, started):
    proc.stdin.write((f"GET /HandoverDownload HTTP/1.1\r\nHost: {ORIGIN}:34301\r\n"
                      f"X-Handover: {token}\r\nConnection: close\r\n\r\n").encode())
    proc.stdin.flush()
    prefix = proc.stdout.read(4096)
    assert prefix.startswith(b"HTTP/1.0 200") and b"\0" * 2048 in prefix, "Missing download prefix"
    started.set()
    response = prefix + proc.stdout.read()
    return check_response(proc.wait(), response, b"".join(bytes([chunk]) * 16384 for chunk in range(64)))


def upload(proc, token, released, pace=.15):
    data = secrets.token_bytes(1048576)
    proc.stdin.write((f"POST /HandoverUpload HTTP/1.1\r\nHost: {ORIGIN}:34301\r\n"
                      f"X-Handover: {token}\r\nContent-Length: {len(data)}\r\n"
                      "Connection: close\r\n\r\n").encode())
    # Keep sending while Android is changing networks. Reserve the tail until
    # the old path is gone, even if association takes longer than usual.
    for offset in range(0, len(data), 16384):
        if offset == 48 * 16384:
            assert released.wait(55), "No observed physical network change"
        proc.stdin.write(data[offset:offset+16384])
        proc.stdin.flush()
        released.wait(pace)
    response, _ = proc.communicate(timeout=20)
    return check_response(proc.returncode, response, hashlib.sha256(data).digest())


def stream_failures(streams):
    # Collect both results, including exceptions, to diagnose asymmetric loss.
    _, pending = concurrent.futures.wait(streams.values(), timeout=20)
    failures = []
    for name, result in streams.items():
        if result in pending:
            failures.append(name + ": timeout on original stream")
        elif result.exception() is not None:
            failures.append(f"{name}: {result.exception()!r}")
        elif result.result() is not True:
            failures.append(name + ": original stream not verified")
        else:
            print(f"Original TCP {name} verified (1 MiB)", flush=True)
    return failures


def wait_for_change(before, target, tun):
    after = wait_route(target, tun)
    assert before[1] != after[1], "Android physical network ID did not change"
    # Android can retain cellular sockets even after switching the default to
    # Wi-Fi. Force loss of the old path before releasing either tail.
    if target == WIFI:
        toggle("data", False)
    deadline = CLOCK() + 15
    while CLOCK() < deadline:
        dump = vpn.adb("shell", "dumpsys", "connectivity")
        if not any(line.lstrip().startswith("NetworkAgentInfo{") and
                   "network{" + str(before[1]) + "}" in line for line in dump.splitlines()):
            assert route() == after and tunnels() == tun
            return after
        time.sleep(.2)
    raise AssertionError("Previous physical network is still available")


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


def check_direct_path(done):
    attempts = 0
    while not done.is_set() or attempts < 3:
        physical_entry_probe()
        attempts += 1
        time.sleep(.25)
    return attempts


def stale_wifi(tun, profile, transport):
    # Disposable emulator only. Keep the Wi-Fi association but interrupt
    # outgoing IPv4 data on its interface until mobile takes over.
    assert vpn.adb("shell", "getprop", "ro.kernel.qemu").strip() == "1"
    toggle("data", False)
    wifi = wait_route(WIFI, tun)
    assert short_probe()
    rule = ["OUTPUT", "-o", "wlan0"]
    if transport in UDP_PORTS:
        rule += ["-p", "udp", "-d", "10.0.2.2", "--dport", UDP_PORTS[transport]]
    else:
        assert transport == "VLESS-XHTTP"
        rule += ["-p", "tcp"]
    rule += ["-j", "DROP"]
    vpn.adb("shell", "su", "0", "iptables", "-I", *rule)
    try:
        assert not short_probe(), "Wi-Fi impairment did not interrupt test traffic"
        assert route() == wifi and tunnels() == tun, "Associated Wi-Fi was lost"
        print("Associated Wi-Fi, peer unavailable, original TUN retained", flush=True)
        start = CLOCK()
        toggle("data", True)
        toggle("wifi", False)
        prove("Unusable Wi-Fi -> mobile", start, CELL, tun, profile)
    finally:
        vpn.adb("shell", "su", "0", "iptables", "-D", *rule)


def open_socket(cleanup):
    proc = subprocess.Popen(NC + ["-W", "65", ORIGIN, "34301"], stdin=subprocess.PIPE,
                            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
    cleanup.callback(close_socket, proc)
    return proc


def close_socket(proc):
    proc.kill()
    proc.wait()
    proc.stdout.close()
    with suppress(BrokenPipeError):
        proc.stdin.close()


def upload_only(tun, profile, since):
    # Foreground sampling is 1.5 s. Keep an unacknowledged application-level
    # POST active past the 12 s stall threshold and 15 s reconciliation delay.
    # No GET, download or fresh traffic check is allowed during this window.
    before = wait_route(WIFI, tun)
    token = secrets.token_hex(16)
    control("Start", token)
    released = threading.Event()

    def unchanged():
        state, present = vpn.snapshot()
        assert present and tunnels() == tun and route() == before, "Unexpected route or TUN change"
        assert state.get("vpn_last_profile_ref") == profile
        assert int(state.get("vpn_connected_since_elapsed") or 0) == since, "VPN restarted during upload"

    try:
        control("Block", token)
        # Negative control on runner loopback only. No TLS data or credentials.
        gate = http.client.HTTPConnection("127.0.0.1", 34301, timeout=3)
        try:
            gate.request("CONNECT", "www.gstatic.com:443")
            assert gate.getresponse().status == 503, "Fixture HTTPS block is not active"
        finally:
            gate.close()
        with ExitStack() as cleanup:
            proc = open_socket(cleanup)
            pool = cleanup.enter_context(concurrent.futures.ThreadPoolExecutor(1))
            cleanup.callback(proc.kill)
            cleanup.callback(released.set)
            result = pool.submit(upload, proc, token, released, 1.0)
            deadline = CLOCK() + 10
            while not control("Ready", token):
                assert CLOCK() < deadline, "Missing upload-only prefix"
                time.sleep(.2)
            deadline = CLOCK() + 40
            while CLOCK() < deadline:
                unchanged()
                assert not result.done(), "Upload ended before the server could respond"
                time.sleep(1)
            control("Release", token)
            released.set()
            require_continuity(stream_failures({"upload-only": result}))
            unchanged()
    finally:
        control("Restore", token)
    assert vpn.active() == (since, profile), "VPN restarted after upload"
    print("Upload-only: 1 MiB verified, HTTPS probes blocked for 40 s, original session kept", flush=True)


def switch(source, target, tun, profile):
    label = f"{source} -> {target}"
    before = wait_route(source, tun)
    assert short_probe(), "No working pre-switch tunnel"
    since = vpn.snapshot()[0].get("vpn_connected_since_elapsed")
    assert int(since or 0) > 0
    token = secrets.token_hex(16)
    control("Start", token)
    started, released, done = threading.Event(), threading.Event(), threading.Event()
    with ExitStack() as cleanup:
        incoming, outgoing = open_socket(cleanup), open_socket(cleanup)
        pool = cleanup.enter_context(concurrent.futures.ThreadPoolExecutor(3))
        # Unblock reads/writes before joining threads. Close descriptors only
        # after they stop, even on an assertion failure or a stalled stream.
        cleanup.callback(incoming.kill)
        cleanup.callback(outgoing.kill)
        streams = {"download": pool.submit(download, incoming, token, started),
                   "upload": pool.submit(upload, outgoing, token, released)}
        try:
            assert started.wait(8), "No pre-switch download"
            deadline = CLOCK() + 8
            while not control("Ready", token):
                assert CLOCK() < deadline, "Peer did not receive the upload prefix"
                time.sleep(.1)
            assert all(not result.done() for result in streams.values()), "Pre-switch stream ended early"
            baseline = physical_entry_payloads()
            guard = pool.submit(check_direct_path, done)
            assert route() == before and tunnels() == tun, "Source network changed before test"
            start = CLOCK()
            toggle("wifi", target == WIFI)
            after = wait_for_change(before, target, tun)
            control("Release", token)
            released.set()
            # Run fresh probes independently of the original sockets. A fresh
            # 204 and bidirectional transfer cannot make a broken flow pass.
            recovered = prove(label, start, target, tun, profile)
            assert recovered == after and route() == after
            failures = stream_failures(streams)
            done.set()
            print("Direct path samples", guard.result(), flush=True)
            assert physical_entry_payloads() == baseline, "Direct payload arrived during handover"
            if vpn.snapshot()[0].get("vpn_connected_since_elapsed") != since:
                failures.append("VPN session timer reset")
            assert route() == after and tunnels() == tun, "Destination changed during proof"
            print(label, failures or "both original streams verified", flush=True)
            return [label + ": " + error for error in failures]
        finally:
            released.set()
            done.set()
            if target == WIFI:
                toggle("data", True)


def require_continuity(failures):
    if failures:
        raise AssertionError("Handover failed: " + " | ".join(failures))


def main():
    assert __debug__ and vpn.PKG == "xyz.wraithnet.phantom.beta"
    assert vpn.adb("shell", "getprop", "ro.kernel.qemu").strip() == "1"
    assert vpn.adb("shell", "getprop", "ro.build.version.sdk").strip() == "37"
    assert vpn.adb("shell", "id", "-u").strip() == "2000"
    assert not tunnels()
    peers = Path("peers.json")
    if not peers.exists():
        peers = Path("app/src/androidTest/assets/peers.json")
    transport = os.environ.get("HANDOVER_TRANSPORT", "VLESS-XHTTP")
    uri = fixture_uri(json.loads(peers.read_text()), transport)
    print("Disposable phone37 Beta", vpn.installed(), transport, flush=True)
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
    since, profile = vpn.active()
    tun = tunnels()
    assert len(tun) == 1
    upload_only(tun, profile, since)
    vpn.adb("shell", "input", "keyevent", "KEYCODE_HOME")
    vpn.adb("shell", "svc", "power", "stayon", "false")
    vpn.adb("shell", "input", "keyevent", "KEYCODE_SLEEP")
    try:
        deadline = CLOCK() + 10
        while CLOCK() < deadline and not screen_is_off():
            time.sleep(.25)
        assert screen_is_off(), "Android did not enter Asleep"
        failures = switch(WIFI, CELL, tun, profile)
        assert screen_is_off(), "Android woke up during the background switch"
        print("Background and screen off confirmed", flush=True)
    finally:
        vpn.adb("shell", "input", "keyevent", "KEYCODE_WAKEUP")
        vpn.adb("shell", "wm", "dismiss-keyguard")

    # Android can defer scanning for a new AP while asleep. Exercise the
    # reverse handover in the background with the screen now awake.
    failures.extend(switch(CELL, WIFI, tun, profile))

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
    stale_wifi(tun, profile, transport)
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
    require_continuity(failures)
    print(f"HANDOVER PASS: {transport} emulator only, same observed TUN, both original TCP transfers, "
          "fresh traffic and manual stop. Does not prove physical carrier timing or Android lockdown.",
          flush=True)


if __name__ == "__main__":
    if not __debug__:
        raise RuntimeError("Checks must not be disabled")
    main()
