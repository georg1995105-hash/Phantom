#!/usr/bin/env python3
"""Real same-node DNS fallback on the already installed exact signed APK.

ci_endpoint_fixture.sh and ci_protocol_peers.py must provision the selected
fixture before emulator launch. Run the emulator with -dns-server 127.0.0.1.
Only a disposable qemu device is accepted. Shell traffic remains UID 2000;
`su 0` is used only to read persisted status/timer/profile-digest fields.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shlex
import socket
import struct
import subprocess
import time
import urllib.request
import xml.etree.ElementTree as ET

from ci_ota_install import ACTIVITY, PACKAGE, Ui, adb, apk_info

PROFILE_NAME_PREFIX = "Germany-TUIC-Fallback"
ORIGIN = "198.18.0.1"


def processes():
    result = {}
    for line in adb("shell", "ps", "-A", "-o", "PID,NAME").splitlines()[1:]:
        fields = line.strip().split(maxsplit=1)
        if len(fields) == 2 and fields[0].isdigit():
            for suffix in ("vpn", "xray", "singbox"):
                if fields[1] == PACKAGE + ":" + suffix:
                    result[suffix] = int(fields[0])
    return result


def tunnels():
    return [(int(index), name) for index, name in re.findall(
        r"(?m)^(\d+):\s+(tun\d+)(?:@[^:]+)?:", adb("shell", "ip", "-o", "link", "show"))]


def persisted_state():
    # Never write preferences, ask an exported debug endpoint, or save private
    # XML into evidence. SharedPreferences may atomically replace the file
    # between reads, so retry an incomplete read rather than inventing state.
    root = None
    for _ in range(5):
        reply = subprocess.run(["adb", "shell", "su", "0", "cat",
            f"/data/user/0/{PACKAGE}/shared_prefs/phantom_preferences.xml"],
            text=True, capture_output=True, timeout=8)
        if reply.returncode == 0:
            try:
                root = ET.fromstring(reply.stdout)
                break
            except ET.ParseError:
                pass
        time.sleep(.04)
    assert root is not None, "Could not read a complete persisted VPN-state snapshot"
    values = {node.get("name"): node.text or node.get("value") for node in root}
    return {"status": values.get("vpn_status"),
            "since": int(values.get("vpn_connected_since_elapsed") or 0),
            "profile_sha256": values.get("vpn_last_profile_ref")}


def hole_packets():
    with urllib.request.urlopen("http://127.0.0.1:34301/EndpointHoleCounts", timeout=3) as response:
        result = json.loads(response.read(1024))
    assert isinstance(result["packets"], int)
    return result["packets"]


def tcp_probe():
    request = (f"GET /EndpointFallback HTTP/1.1\r\nHost: {ORIGIN}:34301\r\n"
               "Connection: close\r\n\r\n").encode("ascii")
    result = subprocess.run(["adb", "shell", "-T", "toybox", "nc", "-w", "3", "-W", "4", ORIGIN, "34301"],
                            input=request, capture_output=True, timeout=8)
    return re.match(rb"HTTP/1\.[01] 204\b", result.stdout) is not None


def udp_dns_probe():
    transaction = secrets.token_bytes(2)
    question = b"\x05entry\x07phantom\x04test\0\0\x01\0\x01"
    query = transaction + struct.pack("!5H", 0x0100, 1, 0, 0, 0) + question
    result = subprocess.run(["adb", "shell", "-T", "toybox", "nc", "-u", "-w", "3", "-W", "4", ORIGIN, "34303"],
                            input=query, capture_output=True, timeout=8)
    response = result.stdout
    if len(response) != len(query) + 16 or response[:2] != transaction:
        return False
    flags, count, answers, authorities, additional = struct.unpack("!5H", response[2:12])
    if not flags & 0x8000 or flags & 0xF or (count, answers, authorities, additional) != (1, 1, 0, 0):
        return False
    if response[12:len(query)] != question or response[len(query):len(query) + 2] != b"\xc0\x0c":
        return False
    kind, dns_class, _ttl, length = struct.unpack("!HHIH", response[len(query) + 2:len(query) + 12])
    return (kind, dns_class, length) == (1, 1, 4) and response[-4:] == socket.inet_aton("10.0.2.2")


def wait_stopped(ui):
    ui.wait("Отключено", seconds=12)
    deadline = time.monotonic() + 8
    while time.monotonic() < deadline:
        active = processes()
        if "xray" not in active and "singbox" not in active and not tunnels():
            return
        time.sleep(.15)
    raise AssertionError("STOP retained a native worker or TUN after endpoint recovery")


def run(args, ui, receipt):
    assert adb("shell", "getprop", "ro.kernel.qemu") == "1", "Only disposable emulators are allowed"
    receipt["disposable_emulator_verified"] = True
    assert adb("shell", "id", "-u") == "2000", "TUN traffic must originate from the ordinary Android shell UID"
    assert adb("shell", "su", "0", "id", "-u") == "0", "Status/timer evidence needs a rootable emulator"
    info = apk_info(args.apk, Path(os.environ["ANDROID_HOME"]) / "build-tools/35.0.0")
    if args.expected_apk_sha256 is not None:
        assert info["sha256"] == args.expected_apk_sha256, "Wrong accepted candidate APK"
    paths = adb("shell", "pm", "path", PACKAGE).splitlines()
    assert len(paths) == 1 and paths[0].startswith("package:")
    assert adb("shell", "sha256sum", paths[0].removeprefix("package:")).split()[0] == info["sha256"], (
        "Installed APK differs from the exact officially signed artifact")
    receipt["apk"] = info
    receipt["device"] = {"sdk": adb("shell", "getprop", "ro.build.version.sdk"),
                         "fingerprint": adb("shell", "getprop", "ro.build.fingerprint"),
                         "page_size": adb("shell", "getconf", "PAGE_SIZE")}
    peers = json.loads(args.peers.read_text())
    assert args.fixture in peers, "Requested endpoint fixture was not provisioned; this is not a pass/skip"
    # Both fixtures can run sequentially without a duplicate-name selector
    # accidentally choosing the first owner's already-tested IPv4 profile.
    profile_name = PROFILE_NAME_PREFIX + ("-v6" if args.fixture.endswith("-v6") else "-v4")
    raw = peers[args.fixture].split("#", 1)[0] + "#" + profile_name
    assert raw.startswith("tuic://") and raw == raw.strip() and "\n" not in raw and "\r" not in raw
    expected_profile = hashlib.sha256(raw.encode("utf-8")).hexdigest()
    receipt["server_name"] = profile_name
    for medium in ("wifi", "data"):
        adb("shell", "svc", medium, "enable")
    adb("shell", "am", "start", "-W", "-n", ACTIVITY)
    ui.tap("Главная")
    if ui.named(ui.tree(), "Отключить VPN") is not None:
        ui.tap("Отключить VPN")
    wait_stopped(ui)
    # ci_upgrade previously checks split routing for only Settings. Use the
    # normal screen to include shell UID in the subsequent TUN proof.
    ui.tap("Настройки")
    ui.tap_node(ui.scroll_to("Туннелирование"))
    ui.tap("Все приложения")
    ui.tap("Применить")
    ui.wait("Туннелирование")
    ui.tap("Главная")
    assert not tcp_probe(), "The synthetic origin was already reachable without VPN"
    assert not udp_dns_probe(), "The synthetic UDP responder was already reachable without VPN"
    receipt["direct_tcp_udp_negative_control"] = True
    adb("shell", shlex.join(["am", "start", "-W", "-n", ACTIVITY, "-a", "android.intent.action.SEND",
                            "-t", "text/plain", "--es", "android.intent.extra.TEXT", raw]))
    ui.tap("Главная")
    ui.tap_node(ui.scroll_to("Выбрать сервер " + profile_name, max_swipes=22))
    ui.tap("Главная")
    ui.wait(profile_name)
    adb("shell", "appops", "set", PACKAGE, "ACTIVATE_VPN", "allow")
    before_packets = hole_packets()
    started = time.monotonic()
    ui.tap("Подключить VPN")
    receipt["requested_start"] = True
    initial = None
    initial_deadline = time.monotonic() + 15
    while time.monotonic() < initial_deadline:
        owned, tun, state = processes(), tunnels(), persisted_state()
        if all(key in owned for key in ("vpn", "xray", "singbox")) and len(tun) == 1 and state["since"] > 0:
            assert state["status"] != "connected", "Did not observe the failing initial endpoint before recovery"
            assert state["profile_sha256"] == expected_profile, "Wrong active profile snapshot"
            initial = {**owned, "tun_index": tun[0][0], "tun_name": tun[0][1], **state}
            break
        time.sleep(.1)
    assert initial is not None, "Initial Xray/sing-box/TUN did not start within 15 seconds"
    receipt["initial"] = initial
    # Poll the actual native owners/TUN and durable status, not a selected-row
    # label. The expensive SystemUI dump waits until the transition finishes.
    workers = {initial["singbox"]}
    deadline = started + 100
    final = None
    while time.monotonic() < deadline:
        owned, tun, state = processes(), tunnels(), persisted_state()
        assert owned.get("vpn") == initial["vpn"], "Fallback restarted the VPN owner process"
        assert owned.get("xray") == initial["xray"], "Fallback restarted the live Xray worker"
        assert tun == [(initial["tun_index"], initial["tun_name"])], "Fallback replaced the live Android TUN"
        assert state["since"] == initial["since"], "Fallback reset the VPN session timer"
        assert state["profile_sha256"] == expected_profile, "Fallback changed the active profile"
        if "singbox" in owned:
            workers.add(owned["singbox"])
        assert len(workers) <= 2, "Controlled endpoint fallback repeatedly restarted sing-box"
        if state["status"] == "connected":
            assert owned.get("singbox") not in (None, initial["singbox"]), "Failing sing-box worker was not replaced"
            final = {**owned, "tun_index": tun[0][0], "tun_name": tun[0][1], **state}
            break
        time.sleep(.2)
    assert final is not None, "First blackholed address prevented automatic same-node recovery within 100 seconds"
    receipt["connected_seconds"] = time.monotonic() - started
    assert receipt["connected_seconds"] <= 100, "Automatic endpoint recovery exceeded the 100-second budget"
    receipt["final"] = final
    after_packets = hole_packets()
    assert after_packets > before_packets, "The first blackholed address received no real QUIC packets"
    receipt["blackhole_quic_packets"] = after_packets - before_packets
    ui.wait("Подключено")
    ui.wait(profile_name)
    ui.capture("connected-after-endpoint-fallback")
    assert tcp_probe(), "Recovered selected endpoint did not carry TCP through the unchanged TUN"
    assert udp_dns_probe(), "Recovered selected endpoint did not carry UDP DNS through the unchanged TUN"
    assert adb("shell", "id", "-u") == "2000"
    assert processes().get("xray") == initial["xray"] and tunnels() == [(initial["tun_index"], initial["tun_name"])]
    assert persisted_state()["since"] == initial["since"], "Data transfer reset the recovered session timer"
    receipt["shell_uid_2000_tcp_204_udp_dns_a"] = True
    ui.tap("Отключить VPN")
    wait_stopped(ui)
    receipt["requested_start"] = False
    ui.capture("stopped-after-endpoint-fallback")
    receipt["stop_released_workers_and_tun"] = True
    receipt["success"] = True


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", type=Path, default=Path("app/build/outputs/apk/release/phantom-universal-release.apk"))
    parser.add_argument("--expected-apk-sha256")
    parser.add_argument("--peers", type=Path, default=Path("app/src/androidTest/assets/peers.json"))
    parser.add_argument("--fixture", choices=("tuic-fallback-v4", "tuic-fallback-v6"), default="tuic-fallback-v4")
    parser.add_argument("--evidence", type=Path, default=Path("modern-device-diagnostics/endpoint-fallback"))
    args = parser.parse_args()
    if args.expected_apk_sha256 is not None:
        assert re.fullmatch(r"[a-f0-9]{64}", args.expected_apk_sha256)
    ui = Ui(args.evidence / args.fixture)
    receipt = {"schema": 1, "fixture": args.fixture, "success": False}
    try:
        run(args, ui, receipt)
    except BaseException as error:
        receipt["error"] = str(error)
        if receipt.get("disposable_emulator_verified"):
            try:
                ui.capture("failure")
            except Exception:
                pass
        raise
    finally:
        if receipt.get("requested_start"):
            try:
                adb("shell", "am", "start", "-W", "-n", ACTIVITY)
                ui.tap("Главная")
                ui.tap("Отключить VPN")
                wait_stopped(ui)
            except Exception as error:
                receipt["cleanup_error"] = str(error)
        receipt.pop("requested_start", None)
        (ui.evidence / "result.json").write_text(json.dumps(receipt, indent=2, ensure_ascii=False) + "\n")
        print("PHANTOM_ENDPOINT_PROOF " + json.dumps(receipt, ensure_ascii=False), flush=True)


if __name__ == "__main__":
    main()
