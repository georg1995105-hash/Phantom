#!/usr/bin/env python3
"""Narrow Android 8 / minSdk acceptance on the exact officially signed APK.

The Android Settings Always-on switch starts the app through the real system
VpnService action. No test-only component, fake TUN, or debug signing is used.
"""
import json
import re
import shlex
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from pathlib import Path
from ci_verify_installed_native import install_apk, verify_native

PACKAGE = "xyz.wraithnet.phantom"
ACTIVITY = PACKAGE + "/.MainActivity"
APK = "app/build/outputs/apk/release/phantom-universal-release.apk"
EVIDENCE = Path("modern-device-diagnostics")


def adb(*args):
    try:
        return subprocess.check_output(["adb", *args], text=True, stderr=subprocess.STDOUT, timeout=45).strip()
    except subprocess.CalledProcessError as error:
        print(error.output or "ADB failed without diagnostic output", file=sys.stderr, flush=True)
        raise


def nodes():
    adb("shell", "uiautomator", "dump", "/sdcard/phantom-legacy.xml")
    return list(ET.fromstring(adb("shell", "cat", "/sdcard/phantom-legacy.xml")).iter("node"))


def find(label, attempts=12):
    for _ in range(attempts):
        current = nodes()
        found = next((n for n in current if label in (n.get("text"), n.get("content-desc"))), None)
        if found is not None:
            return found
        time.sleep(.4)
    raise AssertionError(f"Android 8 UI did not show {label!r}: " +
                         repr([(n.get("text"), n.get("content-desc")) for n in current]))


def tap_node(node):
    left, top, right, bottom = map(int, re.findall(r"\d+", node.get("bounds", "")))
    assert right > left and bottom > top
    adb("shell", "input", "tap", str((left + right) // 2), str((top + bottom) // 2))


def tap(label):
    tap_node(find(label))


def capture(name):
    EVIDENCE.mkdir(exist_ok=True)
    nodes()
    (EVIDENCE / (name + ".png")).write_bytes(subprocess.check_output(["adb", "exec-out", "screencap", "-p"]))
    (EVIDENCE / (name + ".xml")).write_text(adb("shell", "cat", "/sdcard/phantom-legacy.xml"))


def wait_always_on(expected_package):
    # Android 8 View posts PerformClick after input dispatch. The input command
    # can finish before Settings handles it and persists the system VPN option.
    # Observe that exact setting; never repeat the tap or change it via shell.
    expected = ("null", "") if expected_package is None else (expected_package,)
    began = time.monotonic()
    deadline = began + 8
    while True:
        actual = adb("shell", "settings", "get", "secure", "always_on_vpn_app")
        if actual in expected:
            print(f"Android 8 Always-on setting confirmed after {time.monotonic() - began:.3f}s: {actual!r}", flush=True)
            return
        if time.monotonic() >= deadline:
            raise AssertionError(f"Android 8 Always-on setting did not become {expected!r}; actual={actual!r}")
        time.sleep(.1)


def worker_pid():
    reply = subprocess.run(["adb", "shell", "pidof", PACKAGE + ":xray"], text=True,
                           capture_output=True, timeout=8)
    return reply.stdout.strip() if reply.returncode == 0 else ""


def tunnels():
    # The API 26 image's `ip link show` exits 1 even though its address/route
    # commands work. Read the kernel's interface list without elevating UID;
    # verify a real table and loopback so an unreadable file cannot pass STOP.
    raw = adb("shell", "cat", "/proc/net/dev")
    assert "Inter-|" in raw and "face |" in raw, "Android 8 did not expose network interfaces"
    names = set(re.findall(r"(?m)^\s*([^:\s]+):(?:\s+\d+){16}\s*$", raw))
    assert "lo" in names, "Android 8 returned an incomplete interface table"
    return {name for name in names if re.fullmatch(r"tun\d+", name)}


def wait_stopped():
    deadline = time.monotonic() + 8
    while time.monotonic() < deadline:
        if not worker_pid() and not tunnels():
            return
        time.sleep(.15)
    raise AssertionError("Android 8 teardown retained the native Xray process or TUN")


def tun_round_trip():
    # No physical route to this origin exists. Only the isolated XHTTP server
    # rewrites the destination into its own local HTTP responder.
    request = b"GET /Android8Tun HTTP/1.1\r\nHost: 198.18.0.1:34301\r\nConnection: close\r\n\r\n"
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        response = subprocess.run(["adb", "shell", "-T", "toybox", "nc", "-w", "3", "-W", "4",
                                   "198.18.0.1", "34301"], input=request,
                                  capture_output=True, timeout=8)
        if re.match(rb"HTTP/1\.[01] 204\b", response.stdout):
            assert worker_pid(), "TUN transferred without the owned Xray worker"
            assert len(tunnels()) == 1, "The real Android 8 TUN was not present during TCP transfer"
            return
        time.sleep(.25)
    raise AssertionError("Android 8 did not transfer real TCP through TUN/Xray/XHTTP")


assert adb("shell", "getprop", "ro.build.version.sdk") == "26"
install_apk(APK, "-r", "-g")
assert verify_native(APK) == "x86_64"
adb("shell", "appops", "set", PACKAGE, "ACTIVATE_VPN", "allow")
peers = json.loads(Path("app/src/androidTest/assets/peers.json").read_text())
raw = peers["VLESS-XHTTP"] + "#Germany-XHTTP-Legacy"
adb("shell", shlex.join(["am", "start", "-W", "-n", ACTIVITY, "-a", "android.intent.action.SEND",
                        "-t", "text/plain", "--es", "android.intent.extra.TEXT", raw]))
find("Germany-XHTTP-Legacy")
tap("Подключить VPN")
find("Подключено", 25)
tun_round_trip()
capture("api26-initial-tun")
tap("Отключить VPN")
find("Отключено")
wait_stopped()

# The confirmed session profile has now been encrypted and saved. A real
# system-managed start must load it even though vpn_requested was set false.
adb("shell", "am", "start", "-W", "-a", "android.settings.VPN_SETTINGS")
find("Phantom")
current = nodes()
gear = next((n for n in current if n.get("resource-id", "").endswith("/settings_button")), None)
if gear is None:
    gear = next((n for n in current if n.get("content-desc") == "Settings" and n.get("clickable") == "true"), None)
assert gear is not None, "Android 8 did not expose Phantom VPN management gear"
tap_node(gear)
find("Always-on VPN")
assert adb("shell", "settings", "get", "secure", "always_on_vpn_app") in ("null", ""), "Disposable emulator has another Always-on VPN"
tap("Always-on VPN")
try:
    wait_always_on(PACKAGE)
    # Keep Settings in front. An Activity resume or app Start button cannot be
    # responsible for this connection: Android must launch VpnService itself.
    tun_round_trip()
    capture("api26-system-always-on-tun")
    (EVIDENCE / "api26-services.txt").write_text(adb("shell", "dumpsys", "activity", "services", PACKAGE))
    print("Android 8 actual Settings Always-on -> stored encrypted profile -> owned Xray -> TCP/TUN passed", flush=True)
finally:
    # The test never enables lockdown and always restores this system option.
    if adb("shell", "settings", "get", "secure", "always_on_vpn_app") == PACKAGE:
        tap("Always-on VPN")
    wait_always_on(None)
    capture("api26-always-on-disabled-setting")

adb("shell", "am", "start", "-W", "-n", ACTIVITY)
# Android 8 setAlwaysOnPackage(null) prepares LEGACY_VPN, which resets the
# interface and revokes the previous service. Observe that real system revoke
# before starting a fresh user-requested session; keeping the old connection
# alive after this Settings action would be the wrong platform expectation.
find("Отключено", 25)
wait_stopped()
capture("api26-always-on-revoked")
find("Germany-XHTTP-Legacy")
tap("Подключить VPN")
find("Подключено", 25)
find("Germany-XHTTP-Legacy")
tun_round_trip()
tap("Отключить VPN")
find("Отключено")
wait_stopped()
capture("api26-stopped")
print("Android 8 signed APK: cold start, native ELF, encrypted last profile, system Always-on, system revoke, fresh UI START, TUN TCP and STOP passed", flush=True)
