#!/usr/bin/env python3
"""Exact signed APK: real Android Always-on/lockdown, death, LAN and per-app.

Reserved for the disposable rooted API35 emulator. System VPN controls and app
preferences are changed only through their normal UI. Root reads metadata,
signals the authenticated owned VPN process. A disposable INTERNET-permission
app runs its own instrumentation for included-UID positive controls. No traffic
probe runs as root or the VPN UID.
"""
import argparse
import hashlib
import ipaddress
import json
import os
from pathlib import Path
import re
import secrets
import shlex
import socket
import struct
import subprocess
import threading
import tempfile
import zipfile
import time
import urllib.request
import xml.etree.ElementTree as ET

from ci_ota_install import ACTIVITY, PACKAGE, Ui, adb, apk_info
from ci_endpoint_proof import processes, tunnels, persisted_state
from ci_upgrade_support import wait_for_verified_main_exit

SHELL_PACKAGE = "com.android.shell"
SETTINGS = {"com.android.settings"}
PROFILE_NAME = "Germany-Lockdown-Proof"



PROBE_PACKAGE = "xyz.wraithnet.lockdownprobe"


def install_app_probe():
    """Build a disposable, self-instrumenting INTERNET app; no su UID impersonation."""
    sdk = Path(os.environ["ANDROID_HOME"])
    tools = sdk / "build-tools/35.0.0"
    jar = sdk / "platforms/android-35/android.jar"
    if not jar.is_file():
        subprocess.run([str(sdk / "cmdline-tools/latest/bin/sdkmanager"),
                        "--install", "platforms;android-35"], check=True, timeout=180)
    assert jar.is_file()
    with tempfile.TemporaryDirectory(prefix="lockdown-probe-") as directory:
        root = Path(directory)
        manifest = root / "AndroidManifest.xml"
        manifest.write_text("""<manifest xmlns:android="http://schemas.android.com/apk/res/android"
 package="xyz.wraithnet.lockdownprobe" android:versionCode="1" android:versionName="1">
 <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="35"/>
 <uses-permission android:name="android.permission.INTERNET"/>
 <application android:label="Lockdown probe" android:debuggable="true" android:hasCode="true"/>
 <instrumentation android:name=".Probe" android:targetPackage="xyz.wraithnet.lockdownprobe"/>
</manifest>""")
        source = root / "Probe.java"
        source.write_text(r"""package xyz.wraithnet.lockdownprobe;
import android.app.Instrumentation;
import android.app.Activity;
import android.os.Bundle;
import android.os.Process;
import java.net.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

public final class Probe extends Instrumentation {
    private Bundle args;
    @Override public void onCreate(Bundle b) { args=b; start(); }
    @Override public void onStart() {
        Bundle result=new Bundle();
        int uid=Process.myUid();
        result.putString("probe_uid", Integer.toString(uid));
        boolean tcp=false, udp=false;
        try {
            if (uid != Integer.parseInt(args.getString("expected_uid"))
                || !getTargetContext().getPackageName().equals("xyz.wraithnet.lockdownprobe")
                || getTargetContext().checkSelfPermission("android.permission.INTERNET") != 0)
                throw new IllegalStateException("wrong app identity or permission");
            result.putString("identity", "verified");
            try (Socket s=new Socket()) {
                s.connect(new InetSocketAddress("198.18.0.1",34301),3000);
                s.setSoTimeout(3000);
                s.getOutputStream().write(("GET /LockdownProof HTTP/1.1\r\nHost: 198.18.0.1:34301\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                String line=new BufferedReader(new InputStreamReader(s.getInputStream(),StandardCharsets.US_ASCII)).readLine();
                tcp=line != null && line.matches("HTTP/1\\.[01] 204(?: .*)?");
            } catch (Exception e) {result.putString("tcp_error",e.toString());}
            byte[] query=hex("a52b0100000100000000000005656e747279077068616e746f6d04746573740000010001");
            byte[] expected=hex("a52b8180000100010000000005656e747279077068616e746f6d04746573740000010001c00c000100010000001e00040a000202");
            try (DatagramSocket s=new DatagramSocket()) {
                s.setSoTimeout(3000);
                InetAddress host=InetAddress.getByName("198.18.0.1");
                s.connect(host,34303);
                s.send(new DatagramPacket(query,query.length));
                byte[] buf=new byte[512];
                DatagramPacket p=new DatagramPacket(buf,buf.length);
                s.receive(p);
                udp=Arrays.equals(Arrays.copyOf(buf,p.getLength()),expected);
            } catch (Exception e) {result.putString("udp_error",e.toString());}
        } catch (Exception e) {result.putString("identity_error",e.toString());}
        result.putString("tcp_204",Boolean.toString(tcp));
        result.putString("udp_dns",Boolean.toString(udp));
        finish(Activity.RESULT_OK,result);
    }
    private static byte[] hex(String s) {
        byte[] b=new byte[s.length()/2];
        for(int i=0;i<b.length;i++) b[i]=(byte)Integer.parseInt(s.substring(i*2,i*2+2),16);
        return b;
    }
}""")
        classes = root / "classes"
        classes.mkdir()
        def execute(*args):
            subprocess.run([str(a) for a in args], check=True, timeout=90)
        execute("javac", "-source", "8", "-target", "8", "-classpath", jar,
                "-d", classes, source)
        execute(tools / "d8", "--min-api", "26", "--lib", jar, "--output", root,
                classes / "xyz/wraithnet/lockdownprobe/Probe.class")
        unsigned, aligned, signed = (root / name for name in ("unsigned.apk", "aligned.apk", "probe.apk"))
        execute(tools / "aapt", "package", "-f", "-M", manifest, "-I", jar, "-F", unsigned)
        with zipfile.ZipFile(unsigned, "a", compression=zipfile.ZIP_DEFLATED) as archive:
            archive.write(root / "classes.dex", "classes.dex")
        execute(tools / "zipalign", "-f", "4", unsigned, aligned)
        key = root / "fixture.jks"
        execute("keytool", "-genkeypair", "-noprompt", "-keystore", key,
                "-storepass", "fixture-only", "-keypass", "fixture-only",
                "-alias", "fixture", "-keyalg", "RSA", "-keysize", "2048",
                "-validity", "1", "-dname", "CN=Disposable Lockdown Probe")
        execute(tools / "apksigner", "sign", "--ks", key, "--ks-key-alias", "fixture",
                "--ks-pass", "pass:fixture-only", "--key-pass", "pass:fixture-only",
                "--out", signed, aligned)
        execute(tools / "apksigner", "verify", signed)
        assert "Success" in adb("install", "--no-incremental", str(signed), timeout=90)
    rows = adb("shell", "pm", "list", "packages", "--user", "0", "-U", PROBE_PACKAGE)
    found = re.findall(r"(?m)^package:" + re.escape(PROBE_PACKAGE) + r" uid:(\d+)$", rows)
    assert len(found) == 1 and 10000 <= int(found[0]) < 99999
    return int(found[0])


def app_tunnel_pair(uid, ui, label):
    output = adb("shell", "am", "instrument", "-w", "-e", "expected_uid", str(uid),
                 PROBE_PACKAGE + "/.Probe", timeout=30)
    (ui.evidence / (label + "-app-probe.txt")).write_text(output)
    fields = dict(re.findall(r"(?m)^INSTRUMENTATION_RESULT: (\w+)=(.*)$", output))
    assert "INSTRUMENTATION_CODE: -1" in output and fields.get("identity") == "verified"
    assert fields.get("probe_uid") == str(uid)
    assert all(fields.get(key) in ("true", "false") for key in ("tcp_204", "udp_dns"))
    result = {"uid": uid, "tcp_204": fields["tcp_204"] == "true",
              "udp_dns": fields["udp_dns"] == "true"}
    assert result["tcp_204"] and result["udp_dns"], "Ordinary INTERNET app traffic failed: " + repr(fields)
    return result


def settings_state():
    return {key: adb("shell", "settings", "get", "secure", key, timeout=8)
            for key in ("always_on_vpn_app", "always_on_vpn_lockdown",
                        "always_on_vpn_lockdown_whitelist")}


def wait_setting(key, expected):
    deadline = time.monotonic() + 8
    while True:
        actual = adb("shell", "settings", "get", "secure", key, timeout=8)
        if actual in expected:
            return actual
        assert time.monotonic() < deadline, f"System {key} did not become {expected}; got {actual!r}"
        time.sleep(.1)


def prefs():
    raw = adb("shell", "su", "0", "cat",
              f"/data/user/0/{PACKAGE}/shared_prefs/phantom_preferences.xml", timeout=8)
    root = ET.fromstring(raw)
    keys = {"allow_lan", "app_route_mode", "app_route_packages"}
    return {item.get("name"): sorted(child.text or "" for child in item)
            if item.tag == "set" else item.text or item.get("value")
            for item in root if item.get("name") in keys}


def wait_pref(key, expected):
    deadline = time.monotonic() + 10
    while True:
        if prefs().get(key) == expected:
            return
        assert time.monotonic() < deadline, f"App did not save {key}={expected!r}"
        time.sleep(.1)


def system_management(ui, through_app=False):
    if through_app:
        ui.tap("Настройки")
        if ui.named(ui.tree(), "DNS") is None:
            ui.tap_node(ui.scroll_to("Подключение"))
        ui.tap_node(ui.scroll_to("Kill Switch"))
    else:
        adb("shell", "am", "start", "-W", "-a", "android.settings.VPN_SETTINGS")
    deadline = time.monotonic() + 12
    while True:
        tree = ui.tree()
        if ui.named(tree, "Always-on VPN", SETTINGS) is not None:
            return
        gears = [node for node in tree.iter("node") if node.get("package") in SETTINGS and
                 (node.get("resource-id", "").endswith("/settings_button") or
                  (node.get("content-desc") == "Settings" and node.get("clickable") == "true"))]
        assert len(gears) <= 1, "Fresh emulator has more than one VPN management gear"
        if gears:
            ui.tap_node(gears[0])
            break
        assert time.monotonic() < deadline, "Fresh emulator did not expose the Phantom VPN management gear"
        time.sleep(.15)
    ui.wait("Always-on VPN", packages=SETTINGS)


def enable_lockdown(ui):
    ui.tap_node(ui.wait("Always-on VPN", packages=SETTINGS))
    wait_setting("always_on_vpn_app", {PACKAGE})
    ui.tap_node(ui.wait("Block connections without VPN", packages=SETTINGS))
    deadline = time.monotonic() + 10
    confirmed = False
    while settings_state()["always_on_vpn_lockdown"] != "1":
        assert time.monotonic() < deadline, "Android did not enable real VPN lockdown"
        tree = ui.tree()
        positives = [node for node in tree.iter("node")
                     if node.get("package") in SETTINGS and
                     node.get("resource-id") == "android:id/button1" and
                     node.get("text", "").casefold() in {"turn on", "ok"}]
        if positives:
            assert not confirmed and len(positives) == 1, "Unexpected repeated lockdown confirmation"
            assert any("VPN" in node.get("text", "") for node in tree.iter("node")), (
                "The system confirmation is not a VPN dialog")
            ui.capture("system-lockdown-confirmation", tree)
            ui.tap_node(positives[0])
            confirmed = True
        time.sleep(.1)
    ui.capture("system-lockdown-enabled")


def assert_lockdown(ui, label):
    state = settings_state()
    assert state["always_on_vpn_app"] == PACKAGE and state["always_on_vpn_lockdown"] == "1"
    assert state["always_on_vpn_lockdown_whitelist"] in ("", "null"), "Unexpected lockdown bypass allowlist"
    dump = adb("shell", "dumpsys", "vpn_management", timeout=12)
    (ui.evidence / (label + "-vpn-management.txt")).write_text(dump)
    assert re.search(r"Active package name:\s*" + re.escape(PACKAGE) + r"\b", dump), (
        "VPN manager did not identify Phantom as the actual active package")
    # AOSP dumps this bounded event log newest-first. This is independent of
    # Settings' stored values; payload assertions below verify enforcement.
    changes = re.findall(r"\[LockdownAlwaysOn\] Mode changed: lockdown=(true|false) alwaysOn=(true|false)", dump)
    assert changes and changes[0] == ("true", "true"), "VPN manager's latest policy is not Always-on+lockdown"
    return state


def peer_counts():
    def get(path):
        with urllib.request.urlopen("http://127.0.0.1:34301/" + path, timeout=3) as response:
            values = json.loads(response.read(1024))
        assert isinstance(values, list) and len(values) == 2 and all(type(n) is int for n in values)
        return values
    return {"tcp_payloads": get("TcpEntryCounts")[1], "udp_datagrams": get("BridgeAuthCounts")[1]}


def host_peer_control():
    before = peer_counts()
    with socket.create_connection(("127.0.0.1", 34304), timeout=3) as client:
        client.sendall(b"host-lockdown-listener-control")
    packet = secrets.token_bytes(24)
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as client:
        client.settimeout(3)
        client.sendto(packet, ("127.0.0.1", 34305))
        assert client.recv(1024) == packet, "The independent runner UDP positive control failed"
    deadline = time.monotonic() + 3
    while True:
        after = peer_counts()
        if after["tcp_payloads"] == before["tcp_payloads"] + 1:
            break
        assert time.monotonic() < deadline, "The independent runner TCP positive control failed"
        time.sleep(.02)
    assert after["udp_datagrams"] == before["udp_datagrams"] + 1


def nc(protocol, host, port, payload, uid=2000, launched=None):
    assert uid == 2000 or 10000 <= uid < 99999, "Network probes cannot use root or a privileged system UID"
    args = ["toybox", "nc", *(["-u"] if protocol == "udp" else []),
            "-w", "2", "-W", "2", "-q", "2", host, str(port)]
    marker = "PHANTOM_LOCKDOWN_PROBE_" + secrets.token_hex(8)
    script = (f'test "$(id -u)" = {uid} || exit 97; ' + shlex.join(args) +
              '; probe_rc=$?; printf "\\n' + marker + ':%s\\n" "$probe_rc" >&2; exit 0')
    remote = ["sh", "-c", script] if uid == 2000 else ["su", str(uid), "sh", "-c", script]
    began = time.monotonic()
    with subprocess.Popen(["adb", "shell", "-T", shlex.join(remote)],
                          stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE) as process:
        if launched is not None:
            launched.set()
        try:
            output, error = process.communicate(payload, timeout=8)
        except subprocess.TimeoutExpired:
            process.kill()
            process.communicate()
            raise
        assert process.returncode == 0, "ADB/UID verification failed during traffic probe"
    matches = re.findall(re.escape(marker.encode()) + rb":(\d+)", error)
    assert len(matches) == 1 and int(matches[0]) in (0, 1), (
        "A missing/invalid remote completion cannot count as blocked traffic")
    return output, {"uid": uid, "protocol": protocol, "start": began,
                    "end": time.monotonic(), "remote_rc": int(matches[0])}


def physical_pair(launched=None):
    tcp, tcp_record = nc("tcp", "10.0.2.2", 34304, b"phantom-lockdown-physical-probe", launched=launched)
    packet = secrets.token_bytes(24)
    udp, udp_record = nc("udp", "10.0.2.2", 34305, packet)
    assert not tcp, "The TCP payload counter listener unexpectedly returned data"
    return udp == packet, [tcp_record, udp_record]


def tunnel_pair(uid=2000):
    request = b"GET /LockdownProof HTTP/1.1\r\nHost: 198.18.0.1:34301\r\nConnection: close\r\n\r\n"
    tcp, _ = nc("tcp", "198.18.0.1", 34301, request, uid)
    query = secrets.token_bytes(2) + struct.pack("!5H", 0x0100, 1, 0, 0, 0)
    query += b"\x05entry\x07phantom\x04test\0\0\x01\0\x01"
    udp, _ = nc("udp", "198.18.0.1", 34303, query, uid)
    expected = query[:2] + b"\x81\x80" + struct.pack("!4H", 1, 1, 0, 0) + query[12:]
    expected += bytes.fromhex("c00c000100010000001e0004") + socket.inet_aton("10.0.2.2")
    return {"tcp_204": re.match(rb"HTTP/1\.[01] 204\b", tcp) is not None, "udp_dns": udp == expected}


def blocked_pair(ui, label):
    host_peer_control()
    before = peer_counts()
    echoed, probes = physical_pair()
    after = peer_counts()
    assert not echoed and after == before, "Lockdown leaked physical TCP/UDP application payload"
    host_peer_control()
    assert_lockdown(ui, label)
    return {"before": before, "after": after, "probes": probes, "host_controls": True}


def connected(expected_profile, new_owner=None, previous_tun=None):
    deadline = time.monotonic() + 45
    while True:
        owned, tun, state = processes(), tunnels(), persisted_state()
        if (all(name in owned for name in ("vpn", "xray", "singbox")) and len(tun) == 1 and
                state["status"] == "connected" and owned["vpn"] != new_owner and tun != previous_tun):
            assert state["profile_sha256"] == expected_profile, "Recovery changed the selected VPN profile"
            return {**owned, "tun": tun, **state}
        assert time.monotonic() < deadline, "The actual VPN owner/TUN did not connect within 45 seconds"
        time.sleep(.15)


def lan_routes(ui, allow_lan, label):
    active = tunnels()
    assert len(active) == 1
    tun = active[0][1]
    result = {}
    for family, public, local in ((4, "198.18.0.1", "10.0.2.2"),
                                  (6, "2606:4700:4700::1111", "fd12::53")):
        raw = adb("shell", "su", "0", "ip", f"-{family}", "route", "show", "table", "all", timeout=8)
        (ui.evidence / f"{label}-routes-v{family}.txt").write_text(raw)
        routes = []
        for line in raw.splitlines():
            fields = line.split()
            if "dev" not in fields or fields.index("dev") + 1 >= len(fields) or fields[fields.index("dev") + 1] != tun:
                continue
            try:
                routes.append(ipaddress.ip_network(("0.0.0.0/0" if family == 4 else "::/0")
                                                    if fields[0] == "default" else fields[0], strict=False))
            except ValueError:
                continue
        covered = lambda address: any(ipaddress.ip_address(address) in route for route in routes)
        assert routes and covered(public), "VPN lost its real public destination route"
        assert covered(local) != allow_lan, "Actual LAN routes contradict the effective lockdown policy"
        result[str(family)] = {"route_count": len(routes), "lan_captured": covered(local)}
    assert prefs().get("allow_lan") == "true", "The test must preserve the user's enabled LAN preference"
    return result


def uid_routes(ui, uid, included, label):
    raw = adb("shell", "su", "0", "ip", "-4", "rule", "show", timeout=8)
    (ui.evidence / (label + "-uid-rules.txt")).write_text(raw)
    tables = set(re.findall(r"oif tun\d+[^\n]*?lookup (\S+)", raw))
    ranges = [tuple(map(int, match.groups())) for line in raw.splitlines()
              if any(line.rstrip().endswith("lookup " + table) for table in tables)
              for match in [re.search(r"uidrange (\d+)-(\d+)", line)] if match]
    assert tables and ranges, "The kernel did not expose actual VPN UID routing policy"
    assert any(low <= uid <= high for low, high in ranges) == included, "Wrong actual VPN target UID policy"
    return {"uid": uid, "included": included, "ranges": ranges}


def all_apps(ui):
    adb("shell", "am", "start", "-W", "-n", ACTIVITY)
    ui.tap("Настройки")
    ui.tap_node(ui.scroll_to("Туннелирование"))
    ui.tap("Все приложения")
    ui.tap("Применить")
    ui.wait("Туннелирование")
    wait_pref("app_route_mode", "all")
    ui.tap("Главная")


def excluded_shell(ui):
    ui.tap("Настройки")
    ui.tap_node(ui.scroll_to("Туннелирование"))
    ui.tap("Выбранные — без VPN")
    ui.tap("Показывать системные приложения")
    ui.tap("Поиск приложений")
    adb("shell", "input", "text", SHELL_PACKAGE)
    adb("shell", "input", "keyevent", "KEYCODE_BACK")
    ui.tap_node(ui.scroll_to(SHELL_PACKAGE + " · Система"))
    ui.tap("Применить")
    ui.wait("Туннелирование")
    wait_pref("app_route_mode", "exclude")
    wait_pref("app_route_packages", [SHELL_PACKAGE])
    ui.tap("Главная")


def kill_and_recover(ui, profile, app_uid):
    anchor = connected(profile)
    pid = anchor["vpn"]
    assert adb("shell", "su", "0", "cat", f"/proc/{pid}/cmdline", timeout=8).rstrip("\0") == PACKAGE + ":vpn"
    status = adb("shell", "su", "0", "cat", f"/proc/{pid}/status", timeout=8)
    assert re.search(r"(?m)^Uid:\s+" + str(app_uid) + r"\s+", status), "VPN PID is not owned by the installed app"
    stat = adb("shell", "su", "0", "cat", f"/proc/{pid}/stat", timeout=8)
    started = int(stat.rpartition(") ")[2].split()[19])
    host_peer_control()
    before = peer_counts()
    stop, first, inflight = threading.Event(), threading.Event(), threading.Event()
    attempts, errors = [], []

    def observe():
        try:
            while not stop.is_set():
                echoed, pair = physical_pair(inflight if first.is_set() else None)
                assert not echoed, "Physical UDP payload escaped during VPN process death/recovery"
                attempts.extend(pair)
                first.set()
        except Exception as error:
            errors.append(repr(error))
            first.set()

    observer = threading.Thread(target=observe, daemon=True)
    observer.start()
    try:
        assert first.wait(12) and not errors, "Independent traffic probes did not start"
        assert inflight.wait(8) and not errors, "No independently launched probe overlaps the process kill"
        killed_at = time.monotonic()
        adb("shell", "su", "0", "kill", "-9", str(pid), timeout=8)
        wait_for_verified_main_exit(pid, started)
        # Keep Android Settings in front. No Activity resume, START intent,
        # foreground-service command, or user Connect action may cause recovery.
        recovered = connected(profile, new_owner=pid)
        recovery_seconds = time.monotonic() - killed_at
        data = tunnel_pair()
        assert all(data.values()), "The new system-restarted VPN did not carry TCP and UDP"
    finally:
        stop.set()
        observer.join(timeout=12)
    assert not observer.is_alive() and not errors, "A traffic observer failed: " + repr(errors)
    after = peer_counts()
    assert after == before and any(p["start"] <= killed_at <= p["end"] for p in attempts), (
        "Physical payload escaped or no independent probe overlapped the killed process")
    assert any(p["start"] > killed_at for p in attempts), "No probe ran after process death"
    host_peer_control()
    return {"kind": "unexpected_SIGKILL", "old": anchor, "new": recovered,
            "recovery_seconds": recovery_seconds, "traffic": data,
            "physical_before": before, "physical_after": after, "probes": attempts}


def run(args, ui, receipt):
    assert adb("shell", "getprop", "ro.kernel.qemu") == "1", "Only disposable qemu emulators are allowed"
    assert adb("shell", "getprop", "ro.build.version.sdk") == "35", "This is the focused API35 gate"
    assert adb("shell", "id", "-u") == "2000" and adb("shell", "su", "0", "id", "-u") == "0"
    receipt["disposable_emulator_verified"] = True
    info = apk_info(args.apk, Path(os.environ["ANDROID_HOME"]) / "build-tools/35.0.0")
    assert info["sha256"] == args.expected_apk_sha256
    paths = adb("shell", "pm", "path", PACKAGE).splitlines()
    assert len(paths) == 1 and paths[0].startswith("package:")
    installed_path = paths[0].removeprefix("package:")
    assert adb("shell", "sha256sum", installed_path).split()[0] == info["sha256"]
    package_rows = adb("shell", "pm", "list", "packages", "--user", "0", "-U", PACKAGE)
    found = re.findall(r"(?m)^package:" + re.escape(PACKAGE) + r" uid:(\d+)$", package_rows)
    assert len(found) == 1 and 10000 <= int(found[0]) < 99999
    app_uid = int(found[0])
    assert adb("shell", "su", "0", "stat", "-c", "%u", "/data/user/0/" + PACKAGE) == str(app_uid)
    receipt["apk"] = info
    receipt["probe_uid"] = 2000
    other_uid = install_app_probe()
    assert other_uid != app_uid
    receipt["initial_system"] = settings_state()
    assert receipt["initial_system"]["always_on_vpn_app"] in ("null", "")
    assert receipt["initial_system"]["always_on_vpn_lockdown"] in ("null", "", "0")
    assert not processes() and not tunnels(), "The fresh proof emulator already owns a VPN session"
    all_apps(ui)
    assert prefs().get("allow_lan", "false") == "false", "LAN must initially be opt-in"
    ui.tap("Настройки")
    if ui.named(ui.tree(), "DNS") is None:
        ui.tap_node(ui.scroll_to("Подключение"))
    ui.tap_node(ui.scroll_to("Разрешить LAN подключения"))
    wait_pref("allow_lan", "true")
    ui.tap("Главная")
    host_peer_control()
    before = peer_counts()
    echoed, probes = physical_pair()
    after = peer_counts()
    assert echoed and after == {key: value + 1 for key, value in before.items()}, "Pre-VPN physical positive controls failed"
    assert not any(tunnel_pair().values()), "Synthetic tunnel-only origin was reachable without VPN"
    receipt["physical_positive_control"] = {"before": before, "after": after, "probes": probes}
    raw = json.loads(args.peers.read_text())["tuic"].split("#", 1)[0] + "#" + PROFILE_NAME
    profile = hashlib.sha256(raw.encode()).hexdigest()
    adb("shell", shlex.join(["am", "start", "-W", "-n", ACTIVITY, "-a", "android.intent.action.SEND",
                            "-t", "text/plain", "--es", "android.intent.extra.TEXT", raw]))
    ui.tap("Главная")
    ui.tap_node(ui.scroll_to("Выбрать сервер " + PROFILE_NAME))
    ui.tap("Главная")
    adb("shell", "appops", "set", PACKAGE, "ACTIVATE_VPN", "allow")
    ui.tap("Подключить VPN")
    receipt["initial_session"] = connected(profile)
    assert all(tunnel_pair().values())
    receipt["initial_lan_routes"] = lan_routes(ui, True, "lan-enabled")
    before = peer_counts()
    echoed, _ = physical_pair()
    assert echoed and peer_counts() == {key: value + 1 for key, value in before.items()}
    uid_routes(ui, 2000, True, "all-before-lockdown")
    system_management(ui, through_app=True)
    receipt["system_changed"] = True
    enable_lockdown(ui)
    receipt["active_lockdown"] = assert_lockdown(ui, "active-lockdown")
    receipt["active_physical_block"] = blocked_pair(ui, "active-physical-block")
    receipt["unexpected_death"] = kill_and_recover(ui, profile, app_uid)
    receipt["effective_lan_policy"] = lan_routes(ui, False, "lockdown-overrides-lan")
    receipt["recovered_system"] = assert_lockdown(ui, "system-recovered")
    uid_routes(ui, 2000, True, "all-after-lockdown")
    uid_routes(ui, other_uid, True, "app-before-exclusion")
    receipt["included_uid_before_exclusion"] = app_tunnel_pair(other_uid, ui, "before-exclusion")

    # Exclusion remains the user's saved policy. Under Android lockdown that
    # UID loses connectivity; the app must not silently turn it into direct LAN.
    package_rows = adb("shell", "pm", "list", "packages", "-U", SHELL_PACKAGE)
    assert re.search(r"(?m)^package:com\.android\.shell uid:2000$", package_rows)
    adb("shell", "am", "start", "-W", "-n", ACTIVITY)
    ui.tap("Главная")
    previous_tun = tunnels()
    excluded_shell(ui)
    connected(profile, previous_tun=previous_tun)
    receipt["excluded_uid_policy"] = uid_routes(ui, 2000, False, "excluded-shell")
    assert not any(tunnel_pair().values()), "Excluded shell still had tunnel TCP/UDP access"
    receipt["excluded_physical_block"] = blocked_pair(ui, "excluded-physical-block")
    uid_routes(ui, other_uid, True, "included-probe-app")
    receipt["included_uid_positive_control"] = app_tunnel_pair(other_uid, ui, "after-exclusion")
    previous_tun = tunnels()
    all_apps(ui)
    connected(profile, previous_tun=previous_tun)
    uid_routes(ui, 2000, True, "restored-all")
    assert all(tunnel_pair().values()), "Returning to All apps did not restore tunnel TCP/UDP"
    receipt["all_apps_restored"] = True

    # Deliberate force-stop is distinct from unexpected death above. Hold the
    # whole application down to prove the no-TUN interval deterministically.
    system_management(ui)
    adb("shell", "am", "force-stop", PACKAGE)
    deadline = time.monotonic() + 10
    while processes() or tunnels():
        assert time.monotonic() < deadline, "Force-stop did not remove the VPN processes and TUN"
        time.sleep(.1)
    receipt["forced_stop_system"] = assert_lockdown(ui, "forced-stop")
    receipt["forced_stop_block"] = blocked_pair(ui, "forced-stop-block")
    assert not any(tunnel_pair().values()) and not processes() and not tunnels()
    receipt["forced_stop_block"]["no_process_or_tun_before_and_after"] = True
    assert adb("shell", "sha256sum", installed_path).split()[0] == info["sha256"]
    receipt["accepted"] = True


def cleanup(ui, receipt):
    if not receipt.get("system_changed"):
        return
    system_management(ui)
    state = settings_state()
    assert state["always_on_vpn_app"] in (PACKAGE, "", "null"), "Refuse to change another Always-on VPN"
    if state["always_on_vpn_lockdown"] == "1":
        ui.tap_node(ui.wait("Block connections without VPN", packages=SETTINGS))
        wait_setting("always_on_vpn_lockdown", {"0"})
    if settings_state()["always_on_vpn_app"] == PACKAGE:
        ui.tap_node(ui.wait("Always-on VPN", packages=SETTINGS))
        wait_setting("always_on_vpn_app", {"null", ""})
    adb("shell", "am", "force-stop", PACKAGE)
    assert not processes() and not tunnels()
    receipt["restored_system"] = settings_state()
    assert receipt["restored_system"]["always_on_vpn_lockdown"] in ("0", "null", "")
    before = peer_counts()
    echoed, _ = physical_pair()
    assert echoed and peer_counts() == {key: value + 1 for key, value in before.items()}, (
        "Disabling system lockdown did not restore independent physical TCP/UDP")
    receipt["restored_physical_positive_control"] = True
    ui.capture("system-policy-restored")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", type=Path, required=True)
    parser.add_argument("--expected-apk-sha256", required=True)
    parser.add_argument("--peers", type=Path, default=Path("app/src/androidTest/assets/peers.json"))
    parser.add_argument("--evidence", type=Path, default=Path("modern-device-diagnostics/lockdown"))
    args = parser.parse_args()
    assert re.fullmatch(r"[0-9a-f]{64}", args.expected_apk_sha256)
    ui = Ui(args.evidence)
    receipt = {"schema": 1, "success": False,
               "scope": "exact APK; real Settings Always-on+lockdown; UID traffic; SIGKILL recovery; no-TUN force-stop; LAN/per-app"}
    failure = None
    try:
        run(args, ui, receipt)
    except Exception as error:
        failure = error
        receipt["error"] = type(error).__name__ + ": " + str(error)
        try:
            ui.capture("failure-before-cleanup")
        except Exception as capture_error:
            receipt["capture_error"] = repr(capture_error)
    finally:
        try:
            cleanup(ui, receipt)
        except Exception as error:
            receipt["cleanup_error"] = type(error).__name__ + ": " + str(error)
            if failure is None:
                failure = error
        receipt["success"] = receipt.get("accepted", False) and failure is None
        (ui.evidence / "result.json").write_text(json.dumps(receipt, indent=2, ensure_ascii=False) + "\n")
        print("PHANTOM_LOCKDOWN_PROOF " + json.dumps(receipt, ensure_ascii=False), flush=True)
    if failure is not None:
        raise failure


if __name__ == "__main__":
    main()
