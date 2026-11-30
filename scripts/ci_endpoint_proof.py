#!/usr/bin/env python3
"""Real same-node DNS fallback on the already installed exact signed APK.

ci_endpoint_fixture.sh and ci_protocol_peers.py must provision the selected
fixture before emulator launch. Run the emulator with -dns-server 127.0.0.1.
Only a disposable qemu device is accepted. Shell traffic remains UID 2000;
`su 0` reads persisted status/timer/profile-digest fields. The optional healthy
recovery scenario temporarily drops only the reserved runner-loopback TUIC peer,
then kills only the verified owned sing-box worker process to exercise its budget.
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
import tarfile
import tempfile
import time
import urllib.request
from urllib.parse import parse_qs, unquote, urlsplit
import xml.etree.ElementTree as ET

from ci_ota_install import ACTIVITY, PACKAGE, Ui, adb, apk_info

PROFILE_NAME_PREFIX = "Germany-TUIC-Fallback"
ORIGIN = "198.18.0.1"
HEALTHY_SCREEN_OFF_SECONDS = 16 * 60
EXHAUSTED_OBSERVATION_SECONDS = 65
PEER_OUTAGE_SECONDS = 50
LATE_ENDPOINT_ATTEMPT_SECONDS = (0, 15, 45, 90)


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
    # Android 17 denies RTM_GETLINK to shell. Only metadata is read as root on
    # the already authenticated disposable qemu; every traffic probe remains
    # in its independent shell UID 2000. An unreadable/empty list cannot pass STOP.
    raw = adb("shell", "su", "0", "ip", "-o", "link", "show")
    links = [(int(index), name) for index, name in re.findall(
        r"(?m)^(\d+):\s+([^\s:@]+)(?:@[^:]+)?:", raw)]
    assert any(name == "lo" for _, name in links) and all(index > 0 for index, _ in links), (
        "Android did not expose a real interface table with loopback and valid ifindexes")
    assert len({index for index, _ in links}) == len(links), "Android returned duplicate interface indices"
    return [(index, name) for index, name in links if re.fullmatch(r"tun\d+", name)]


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
    result = subprocess.run(["adb", "shell", "-T", "toybox", "nc", "-w", "3", "-W", "4", "-q", "4", ORIGIN, "34301"],
                            input=request, capture_output=True, timeout=8)
    return re.match(rb"HTTP/1\.[01] 204\b", result.stdout) is not None


def udp_dns_probe():
    transaction = secrets.token_bytes(2)
    question = b"\x05entry\x07phantom\x04test\0\0\x01\0\x01"
    query = transaction + struct.pack("!5H", 0x0100, 1, 0, 0, 0) + question
    result = subprocess.run(["adb", "shell", "-T", "toybox", "nc", "-u", "-w", "3", "-W", "4", "-q", "4", ORIGIN, "34303"],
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


def physical_entry_payloads():
    with urllib.request.urlopen("http://127.0.0.1:34301/TcpEntryCounts", timeout=3) as response:
        counts = json.loads(response.read(1024))
    assert isinstance(counts, list) and len(counts) == 2 and all(isinstance(x, int) for x in counts)
    return counts[1]


def physical_entry_probe():
    # Unlike the synthetic origin, this listener is reachable without VPN.
    # The TUIC fixture rejects its port, so payload arrival would prove a leak.
    subprocess.run(["adb", "shell", "-T", "toybox", "nc", "-w", "2", "-W", "2", "-q", "2", "10.0.2.2", "34304"],
                   input=b"phantom-crash-budget-guard", capture_output=True, timeout=6)


def unchanged_session(anchor, expected_profile):
    owned, tun, state = processes(), tunnels(), persisted_state()
    assert owned.get("vpn") == anchor["vpn"], "Recovery restarted the VPN owner process"
    assert owned.get("xray") == anchor["xray"], "Recovery restarted the live Xray worker"
    assert tun == [(anchor["tun_index"], anchor["tun_name"])], "Recovery replaced the Android TUN"
    assert state["since"] == anchor["since"], "Recovery reset the session timer"
    assert state["profile_sha256"] == expected_profile, "Recovery changed the active profile"
    return {**owned, "tun_index": tun[0][0], "tun_name": tun[0][1], **state}


def physical_network_identity(ui, label):
    raw = adb("shell", "dumpsys", "connectivity")
    (ui.evidence / (label + "-connectivity.txt")).write_text(raw)
    default = re.search(r"Active default network:\s*(\d+)", raw)
    networks = []
    for line in raw.splitlines():
        if not line.lstrip().startswith("NetworkAgentInfo{"):
            continue
        identifier = re.search(r"\bnetwork\{(\d+)\}", line)
        capabilities = line.partition(" nc{")[2]
        if not identifier or not re.search(r"\bNOT_VPN\b", capabilities) or not re.search(r"\bINTERNET\b", capabilities):
            continue
        interface = re.search(r"InterfaceName:\s*([^\s}\]]+)", line)
        transports = re.search(r"Transports:\s*(.*?)\s+Capabilities:", capabilities)
        dns = re.search(r"DnsAddresses:\s*\[([^\]]*)\]", line)
        assert interface and transports and dns, "Cannot identify the actual physical network from Android's dump"
        networks.append({"network_id": int(identifier.group(1)), "interface": interface.group(1),
                         "transports": transports.group(1), "dns": dns.group(1).split()})
    assert default and networks, "Android did not expose an actual physical Network ID"
    default_id = int(default.group(1))
    assert default_id in {network["network_id"] for network in networks}, (
        "Android's active default was not a confirmed physical network")
    return {"default_network_id": default_id,
            "physical_networks": sorted(networks, key=lambda network: network["network_id"])}


def endpoint_dns_answers():
    """Confirm the actual unchanged two-A fixture reply, including its order."""
    query = secrets.token_bytes(2) + b"\x01\x00\x00\x01" + b"\0" * 6
    query += b"\x07tuic-v4\x07phantom\x04test\0\0\x01\0\x01"
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as client:
        client.settimeout(3)
        client.sendto(query, ("127.0.0.1", 53))
        response = client.recv(1024)
    addresses = ["192.0.2.201", "192.0.2.200"]
    expected = query[:2] + b"\x81\x80" + struct.pack("!4H", 1, 2, 0, 0) + query[12:]
    for address in addresses:
        expected += b"\xc0\x0c" + struct.pack("!HHIH", 1, 1, 1, 4) + socket.inet_aton(address)
    assert response == expected, "The endpoint fixture did not preserve its exact ordered DNS answers"
    return addresses


def linux_endpoint_control(raw, address, ui, label):
    """Independent pinned native TCP/UDP control, entirely on runner loopback."""
    binary = Path(os.environ["RUNNER_TEMP"]) / "peers/sing-box"
    archive = binary.with_name("singbox.tgz")
    with archive.open("rb") as stream:
        assert hashlib.file_digest(stream, "sha256").hexdigest() == (
            "699a1b510aa4396b2176d32d1181920399ebf1e267835da6f3b598d0f7c24968"), "Wrong native control artifact"
    with tarfile.open(archive, "r:gz") as bundle:
        members = [member for member in bundle.getmembers()
                   if member.name == "sing-box-1.14.4-linux-amd64/sing-box"]
        assert len(members) == 1 and members[0].isfile(), "Pinned archive lacks its unique native executable"
        with bundle.extractfile(members[0]) as stream:
            expected_binary_sha256 = hashlib.file_digest(stream, "sha256").hexdigest()
    with binary.open("rb") as stream:
        binary_sha256 = hashlib.file_digest(stream, "sha256").hexdigest()
    assert binary_sha256 == expected_binary_sha256, "Native control executable differs from its pinned archive"
    version = subprocess.check_output([str(binary), "version"], text=True, timeout=10)
    assert re.search(r"(?m)^sing-box version 1\.14\.4$", version), "Wrong native control semantic version"
    link = urlsplit(raw)
    query_values = parse_qs(link.query)
    assert link.scheme == "tuic" and link.hostname == "tuic-v4.phantom.test" and link.port == 34204
    assert address in ("192.0.2.200", "192.0.2.201")
    assert query_values.get("insecure") == ["1"], "Unexpected TLS policy in this self-signed disposable fixture"

    def free_port(kind):
        with socket.socket(socket.AF_INET, kind) as sock:
            sock.bind(("127.0.0.1", 0))
            return sock.getsockname()[1]

    tcp_port, udp_port = free_port(socket.SOCK_STREAM), free_port(socket.SOCK_DGRAM)
    config = {"log": {"level": "warn"}, "inbounds": [
        {"type": "direct", "tag": "tcp-control", "listen": "127.0.0.1", "listen_port": tcp_port,
         "network": "tcp", "override_address": ORIGIN, "override_port": 34301},
        {"type": "direct", "tag": "udp-control", "listen": "127.0.0.1", "listen_port": udp_port,
         "network": "udp", "override_address": ORIGIN, "override_port": 34303}],
        "outbounds": [{"type": "tuic", "tag": "proxy", "server": address, "server_port": 34204,
                       "uuid": unquote(link.username), "password": unquote(link.password),
                       "congestion_control": "cubic", "zero_rtt_handshake": False,
                       "tls": {"enabled": True, "server_name": query_values["sni"][0],
                               "insecure": True, "alpn": ["h3"]}}],
        "route": {"auto_detect_interface": False, "final": "proxy"}}
    result = {"server_ip": address, "native_version": version.strip(), "binary_sha256": binary_sha256,
              "tcp_204": False, "udp_dns_a": False}
    started = time.monotonic()
    with tempfile.TemporaryDirectory(prefix="phantom-late-control-", dir=os.environ["RUNNER_TEMP"]) as temporary:
        path = Path(temporary) / "client.json"
        path.write_text(json.dumps(config))
        path.chmod(0o600)
        subprocess.run([str(binary), "check", "-c", str(path)], check=True, capture_output=True, timeout=10)
        with (ui.evidence / (label + "-linux.log")).open("w") as log:
            process = subprocess.Popen([str(binary), "run", "-c", str(path)], stdout=log, stderr=subprocess.STDOUT)
            try:
                ready = time.monotonic() + 5
                while True:
                    assert process.poll() is None, "Independent Linux TUIC control exited during startup"
                    try:
                        connection = socket.create_connection(("127.0.0.1", tcp_port), timeout=.2)
                        break
                    except OSError:
                        if time.monotonic() >= ready:
                            raise AssertionError("Independent Linux TUIC control did not listen")
                        time.sleep(.05)
                with connection:
                    connection.settimeout(8)
                    connection.sendall((f"GET /LateEndpointControl HTTP/1.1\r\nHost: {ORIGIN}:34301\r\n"
                                        "Connection: close\r\n\r\n").encode("ascii"))
                    response = bytearray()
                    while b"\r\n\r\n" not in response and len(response) < 8192:
                        chunk = connection.recv(4096)
                        if not chunk:
                            break
                        response.extend(chunk)
                    result["tcp_204"] = re.match(rb"HTTP/1\.[01] 204\b", response) is not None
                query = secrets.token_bytes(2) + struct.pack("!5H", 0x0100, 1, 0, 0, 0)
                query += b"\x05entry\x07phantom\x04test\0\0\x01\0\x01"
                with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as client:
                    client.settimeout(8)
                    client.sendto(query, ("127.0.0.1", udp_port))
                    response = client.recv(1024)
                expected = query[:2] + b"\x81\x80" + struct.pack("!4H", 1, 1, 0, 0) + query[12:]
                expected += bytes.fromhex("c00c000100010000001e0004") + socket.inet_aton("10.0.2.2")
                result["udp_dns_a"] = response == expected
                assert result["tcp_204"] and result["udp_dns_a"], "Independent Linux TUIC control did not carry TCP and UDP DNS"
            finally:
                process.terminate()
                try:
                    process.wait(timeout=3)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait(timeout=3)
    result["seconds"] = time.monotonic() - started
    return result


def late_endpoint_change_scenario(ui, anchor, expected_profile, raw, receipt):
    """Make the other existing A work after Connected; keep Android's network unchanged."""
    assert os.environ.get("GITHUB_ACTIONS") == "true" and os.environ.get("RUNNER_TEMP")
    fixture = Path(os.environ["RUNNER_TEMP"]) / "phantom-endpoint-fixture"
    assert (fixture / "dns.pid").is_file(), "This runner's endpoint fixture is not active"
    loopback = json.loads(subprocess.check_output(["ip", "-j", "address", "show", "dev", "lo"]))
    assert {"192.0.2.200", "192.0.2.201"}.issubset({address["local"] for link in loopback
           for address in link["addr_info"]}), "Reserved peer addresses are not owned by runner loopback"
    initial = unchanged_session(anchor, expected_profile)
    assert initial["status"] == "connected" and initial.get("singbox")
    network = physical_network_identity(ui, "late-ip-before")
    dns = endpoint_dns_answers()
    evidence = {"status": "fixture_preparing", "initial": initial, "physical_network": network,
                "dns_answers": dns, "traffic_attempt_offsets_seconds": LATE_ENDPOINT_ATTEMPT_SECONDS,
                "traffic_attempts": [], "session_observations": []}
    receipt["late_endpoint_change"] = evidence
    diagnostics = {"scheduled_attempts": []}
    evidence["diagnostics"] = diagnostics
    began = None

    def clock_sample():
        monotonic = time.monotonic()
        return {"monotonic_seconds": monotonic, "wall_time_unix_seconds": time.time(),
                **({"elapsed_seconds": monotonic - began} if began is not None else {})}

    def diagnostic_state():
        snapshot = {"read_started_at": clock_sample()}
        try:
            snapshot.update(status=persisted_state()["status"], singbox_pid=processes().get("singbox"))
        except Exception as error:
            # Observability must not replace the existing session assertions.
            snapshot["read_error"] = type(error).__name__
        snapshot["read_finished_at"] = clock_sample()
        return snapshot

    def timed_probe(probe, name, observations):
        item = {"protocol": name, "before": diagnostic_state()}
        observations.append(item)
        item["started_at"] = clock_sample()
        try:
            result = probe()
            item["result"] = result
            return result
        finally:
            item["finished_at"] = clock_sample()
            item["after"] = diagnostic_state()

    marker = "phantom-late-ip-" + secrets.token_hex(8)
    # Match original destination in conntrack: the .201 -> .200 DNAT flow must
    # remain allowed while the app's old numerical .200 pin is really dropped.
    rules = [("nat", ["-o", "lo", "-p", "udp", "-d", "192.0.2.201", "--dport", "34204",
                       "-m", "comment", "--comment", marker + "-alternate", "-j", "DNAT",
                       "--to-destination", "192.0.2.200:34204"]),
             ("filter", ["-o", "lo", "-p", "udp", "-d", "192.0.2.200", "--dport", "34204",
                         "-m", "conntrack", "--ctdir", "ORIGINAL", "--ctorigdst", "192.0.2.200",
                         "-m", "comment", "--comment", marker + "-old-pin", "-j", "DROP"])]
    installed, workers = [], {initial["singbox"]}

    def observe(label=None):
        state = unchanged_session(anchor, expected_profile)
        if state.get("singbox") is not None:
            workers.add(state["singbox"])
        assert len(workers) <= 2, "Late endpoint recovery repeatedly restarted the native worker"
        if label:
            assert physical_network_identity(ui, label) == network, "Late endpoint recovery changed the physical network"
            assert endpoint_dns_answers() == dns, "Late endpoint recovery changed the DNS answer set"
        return state

    try:
        evidence["original_positive_control"] = linux_endpoint_control(raw, "192.0.2.200", ui, "late-ip-original")
        for table, rule in rules:
            command = ["sudo", "-n", "iptables", "-w", "5", "-t", table]
            absent = subprocess.run([*command, "-C", "OUTPUT", *rule], capture_output=True, timeout=10)
            assert absent.returncode == 1, "Could not prove the endpoint rule is new and owned"
            subprocess.run([*command, "-I", "OUTPUT", "1", *rule], check=True, capture_output=True, timeout=10)
            installed.append((table, rule))
            if table == "filter":
                diagnostics["old_pin_drop_applied_at"] = clock_sample()
        evidence["alternate_positive_control"] = linux_endpoint_control(raw, "192.0.2.201", ui, "late-ip-alternate")
        evidence["status"] = "app_observing"
        began = time.monotonic()
        diagnostics["observation_anchor"] = {"monotonic_seconds": began,
                                             "wall_time_unix_seconds": time.time()}
        print("PHANTOM_LATE_ENDPOINT fixture verified: same DNS, healthy alternate .201, old pin .200 blocked", flush=True)
        for offset in LATE_ENDPOINT_ATTEMPT_SECONDS:
            while time.monotonic() < began + offset:
                state = observe()
                evidence["session_observations"].append({"elapsed_seconds": time.monotonic() - began,
                    "status": state["status"], "singbox_pid": state.get("singbox")})
                time.sleep(min(1, max(0, began + offset - time.monotonic())))
            observe("late-ip-attempt-" + str(offset))
            attempt = {"scheduled_offset_seconds": offset, "probes": []}
            diagnostics["scheduled_attempts"].append(attempt)
            tcp = timed_probe(tcp_probe, "tcp_204", attempt["probes"])
            udp = timed_probe(udp_dns_probe, "udp_dns_a", attempt["probes"])
            state = observe()
            evidence["traffic_attempts"].append({"elapsed_seconds": time.monotonic() - began,
                "tcp_204": tcp, "udp_dns_a": udp, "status": state["status"], "singbox_pid": state.get("singbox")})
            if tcp and udp and state["status"] == "connected":
                assert state.get("singbox") != initial["singbox"], "Traffic recovered without replacing the blocked numeric pin"
                evidence["status"] = "recovered"
                evidence["recovery_seconds"] = time.monotonic() - began
                evidence["final"] = observe("late-ip-recovered")
                ui.capture("late-ip-recovered")
                break
        if evidence["status"] != "recovered":
            evidence["status"] = "app_recovery_failed"
            diagnostics["gate_failure_decided_at"] = clock_sample()
            evidence["final"] = observe("late-ip-no-recovery")
            ui.capture("late-ip-no-recovery")
            # The original gate has already failed. This fresh pair can show
            # whether its last flows overlapped worker replacement, but can
            # never turn that failure into success or add an acceptance attempt.
            post_failure = {"acceptance_effect": "none", "probes": []}
            diagnostics["post_failure"] = post_failure
            for name, probe in (("tcp_204", tcp_probe), ("udp_dns_a", udp_dns_probe)):
                try:
                    timed_probe(probe, name, post_failure["probes"])
                except Exception as error:
                    post_failure.setdefault("errors", []).append({"protocol": name,
                                                                  "error": type(error).__name__})
            raise AssertionError("A proven healthy alternate A did not restore TCP/UDP after a Connected numeric pin failed on the unchanged network")
    except BaseException as error:
        if evidence["status"] == "fixture_preparing":
            evidence["status"] = "fixture_error"
        elif evidence["status"] == "app_observing":
            evidence["status"] = "app_recovery_failed"
        evidence["error"] = type(error).__name__ + ": " + str(error)
        raise
    finally:
        try:
            # Read only the application's sanitized native event tag. Logcat's
            # epoch timestamps use the device clock; probe stamps use the host.
            events = adb("logcat", "-d", "-v", "epoch", "-s", "PhantomTransport:I", "*:S", timeout=5)
            (ui.evidence / "late-ip-native-events.txt").write_text(events)
            diagnostics["native_events_captured_at"] = clock_sample()
        except Exception as error:
            diagnostics["native_events_read_error"] = type(error).__name__
        counters = {}
        cleanup_errors = []
        for table, rule in reversed(installed):
            command = ["sudo", "-n", "iptables", "-w", "5", "-t", table]
            try:
                listing = subprocess.check_output([*command, "-L", "OUTPUT", "-n", "-v", "-x"], text=True, timeout=10)
                counters[table] = [line for line in listing.splitlines() if marker in line]
            except Exception as error:
                cleanup_errors.append("counter: " + str(error))
            try:
                subprocess.run([*command, "-D", "OUTPUT", *rule], check=True, capture_output=True, timeout=10)
            except Exception as error:
                cleanup_errors.append("remove: " + str(error))
        evidence["owned_rule_counters"] = counters
        evidence["owned_rules_removed"] = not any(value.startswith("remove:") for value in cleanup_errors)
        if installed:
            try:
                evidence["original_restored_positive_control"] = linux_endpoint_control(raw, "192.0.2.200", ui, "late-ip-restored")
            except Exception as error:
                cleanup_errors.append("restored control: " + type(error).__name__ + ": " + str(error))
        if cleanup_errors:
            evidence["cleanup_errors"] = cleanup_errors
            evidence["status"] = "fixture_error"
            raise AssertionError("Late endpoint fixture cleanup or restored positive control failed: " + repr(cleanup_errors))
        if installed and any(not counters.get(table) or sum(int(line.split()[0]) for line in counters[table]) <= 0
                             for table in ("nat", "filter")):
            evidence["status"] = "fixture_error"
            raise AssertionError("The owned alternate DNAT and old-pin DROP rules did not both carry actual packets")
        print("PHANTOM_LATE_ENDPOINT " + json.dumps(evidence), flush=True)


def peer_outage_scenario(ui, anchor, expected_profile, receipt):
    """One real post-Connected blackhole and restore, on this runner only."""
    assert os.environ.get("GITHUB_ACTIONS") == "true" and os.environ.get("RUNNER_TEMP"), (
        "Peer outage injection is limited to the disposable GitHub Actions runner")
    fixture = Path(os.environ["RUNNER_TEMP"]) / "phantom-endpoint-fixture"
    assert (fixture / "dns.pid").is_file(), "This runner's endpoint fixture is not active"
    loopback = json.loads(subprocess.check_output(["ip", "-j", "address", "show", "dev", "lo"]))
    assert {"192.0.2.200", "192.0.2.201"}.issubset({address["local"] for link in loopback
           for address in link["addr_info"]}), "Reserved peer addresses are not owned by runner loopback"
    initial = unchanged_session(anchor, expected_profile)
    assert initial["status"] == "connected" and initial.get("singbox")
    network = physical_network_identity(ui, "peer-outage-before")
    evidence = {"target_seconds": PEER_OUTAGE_SECONDS, "initial": initial,
                "physical_network": network, "recovery_requests": []}
    receipt["peer_outage"] = evidence

    def guard(label):
        state = unchanged_session(anchor, expected_profile)
        assert state.get("singbox") == initial["singbox"], "Peer outage replaced the native worker"
        assert physical_network_identity(ui, label) == network, "Peer outage changed Android's physical Network ID or route"
        return state

    marker = "phantom-peer-outage-" + secrets.token_hex(8)
    rules = [["-o", "lo", "-p", "udp", selector, "192.0.2.200", port, "34204",
              "-m", "comment", "--comment", marker + suffix, "-j", "DROP"]
             for selector, port, suffix in (("-d", "--dport", "-request"), ("-s", "--sport", "-reply"))]
    installed = []
    try:
        for rule in rules:
            absent = subprocess.run(["sudo", "-n", "iptables", "-w", "5", "-C", "OUTPUT", *rule],
                                    capture_output=True, timeout=10)
            assert absent.returncode == 1, "Could not prove the outage rule is new and owned"
            subprocess.run(["sudo", "-n", "iptables", "-w", "5", "-I", "OUTPUT", "1", *rule],
                           check=True, capture_output=True, timeout=10)
            installed.append(rule)
        began = time.monotonic()
        print("PHANTOM_PEER_OUTAGE started; one synthetic TUIC peer blocked", flush=True)
        # Pinned quic-go defaults to 30s idle timeout; TUIC heartbeat is 10s.
        # Fifty real seconds exceeds both, without changing native settings.
        assert not tcp_probe(), "TCP crossed the supposedly blocked TUIC peer"
        assert not udp_dns_probe(), "UDP DNS crossed the supposedly blocked TUIC peer"
        before = physical_entry_payloads()
        physical_entry_probe()
        assert physical_entry_payloads() == before, "The unavailable peer caused physical egress leakage"
        evidence["during"] = guard("peer-outage-during")
        remaining = PEER_OUTAGE_SECONDS - (time.monotonic() - began)
        if remaining > 0:
            time.sleep(remaining)
        evidence["after_timeout"] = guard("peer-outage-after-timeout")
        counters = subprocess.check_output(["sudo", "-n", "iptables", "-w", "5", "-L", "OUTPUT", "-n", "-v", "-x"],
                                           text=True, timeout=10)
        owned_counts = [line.split()[:2] for line in counters.splitlines() if marker in line]
        assert len(owned_counts) == 2 and sum(int(item[0]) for item in owned_counts) > 0, (
            "No actual QUIC packets reached the precise outage rules")
        evidence["dropped_packets"] = sum(int(item[0]) for item in owned_counts)
        evidence["actual_outage_seconds"] = time.monotonic() - began
    finally:
        cleanup_errors = []
        for rule in reversed(installed):
            try:
                result = subprocess.run(["sudo", "-n", "iptables", "-w", "5", "-D", "OUTPUT", *rule],
                                        capture_output=True, text=True, timeout=10)
                if result.returncode != 0:
                    cleanup_errors.append(result.stderr)
            except Exception as error:
                cleanup_errors.append(str(error))
        evidence["owned_rules_removed"] = not cleanup_errors
        assert not cleanup_errors, "Could not remove exactly the owned peer-outage rules: " + repr(cleanup_errors)
    restored = time.monotonic()
    print("PHANTOM_PEER_OUTAGE restored; no app START, RELOAD or native kill", flush=True)
    # Only three explicit user traffic attempts; no production polling or
    # repeated app commands are introduced to manufacture recovery.
    for offset in (0, 15, 45):
        remaining = restored + offset - time.monotonic()
        if remaining > 0:
            time.sleep(remaining)
        state = guard("peer-restore-attempt-" + str(offset))
        tcp, udp = tcp_probe(), udp_dns_probe()
        state = unchanged_session(anchor, expected_profile)
        assert state.get("singbox") == initial["singbox"]
        evidence["recovery_requests"].append({"elapsed_seconds": time.monotonic() - restored,
                                              "tcp_204": tcp, "udp_dns_a": udp, "status": state["status"]})
        if tcp and udp and state["status"] == "connected":
            evidence["restored"] = guard("peer-outage-restored")
            evidence["recovery_verified_seconds"] = time.monotonic() - restored
            evidence["tcp_udp_restored_without_network_change"] = True
            print("PHANTOM_PEER_OUTAGE " + json.dumps(evidence), flush=True)
            return
    raise AssertionError("The same peer returned, but real TCP/UDP did not recover on the unchanged Android network")


def kill_owned_worker(anchor, expected_profile):
    state = unchanged_session(anchor, expected_profile)
    assert state["status"] == "connected" and state.get("singbox", 0) > 1
    pid = state["singbox"]
    # Recheck the full process name in the same root shell immediately before
    # kill; no process search, wildcard, broad package stop, or PID from input.
    command = (f'test "$(tr -d \'\\000\' < /proc/{pid}/cmdline)" = '
               f'{shlex.quote(PACKAGE + ":singbox")} && kill -9 {pid}')
    adb("shell", shlex.join(["su", "0", "sh", "-c", command]))
    return pid


def recover_owned_worker(anchor, expected_profile, label, events):
    began = time.monotonic()
    old_pid = kill_owned_worker(anchor, expected_profile)
    event = {"label": label, "killed_pid": old_pid, "started_epoch_seconds": time.time()}
    events.append(event)
    workers = set()
    deadline = began + 45
    while time.monotonic() < deadline:
        state = unchanged_session(anchor, expected_profile)
        worker = state.get("singbox")
        if worker not in (None, old_pid):
            workers.add(worker)
        assert len(workers) <= 1, "One crash started multiple replacement workers"
        if worker not in (None, old_pid) and state["status"] == "connected":
            event.update(replacement_pid=worker, recovery_seconds=time.monotonic() - began)
            assert tcp_probe(), "Recovered worker did not carry actual TCP through TUN"
            assert udp_dns_probe(), "Recovered worker did not carry actual UDP DNS through TUN"
            assert unchanged_session(anchor, expected_profile).get("singbox") == worker
            event["tcp_udp_dns_verified"] = True
            print("PHANTOM_HEALTHY_RECOVERY " + json.dumps(event), flush=True)
            return state
        time.sleep(.25)
    raise AssertionError("Owned sing-box did not recover after " + label)


def screen_is_off():
    return re.search(r"\bmWakefulness=Asleep\b", adb("shell", "dumpsys", "power")) is not None


def assert_manual_retry_notification(ui, profile_name):
    adb("shell", "cmd", "statusbar", "expand-notifications")
    try:
        expanded = False
        for _ in range(10):
            tree = ui.tree()
            texts = [node.get("text", "") for node in tree.iter("node")
                     if node.get("package") == "com.android.systemui"]
            if ("Phantom" in texts and any(profile_name in text for text in texts)
                    and any("требуется повторное подключение" in text for text in texts)
                    and any(text.casefold() == "повторить" for text in texts)):
                ui.capture("crash-budget-exhausted-systemui", tree)
                return
            # Some AOSP layouts collapse ongoing notifications. Expand only
            # the ancestor containing Phantom's title and an actual expand UI.
            if not expanded:
                parents = {child: parent for parent in tree.iter() for child in parent}
                title = next((node for node in tree.iter("node") if node.get("text") == "Phantom"
                              and node.get("package") == "com.android.systemui"), None)
                while title is not None:
                    button = next((node for node in title.iter("node")
                                   if node.get("resource-id", "").endswith("/expand_button")
                                   and Ui.visible_bounds(node) is not None), None)
                    if button is not None:
                        ui.tap_node(button)
                        expanded = True
                        break
                    title = parents.get(title)
            time.sleep(.3)
        ui.capture("crash-budget-exhausted-systemui-failure")
        raise AssertionError("SystemUI did not show the active server, manual retry state and Repeat action")
    finally:
        adb("shell", "cmd", "statusbar", "collapse")


def healthy_recovery_scenario(ui, anchor, expected_profile, profile_name, receipt):
    """One finite exact-artifact check; no accelerated clock or release debug hook."""
    evidence = {"healthy_hold_target_seconds": HEALTHY_SCREEN_OFF_SECONDS,
                "recovery_events": [], "screen_off_samples": []}
    receipt["healthy_recovery"] = evidence
    old_stay_on = adb("shell", "settings", "get", "global", "stay_on_while_plugged_in")
    try:
        # Consume all three attempts without letting the healthy reset elapse.
        burst_began = time.monotonic()
        for number in range(1, 4):
            live = recover_owned_worker(anchor, expected_profile, f"initial-crash-{number}",
                                        evidence["recovery_events"])
        assert time.monotonic() - burst_began < 15 * 60, "Initial crashes did not exercise one finite budget"

        adb("shell", "input", "keyevent", "KEYCODE_HOME")
        adb("shell", "svc", "power", "stayon", "false")
        adb("shell", "input", "keyevent", "KEYCODE_SLEEP")
        deadline = time.monotonic() + 8
        while time.monotonic() < deadline and not screen_is_off():
            time.sleep(.25)
        assert screen_is_off(), "The real Android screen did not turn off"
        healthy_began = time.monotonic()
        healthy_deadline = healthy_began + HEALTHY_SCREEN_OFF_SECONDS
        while True:
            state = unchanged_session(anchor, expected_profile)
            assert state["status"] == "connected" and state.get("singbox") == live["singbox"], (
                "The background healthy session lost its native worker")
            assert screen_is_off(), "Screen woke during the healthy background interval"
            sample = {"elapsed_seconds": time.monotonic() - healthy_began,
                      "singbox_pid": state["singbox"], "xray_pid": state["xray"],
                      "tun_index": state["tun_index"], "status": state["status"]}
            evidence["screen_off_samples"].append(sample)
            print("PHANTOM_SCREEN_OFF_SAMPLE " + json.dumps(sample), flush=True)
            remaining = healthy_deadline - time.monotonic()
            if remaining <= 0:
                break
            # No HTTP/DNS probes or UI dumps during this hold. Read-only
            # process/TUN/status observations occur once per minute plus the
            # final observation at the end of the measured interval.
            time.sleep(min(60, remaining))
        evidence["healthy_screen_off_seconds"] = time.monotonic() - healthy_began
        assert tcp_probe() and udp_dns_probe(), "Screen-off session lost actual TCP/UDP transfer"
        assert screen_is_off(), "Network proof woke the display"
        evidence["screen_off_tcp_udp_dns_verified"] = True

        # The fourth lifetime crash must receive a renewed budget after real
        # elapsed healthy time. Keep the screen off for subsequent recovery.
        for number in range(1, 4):
            recover_owned_worker(anchor, expected_profile, f"after-healthy-crash-{number}",
                                 evidence["recovery_events"])
            assert screen_is_off(), "Recovery unexpectedly woke the display"
        exhausted_began = time.monotonic()
        exhausted_pid = kill_owned_worker(anchor, expected_profile)
        evidence["exhausted_killed_pid"] = exhausted_pid
        deadline = exhausted_began + 8
        while time.monotonic() < deadline:
            state = unchanged_session(anchor, expected_profile)
            assert state.get("singbox") in (None, exhausted_pid), "Exhausted budget launched another worker"
            if state.get("singbox") is None and state["status"] == "degraded":
                break
            time.sleep(.2)
        assert state.get("singbox") is None and state["status"] == "degraded", (
            "Exhausted native crash budget did not retain a degraded TUN session")
        observation_began = time.monotonic()
        while time.monotonic() - observation_began < EXHAUSTED_OBSERVATION_SECONDS:
            state = unchanged_session(anchor, expected_profile)
            assert state.get("singbox") is None and state["status"] == "degraded", (
                "A native worker restarted after the finite crash budget was exhausted")
            time.sleep(1)
        evidence["no_worker_observed_seconds"] = time.monotonic() - observation_began
        before = physical_entry_payloads()
        physical_entry_probe()
        assert physical_entry_payloads() == before, "The exhausted session leaked to the physical network"
        assert not tcp_probe() and not udp_dns_probe(), "Exhausted worker still forwarded synthetic traffic"
        evidence["exhausted_tun_fail_closed"] = True
        evidence["exhausted_state"] = unchanged_session(anchor, expected_profile)
    finally:
        restore_errors = []
        commands = [("shell", "input", "keyevent", "KEYCODE_WAKEUP"),
                    ("shell", "wm", "dismiss-keyguard")]
        commands.append(("shell", "settings", "delete", "global", "stay_on_while_plugged_in")
                        if old_stay_on == "null" else
                        ("shell", "settings", "put", "global", "stay_on_while_plugged_in", old_stay_on))
        for command in commands:
            try:
                adb(*command)
            except Exception as error:
                restore_errors.append(str(error))
        if restore_errors:
            evidence["display_restore_errors"] = restore_errors
    assert_manual_retry_notification(ui, profile_name)
    evidence["visible_manual_retry_notification"] = True
    adb("shell", "am", "start", "-W", "-n", ACTIVITY)
    ui.tap("Главная")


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
    if args.healthy_recovery_scenario or args.late_endpoint_change_scenario:
        assert receipt["device"]["sdk"] == "37", "The outage/recovery scenarios are reserved for the signed phone37 gate"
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
    # An independent shade proof may have failed with Quick Settings still open.
    # Enter this scenario through the normal app UI regardless of that earlier rc.
    adb("shell", "cmd", "statusbar", "collapse")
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
    if args.healthy_recovery_scenario:
        before = physical_entry_payloads()
        physical_entry_probe()
        assert physical_entry_payloads() > before, "The physical listener positive control failed before VPN"
        receipt["physical_listener_positive_control"] = True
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
    if args.healthy_recovery_scenario:
        peer_outage_scenario(ui, initial, expected_profile, receipt)
        healthy_recovery_scenario(ui, initial, expected_profile, profile_name, receipt)
    if args.late_endpoint_change_scenario:
        late_endpoint_change_scenario(ui, initial, expected_profile, raw, receipt)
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
    parser.add_argument("--healthy-recovery-scenario", action="store_true",
                        help="Phone37 only: finite peer outage, real 16-minute screen-off and crash-budget proof")
    parser.add_argument("--late-endpoint-change-scenario", action="store_true",
                        help="Phone37 only: change the reachable A after Connected without changing Android's network")
    parser.add_argument("--evidence", type=Path, default=Path("modern-device-diagnostics/endpoint-fallback"))
    args = parser.parse_args()
    if args.expected_apk_sha256 is not None:
        assert re.fullmatch(r"[a-f0-9]{64}", args.expected_apk_sha256)
    if args.healthy_recovery_scenario and (args.fixture != "tuic-fallback-v4" or args.expected_apk_sha256 is None):
        parser.error("--healthy-recovery-scenario requires --fixture tuic-fallback-v4 and --expected-apk-sha256")
    if args.late_endpoint_change_scenario and (args.fixture != "tuic-fallback-v4" or
            args.expected_apk_sha256 is None or args.healthy_recovery_scenario):
        parser.error("--late-endpoint-change-scenario requires v4, exact APK SHA, and excludes the healthy 16-minute scenario")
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
