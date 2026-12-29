"""Disposable emulator proof. No access credential or owner data on the runner."""
from pathlib import Path
import hashlib
import json
import os
import re
import secrets
import shlex
import subprocess
import time
from xml.etree import ElementTree

MAIN = "xyz.wraithnet.phantom"
STANDALONE = os.environ.get("STANDALONE_BETA", "false") == "true"
PKG = MAIN + ".beta" if STANDALONE else MAIN
MAIN_ACTIVITY = MAIN + "/.MainActivity"
ACTIVITY = PKG + "/" + MAIN + ".MainActivity"


def adb(*args):
    return subprocess.check_output(["adb", *args], timeout=100, text=True)


def ui(label, *, scroll=False, click=False, package=PKG, timed=False, absent=()):
    for attempt in range(24):
        path = f"/sdcard/private-proof-{time.monotonic_ns()}.xml"
        adb("shell", "uiautomator", "dump", path)
        try:
            result = adb("shell", "cat", path)
        except subprocess.CalledProcessError:
            continue
        if "</hierarchy>" in result:
            tree = ElementTree.fromstring(result[:result.index("</hierarchy>") + 12])
            if absent:
                labels = {part for n in tree.iter("node") if n.get("package") == package
                          for key in ("text", "content-desc") for part in n.get(key, "").splitlines()}
                assert labels.isdisjoint(absent), "Unexpected beta settings or activation dialog"
            for node in tree.iter("node"):
                values = (node.get("text", "") + "\n" + node.get("content-desc", "")).splitlines()
                if node.get("package") == package and label in values:
                    if click or timed:
                        x, y, x1, y1 = map(int, re.findall(r"\d+", node.get("bounds")))
                        if timed:
                            # Same boot clock as Android elapsedRealtime(), sampled before input.
                            # Read-only emulator observation. Sample the outgoing TUN boundary;
                            # the tap itself is still injected by the ordinary shell UID.
                            watch = """for f in /sys/class/net/tun*/ifindex; do
                                read idx < "$f" || exit 0
                                for i in $(seq 1 400); do
                                    if ! read new < "$f" || [ "$idx" != "$new" ]; then
                                        cat /proc/uptime
                                        exit 0
                                    fi
                                    sleep 0.02
                                done
                            done"""
                            with subprocess.Popen(["adb", "shell", shlex.join(["su", "0", "sh", "-c", watch])],
                                                  stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True) as proc:
                                time.sleep(.15)
                                out = adb("shell", f"cat /proc/uptime; input tap {(x+x1)//2} {(y+y1)//2}")
                                try:
                                    observed = proc.communicate(timeout=10)[0].split()
                                except subprocess.TimeoutExpired:
                                    proc.kill()
                                    observed = []
                            retired = round(float(observed[0]) * 1000) if observed and re.fullmatch(r"[0-9.]+", observed[0]) else None
                            return round(float(out.split()[0]) * 1000), retired
                        adb("shell", "input", "tap", str((x+x1)//2), str((y+y1)//2))
                    return
            if scroll and attempt:
                adb("shell", "input", "swipe", "540", "1620", "540", "640", "420")
        time.sleep(0.6)
    raise RuntimeError(f"Missing control: {label}")


def install(path, *args):
    print(adb("install", "--no-incremental", *args, path), flush=True)


def installed(package=PKG):
    info = adb("shell", "dumpsys", "package", package)
    return int(re.search(r"versionCode=(\d+)", info)[1]), re.search(r"versionName=(\S+)", info)[1]


def same_install_identity(package):
    # PackageManager metadata only; do not print the UID or timestamp.
    rows = adb("shell", "pm", "list", "packages", "-U", package)
    uid = re.findall(r"(?m)^package:" + re.escape(package) + r" uid:(\d+)\s*$", rows)
    stamp = re.findall(r"(?m)^[ \t]*firstInstallTime=([^\r\n]+)$", adb("shell", "dumpsys", "package", package))
    if len(uid) != 1 or len(set(v.strip() for v in stamp)) != 1 or not stamp[0].strip():
        raise AssertionError("Unambiguous package UID and firstInstallTime required")
    return uid[0], stamp[0].strip()


def qa_detour_telemetry_enabled():
    return (os.environ.get("PHANTOM_QA_DETOUR_TELEMETRY") == "1"
        and os.environ.get("GITHUB_WORKFLOW_REF") ==
            "georg1995105-hash/Phantom/.github/workflows/qa-signed-083-replay.yml@refs/heads/main"
        and os.environ.get("GITHUB_EVENT_NAME") == "workflow_dispatch"
        and os.environ.get("GITHUB_ACTOR") == "georg1995105-hash"
        and os.environ.get("GITHUB_TRIGGERING_ACTOR") == "georg1995105-hash"
        and os.environ.get("RUNNER_ENVIRONMENT") == "github-hosted")


def qa_transfer_telemetry_enabled():
    if qa_detour_telemetry_enabled():
        return True
    # Observe the exact private .83 canonical Quick only. In contrast to the
    # diagnostic replay, every original acceptance step will still execute.
    if (os.environ.get("GITHUB_WORKFLOW_REF") !=
            "georg1995105-hash/Phantom/.github/workflows/quick-apk.yml@refs/heads/main"
            or os.environ.get("GITHUB_EVENT_NAME") != "workflow_dispatch"
            or os.environ.get("GITHUB_REPOSITORY") != "georg1995105-hash/Phantom"
            or os.environ.get("GITHUB_REF") != "refs/heads/main"
            or os.environ.get("GITHUB_ACTOR") != "georg1995105-hash"
            or os.environ.get("GITHUB_TRIGGERING_ACTOR") != "georg1995105-hash"
            or os.environ.get("RUNNER_ENVIRONMENT") != "github-hosted"
            or os.environ.get("STANDALONE_BETA") != "true"):
        return False
    event=json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text())
    inputs=event.get("inputs") or {}
    return (inputs.get("source_sha")=="a204dc61236eb69ad4865e37d7ba93568623d55f"
        and inputs.get("beta_base_run")=="52592559354"
        and inputs.get("release_channel")=="stable"
        and str(inputs.get("private_candidate")).lower()=="true"
        and str(inputs.get("standalone_beta")).lower()=="true"
        and str(inputs.get("publish_release")).lower()=="false"
        and str(inputs.get("promote_private")).lower()=="false"
        and all(inputs.get(k,"") == "" for k in ("private_base_run","candidate_run_id","candidate_apk_sha256")))


def qa_transfer_observe(proof_id):
    # Runner-side read-only fixture observation, not an Android VPN request.
    import urllib.request
    with urllib.request.urlopen("http://127.0.0.1:34301/VpnTransferProof/" + proof_id, timeout=2) as response:
        return json.load(response)


def verify_tun_transfer(host="198.18.0.1"):
    # A separate Android UID enters TUN. This synthetic address exists only
    # behind the XHTTP peer, so a direct request cannot pass the check.
    payload = secrets.token_bytes(1048576)
    telemetry = qa_transfer_telemetry_enabled()
    diagnostic = qa_detour_telemetry_enabled()
    proof_id = secrets.token_hex(8) if telemetry else ""
    proof_before = None
    if telemetry:
        try:
            proof_before = qa_transfer_observe(proof_id)
        except Exception as error:
            if diagnostic:
                raise
            print("QA_TUN_OBSERVATION_UNAVAILABLE before", type(error).__name__, flush=True)
    correlation = f"X-Phantom-Proof-Id: {proof_id}\r\n" if telemetry else ""
    request = (f"POST /VpnTransfer HTTP/1.1\r\nHost: {host}:34301\r\n"
               f"Content-Length: {len(payload)}\r\n{correlation}Connection: close\r\n\r\n").encode() + payload
    started = time.monotonic()
    response = subprocess.run(["adb", "shell", "-T", "toybox", "nc", "-w", "5", "-W", "12", host, "34301"],
                              input=request, capture_output=True, timeout=25)
    headers, _, body = response.stdout.partition(b"\r\n\r\n")
    ok = (response.returncode == 0 and bool(re.match(rb"HTTP/1\.[01] 200\b", headers)) and
          body == hashlib.sha256(payload).digest() * 32768)
    if telemetry:
        try:
            proof_after = qa_transfer_observe(proof_id)
        except Exception as error:
            if diagnostic:
                raise
            proof_after = None
            print("QA_TUN_OBSERVATION_UNAVAILABLE after",type(error).__name__,flush=True)
        print("QA_TUN_TRACE", json.dumps({
            "id": proof_id, "ok": ok, "exit": response.returncode,
            "stdoutBytes": len(response.stdout), "bodyBytes": len(body),
            "http200": bool(re.match(rb"HTTP/1\.[01] 200\b", headers)),
            "peerDelta": proof_after["peerAccepted"]-proof_before["peerAccepted"] if proof_before is not None and proof_after is not None else None,
            "origin": proof_after["request"] if proof_after is not None else None,
            "elapsedMs": round((time.monotonic()-started)*1000),
        }, sort_keys=True), flush=True)
    if not ok:
        if telemetry and not diagnostic:
            # Record the canonical first failure; never retry it or alter its
            # result. Diagnostic collection must not mask the original error.
            try:
                failed,tun=snapshot()
                print("QA_TUN_FAILURE_SESSION",json.dumps({"tun":tun,
                    "status":failed.get("vpn_status"),
                    "since":failed.get("vpn_connected_since_elapsed")}),flush=True)
            except Exception as error:
                print("QA_TUN_OBSERVATION_UNAVAILABLE session",type(error).__name__,flush=True)
        if diagnostic and not globals().get("qa_following_failed_transfer"):
            # Never convert the first failure to PASS. Observe one further
            # attempt on that exact same live session before re-raising it.
            globals()["qa_following_failed_transfer"] = True
            try:
                failed, tun = snapshot()
                print("QA_TUN_FAILURE_SESSION", json.dumps({"tun": tun,
                    "status": failed.get("vpn_status"),
                    "since": failed.get("vpn_connected_since_elapsed")}), flush=True)
                try:
                    verify_tun_transfer(host)
                    follow_ok = True
                except AssertionError:
                    follow_ok = False
                after, after_tun = snapshot()
                print("QA_TUN_FOLLOWUP", json.dumps({"ok": follow_ok,
                    "sameSession": bool(tun and after_tun and
                        failed.get("vpn_connected_since_elapsed") == after.get("vpn_connected_since_elapsed") and
                        failed.get("vpn_last_profile_ref") == after.get("vpn_last_profile_ref"))}), flush=True)
            finally:
                globals()["qa_following_failed_transfer"] = False
        raise AssertionError(f"Android TUN transfer failed: code={response.returncode}, bytes={len(body)}, "
                             f"stderr={response.stderr[:150]!r}")
    print(f"Signed APK: Android TUN transferred 1 MiB up and down via XHTTP in {time.monotonic() - started:.2f}s",
          flush=True)


def owner_detour_profile(link):
    # The disposable peer is the existing signed XHTTP test fixture. Keep
    # the payload route on VLESS; freedom only opens the remote transport.
    from urllib.parse import urlsplit, parse_qs
    peer = urlsplit(link)
    args = parse_qs(peer.query)
    assert peer.scheme == "vless" and peer.hostname and peer.port and peer.username
    assert args["type"] == ["xhttp"] and args["security"] == ["none"]
    return {
        "remarks": "OwnerDetour",
        "inbounds": [{"tag": "client", "protocol": "socks"}],
        "outbounds": [
            {"tag": "proxy", "protocol": "vless",
             "settings": {"vnext": [{"address": peer.hostname, "port": peer.port,
                                     "users": [{"id": peer.username, "encryption": "none"}]}]},
             "streamSettings": {"network": "xhttp", "security": "none",
                                "xhttpSettings": {"path": args["path"][0]},
                                "sockopt": {"dialerProxy": "transport-direct"}}},
            {"tag": "transport-direct", "protocol": "freedom", "settings": {"domainStrategy": "AsIs"}},
            {"tag": "block", "protocol": "blackhole"},
        ],
        "routing": {"rules": [{"type": "field", "inboundTag": ["client"], "outboundTag": "proxy"}]},
    }


def signed_old_detour(previous, profile):
    compact = json.dumps(profile, separators=(",", ":"), ensure_ascii=False)
    # JSONObject.toString() preserves the object ordering; Android's JSON
    # implementation may escape the literal slash in the XHTTP path.
    expected = {hashlib.sha256(v.encode()).hexdigest()
                for v in (compact, compact.replace("/", r"\/"))}
    ui("Выбрать сервер OwnerDetour", scroll=True, click=True)
    adb("shell", "input", "swipe", "540", "600", "540", "1680", "350")
    ui("Связь не подтверждена")
    deadline = time.monotonic() + 65
    while time.monotonic() < deadline:
        state, tun = snapshot()
        since = int(state.get("vpn_connected_since_elapsed") or 0)
        ref = state.get("vpn_last_profile_ref")
        if tun and state.get("vpn_status") == "degraded" and since > previous[0] and ref in expected:
            assert adb("shell", "id", "-u").strip() == "2000"
            verify_tun_transfer()
            print("BETA_081_SIGNED_OLD_DETOUR status=degraded real_TUN=true", flush=True)
            return since, ref
        time.sleep(1)
    raise AssertionError("Signed .80 must reproduce the verified detour regression on exactly the imported profile")


BETA_082_SOURCE = "4918afe0e7bd1bf9b587f51059eea6b872b71043"
BETA_081_SOURCE = "9cd1cdbd082c2bf1e3a371dfe02098e2b9b432d8"
BETA_081_APK_SHA256 = "0c589acdf84eea3ba8a5f17d089892b327d678068b93a1eaede69e181254c892"


def require_beta082_pair(source, baseline_source, baseline_digest, standalone, beta_upgrade):
    assert standalone and beta_upgrade, "Beta .82 requires the original installed standalone Beta"
    assert source == BETA_082_SOURCE, "Unreviewed source for Beta .82"
    assert baseline_source == BETA_081_SOURCE, "Expected exact delivered Beta .81 source"
    assert baseline_digest == BETA_081_APK_SHA256, "Expected exact delivered, signed Beta .81 APK"


def require_beta082_identity(version, identity, original_identity):
    assert version == (109, "0.3.82"), "Wrong signed Beta .82 package version"
    assert identity == original_identity, "Private .82 UID or firstInstallTime changed"


def require_no_direct_fixture_response():
    # The fixture IP is synthetic and only exists through the XHTTP server.
    # This independent shell-UID request must not reach it with VPN stopped.
    links = adb("shell", "su", "0", "ip", "-o", "link", "show")
    assert not re.search(r"(?m)^\d+:\s+tun\d+(?=[:@\s])", links), "VPN unexpectedly active in negative control"
    result = subprocess.run(
        ["adb", "shell", "-T", "toybox", "nc", "-w", "3", "-W", "5", "198.18.0.1", "34301"],
        input=b"GET /ready HTTP/1.1\r\nHost: 198.18.0.1:34301\r\nConnection: close\r\n\r\n",
        capture_output=True, timeout=12)
    assert not re.search(rb"(?i)(usage:|not found|invalid option|permission denied)", result.stderr), "Negative-control command invalid"
    assert not result.stdout, "Synthetic origin reachable outside VPN"
    print("BETA_082_SIGNED_DIRECT_ORIGIN_DENIED", flush=True)


def signed_connected_detour(previous, profile):
    compact = json.dumps(profile, separators=(",", ":"), ensure_ascii=False)
    expected = {hashlib.sha256(v.encode()).hexdigest() for v in (compact, compact.replace("/", r"\/"))}
    ui("Выбрать сервер OwnerDetour", scroll=True, click=True)
    adb("shell", "input", "swipe", "540", "600", "540", "1680", "350")
    deadline = time.monotonic() + 65
    while time.monotonic() < deadline:
        state, tun = snapshot()
        since = int(state.get("vpn_connected_since_elapsed") or 0)
        ref = state.get("vpn_last_profile_ref")
        if tun and state.get("vpn_status") == "connected" and since > previous[0] and ref in expected:
            assert adb("shell", "id", "-u").strip() == "2000"
            verify_tun_transfer()
            ui("Подключено")
            return since, ref
        time.sleep(1)
    raise AssertionError("Signed Beta detour did not confirm HTTPS and TUN on the exact imported profile")


BETA_083_SOURCE = "a204dc61236eb69ad4865e37d7ba93568623d55f"
BETA_082_APK_SHA256 = "89a2a3446f29a128a5585472e7d65df674ed3e88dbaaa0b0b82e6b6f889e6892"
PUBLIC_FIXTURE = "https://raw.githubusercontent.com/georg1995105-hash/Phantom/4918afe0e7bd1bf9b587f51059eea6b872b71043/scripts/fixtures/import-subscription.txt"
PUBLIC_FIXTURE_SHA256 = "cd6eff4993e9d3ae9654ab5931602b1e338ed0f7343dcd904c20f2138c549976"


def require_beta083_pair(source, baseline_source, baseline_digest, standalone, beta_upgrade):
    assert standalone and beta_upgrade, "Beta .83 requires the original installed standalone Beta"
    assert source == BETA_083_SOURCE, "Unreviewed source for Beta .83"
    assert baseline_source == BETA_082_SOURCE, "Expected exact delivered Beta .82 source"
    assert baseline_digest == BETA_082_APK_SHA256, "Expected exact delivered signed Beta .82 APK"


def require_beta083_identity(version, identity, original_identity):
    assert version == (110, "0.3.83"), "Wrong signed Beta .83 package version"
    assert identity == original_identity, "Private .83 UID or firstInstallTime changed"


def owner_origin_detour(link):
    profile = owner_detour_profile(link)
    # This is the existing public synthetic fixture, not an actual subscriber
    # address. The provider exception is part of the test graph only.
    profile["routing"]["rules"].insert(0, {"type": "field",
        "domain": ["full:raw.githubusercontent.com"], "outboundTag": "transport-direct"})
    return profile


def public_fixture_count():
    import urllib.request
    # Only the disposable GH runner's loopback peer, no app account or secrets.
    with urllib.request.urlopen("http://127.0.0.1:34301/SubscriptionRouteCounts", timeout=5) as response:
        assert response.status == 200
        data = json.loads(response.read(1024))
    count = data["count"]
    assert isinstance(count, int) and count >= 0
    return count


def verify_public_fixture():
    import urllib.request
    with urllib.request.urlopen(PUBLIC_FIXTURE, timeout=20) as response:
        body = response.read(1024)
        assert response.status == 200 and response.geturl() == PUBLIC_FIXTURE
    assert hashlib.sha256(body).hexdigest() == PUBLIC_FIXTURE_SHA256


def synthetic_store_marker():
    # The disposable emulator contains only profiles seeded by this proof.
    # Check the encrypted CURRENT record's opaque digest, never print or decrypt it.
    raw = adb("shell", "su", "0", "cat", f"/data/user/0/{PKG}/shared_prefs/phantom_data.xml")
    nodes = ElementTree.fromstring(raw)
    values = [node.text for node in nodes if node.get("name") == "subscriptions"]
    assert len(values) == 1 and values[0], "Synthetic subscription store unavailable"
    return hashlib.sha256(values[0].encode()).hexdigest()


def public_fixture_ui_labels():
    path = "/sdcard/private-origin-proof.xml"
    adb("shell", "uiautomator", "dump", path)
    result = adb("shell", "cat", path)
    assert "</hierarchy>" in result
    tree = ElementTree.fromstring(result[:result.index("</hierarchy>") + 12])
    return {part for n in tree.iter("node") if n.get("package") == PKG
            for key in ("text", "content-desc") for part in n.get(key, "").splitlines() if part}


def public_fixture_refresh_label():
    for _ in range(10):
        labels = public_fixture_ui_labels()
        matches = [part for part in labels if part.startswith("Обновить подписку ")]
        if matches:
            assert len(matches) == 1, "Expected only one remote synthetic subscription"
            return matches[0]
        adb("shell", "input", "swipe", "540", "600", "540", "1680", "350")
    raise AssertionError("Synthetic import did not expose a normal refresh action")


def assert_public_fixture_server(refresh_label):
    for _ in range(3):
        adb("shell", "input", "swipe", "540", "600", "540", "1680", "350")
    ui(refresh_label, scroll=True)
    if "OfflineSubscriptionCheck" not in public_fixture_ui_labels():
        title = refresh_label[len("Обновить подписку "):]
        if ("Раскрыть подписку " + title) in public_fixture_ui_labels():
            ui("Раскрыть подписку " + title, click=True)
    ui("OfflineSubscriptionCheck", scroll=True)


def signed_public_refresh(refresh_label, expect_success):
    for _ in range(3):
        adb("shell", "input", "swipe", "540", "600", "540", "1680", "350")
    ui(refresh_label, scroll=True)
    original = synthetic_store_marker()
    before = public_fixture_count()
    ui(refresh_label, scroll=True, click=True)
    if not expect_success:
        ui("Ошибка обновления · серверы сохранены", scroll=True)
        assert synthetic_store_marker() == original, "Failed refresh overwrote encrypted store"
        assert public_fixture_count() == before, "Old fail-closed route unexpectedly reached peer"
        print("BETA_083_SIGNED_OLD_REFRESH_FAIL green=true storeRetained=true peerUnreached=true", flush=True)
        return original
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        marker = synthetic_store_marker()
        if marker != original and public_fixture_count() > before:
            ui(refresh_label, scroll=True, absent=("Ошибка обновления · серверы сохранены",))
            assert_public_fixture_server(refresh_label)
            print("BETA_083_SIGNED_NEW_REFRESH_PASS normalTLS=true remotePeerReached=true persistedEncryptedStore=true", flush=True)
            return marker
        time.sleep(.5)
    raise AssertionError("Signed ordinary refresh did not both reach the remote XHTTP peer and commit the synthetic subscription")


def choose_signed_personal_upgrade():
    # The preceding disconnected HTTPS import is deliberately a documentation-IP
    # fixture. HomeScreen retains the first imported selection when additional
    # keys arrive. Select the live synthetic peer through the actual UI before
    # power-on, and wait for its ordinary selection transaction to commit.
    state, tun = snapshot()
    assert not tun, "Expected disconnected synthetic baseline before selection"
    prior = (state.get("selected_server_id"), state.get("selected_subscription_id"))
    assert all(prior), "Disconnected first import must own a stored selection"
    # Local multi-profile import is not initially selected, so its group is
    # collapsed by the ordinary dashboard. Explicitly expand the displayed
    # synthetic group, rather than scrolling for a non-existent server row.
    group = "PersonalUpgrade"
    for _ in range(3):
        adb("shell", "input", "swipe", "540", "600", "540", "1680", "350")
    ui(group, scroll=True)
    collapsed = "Раскрыть подписку " + group
    expanded = "Свернуть подписку " + group
    labels = public_fixture_ui_labels()
    if collapsed in labels:
        ui(collapsed, click=True)
        ui(expanded, scroll=True)
        print("BETA_083_SIGNED_LOCAL_GROUP_EXPANDED normalUi=true", flush=True)
    else:
        assert expanded in labels, "Expected exact local synthetic group header"
    ui("Выбрать сервер PersonalUpgrade", scroll=True)
    ui("Выбрать сервер SwitchPeer", scroll=True)
    ui("Выбрать сервер OwnerDetour", scroll=True)
    for _ in range(3):
        adb("shell", "input", "swipe", "540", "600", "540", "1680", "350")
    ui("Выбрать сервер PersonalUpgrade", scroll=True, click=True)
    # SubscriptionParser.parseLink uses Java String.hashCode for the original
    # input, plus its scheme and zero-based position; observe that exact id
    # before power-on, then check the full raw SHA after Android starts VPN.
    raw = fixture + "#PersonalUpgrade"
    hash32 = 0
    for ch in raw:
        hash32 = (hash32 * 31 + ord(ch)) & 0xffffffff
    if hash32 >= 2**31:
        hash32 -= 2**32
    expected_server = "vless-0-" + str(hash32)
    deadline = time.monotonic() + 12
    while time.monotonic() < deadline:
        chosen, tun = snapshot()
        current = (chosen.get("selected_server_id"), chosen.get("selected_subscription_id"))
        assert not tun, "Selection unexpectedly started the disconnected VPN"
        if all(current) and current[0] == expected_server and current[0] != prior[0] and current[1] != prior[1]:
            for _ in range(3):
                adb("shell", "input", "swipe", "540", "600", "540", "1680", "350")
            print("BETA_083_SIGNED_INITIAL_NORMAL_SELECTION committed=true exactServerId=true", flush=True)
            return
        time.sleep(.1)
    raise AssertionError("Normal PersonalUpgrade selection did not commit")


def snapshot():
    # Only the disposable emulator's VPN state and interface names need root.
    # Never print preference contents. Data probes run as the independent shell UID.
    links = adb("shell", "su", "0", "ip", "-o", "link", "show")
    names = re.findall(r"(?m)^\d+:\s+([^\s:@]+)(?:@[^:]+)?:", links)
    assert "lo" in names, "No readable Android interface table"
    tun = any(re.fullmatch(r"tun\d+", name) for name in names)
    path = f"/data/user/0/{PKG}/shared_prefs/phantom_preferences.xml"
    for _ in range(5):
        try:
            root = ElementTree.fromstring(adb("shell", "su", "0", "cat", path))
            return {node.get("name"): node.text or node.get("value") for node in root}, tun
        except (ElementTree.ParseError, subprocess.CalledProcessError):
            time.sleep(.1)
    raise AssertionError("Persisted VPN state unavailable")


def active(previous=None):
    deadline = time.monotonic() + 65
    while time.monotonic() < deadline:
        state, tun = snapshot()
        since = int(state.get("vpn_connected_since_elapsed") or 0)
        profile = state.get("vpn_last_profile_ref")
        if (tun and state.get("vpn_status") == "connected" and profile and since > 0
                and (previous is None or (since > previous[0] and profile == previous[1]))):
            assert adb("shell", "id", "-u").strip() == "2000"
            verify_tun_transfer()
            return since, profile
        time.sleep(1)
    raise AssertionError("Expected a fresh TUN connection with the selected XHTTP profile")


def timed_switches(version, previous):
    # One local XHTTP peer, two named profiles. Remove country RTT from the comparison.
    # This measures input dispatch through native startup, separately from HTTPS verification.
    for name in ("SwitchPeer", "PersonalUpgrade") * 2:
        expected = hashlib.sha256((fixture + "#" + name).encode()).hexdigest()
        assert previous[1] != expected
        began, retired = ui("Выбрать сервер " + name, timed=True, scroll=True)
        previous = active((previous[0], expected))
        assert previous[0] >= began
        if retired is not None and began <= retired <= previous[0]:
            print(f"TUN retirement to core {version}: {previous[0]-retired} ms", flush=True)
        print(f"XHTTP switch {version} to {name}: input to core {previous[0]-began} ms, "
              "new profile and bidirectional TUN transfer confirmed", flush=True)
    adb("shell", "input", "swipe", "540", "600", "540", "1680", "350")
    time.sleep(.6)
    return previous


def stopped():
    state, tun = snapshot()
    return (not tun and state.get("vpn_status") == "disconnected"
            and state.get("vpn_requested") == "false" and state.get("vpn_running") == "false")


assert adb("shell", "getprop", "ro.kernel.qemu").strip() == "1", "Disposable emulator required"
peers = Path("peers.json")
if not peers.is_file():
    peers = Path("app/src/androidTest/assets/peers.json")
fixture = json.loads(peers.read_text())["VLESS-XHTTP"]
beta_upgrade = STANDALONE and Path("previous-beta.apk").is_file()
beta_081 = STANDALONE and Path("signed/source-commit.txt").read_text().strip() == "9cd1cdbd082c2bf1e3a371dfe02098e2b9b432d8"
if beta_081:
    assert beta_upgrade and Path("beta-base/source-commit.txt").read_text().strip() == "b486739fe65b072eff43264fc99c823c12683592"
    with Path("previous-beta.apk").open("rb") as previous_signed:
        assert hashlib.file_digest(previous_signed, "sha256").hexdigest() == "1f07252724e5bb4909a3fabd0e8cb8269d2df705b9a2f972f86bf0ab0ffe7f3f"
    detour = owner_detour_profile(fixture)
beta_082 = STANDALONE and Path("signed/source-commit.txt").read_text().strip() == BETA_082_SOURCE
if beta_082:
    # The existing private Quick verifier has already authenticated both certificates.
    assert beta_upgrade
    with Path("previous-beta.apk").open("rb") as previous_signed:
        require_beta082_pair(Path("signed/source-commit.txt").read_text().strip(),
            Path("beta-base/source-commit.txt").read_text().strip(),
            hashlib.file_digest(previous_signed, "sha256").hexdigest(), STANDALONE, beta_upgrade)
    detour = owner_detour_profile(fixture)
beta_083 = STANDALONE and Path("signed/source-commit.txt").read_text().strip() == BETA_083_SOURCE
if beta_083:
    assert beta_upgrade
    with Path("previous-beta.apk").open("rb") as previous_signed:
        require_beta083_pair(Path("signed/source-commit.txt").read_text().strip(),
            Path("beta-base/source-commit.txt").read_text().strip(),
            hashlib.file_digest(previous_signed, "sha256").hexdigest(), STANDALONE, beta_upgrade)
    detour = owner_origin_detour(fixture)
    verify_public_fixture()
install("previous.apk", "-g")
old, previous = installed(MAIN)
if STANDALONE:
    # First parallel install. The signer also asserts the Phantom Beta launcher label.
    adb("shell", "am", "start", "-W", "-n", MAIN_ACTIVITY, "-a", "android.intent.action.VIEW",
        "-d", "vless://00000000-0000-4000-8000-000000000001@192.0.2.1:443#StableOnly")
    ui("StableOnly", package=MAIN)
    adb("shell", "input", "keyevent", "KEYCODE_HOME")
    install("previous-beta.apk" if beta_upgrade else "signed/Phantom.apk", "-g")
    packages = adb("shell", "pm", "list", "packages", "-U", MAIN)
    uids = dict(re.findall(r"(?m)^package:(\S+) uid:(\d+)", packages))
    assert uids[MAIN] != uids[PKG], "The two packages must not share an Android UID"
    assert installed(MAIN) == (old, previous)
    adb("shell", "am", "start", "-W", "-n", ACTIVITY)
    # This hint appears exclusively when the profile collection is empty.
    ui("Скопируйте ссылку подписки, затем нажмите «Добавить подписку или ключ».")
    print("Phantom Beta installed separately with an empty profile collection", flush=True)

if beta_083:
    require_no_direct_fixture_response()
    # Actual public HTTPS import while disconnected, using the normal external
    # import pipeline, on the old signed app before any VPN is started.
    adb("shell", shlex.join(["am", "start", "-W", "-n", ACTIVITY, "-a", "android.intent.action.SEND",
                             "-t", "text/plain", "--es", "android.intent.extra.TEXT", PUBLIC_FIXTURE]))
    ui("OfflineSubscriptionCheck", scroll=True)
    refresh_label_083 = public_fixture_refresh_label()
    assert public_fixture_count() == 0, "Disconnected fixture import reached the test VPN peer"
    print("BETA_083_SIGNED_DISCONNECTED_IMPORT normalTLS=true", flush=True)
adb("shell", "appops", "set", PKG, "ACTIVATE_VPN", "allow")
if beta_upgrade:
    profiles = [fixture + "#" + label for label in ("PersonalUpgrade", "SwitchPeer")]
    if beta_081:
        # Import the exact detour once on the original signed .80 installation;
        # it must survive in-place replacement rather than be re-imported.
        profiles.append(detour)
    if beta_082:
        profiles.append(detour)
        # Negative control before any connection. The app is separately installed
        # on this disposable emulator and has not activated VPN.
        require_no_direct_fixture_response()
    if beta_083:
        profiles.append(detour)
    adb("shell", shlex.join(["am", "start", "-W", "-n", ACTIVITY, "-a", "android.intent.action.SEND",
                             "-t", "text/plain", "--es", "android.intent.extra.TEXT", json.dumps(profiles)]))
else:
    adb("shell", shlex.join(["am", "start", "-W", "-n", ACTIVITY, "-a", "android.intent.action.VIEW",
                             "-d", fixture + "#PersonalUpgrade"]))
if beta_083:
    choose_signed_personal_upgrade()
else:
    ui("PersonalUpgrade")
ui("Подключить VPN", click=True)
ui("Подключено")
before = active()
if beta_083:
    assert before[1] == hashlib.sha256((fixture + "#PersonalUpgrade").encode()).hexdigest(), "Connected wrong synthetic initial profile"
    print("BETA_083_SIGNED_INITIAL_PROFILE exact=true", flush=True)
baseline = installed()
gradle = Path("selected.gradle").read_text()
target_code = int(re.search(r"versionCode = (\d+)", gradle)[1])
ipc_upgrade = not STANDALONE and target_code == 104
beta_080 = STANDALONE and Path("signed/source-commit.txt").read_text().strip() == "b486739fe65b072eff43264fc99c823c12683592"
if beta_080:
    assert target_code == 107 and beta_upgrade and baseline == (106, "0.3.79"), "Expected the verified previous personal Beta"
    before_beta_080_identity = same_install_identity(PKG)
if beta_081:
    assert target_code == 108 and baseline == (107, "0.3.80"), "Expected the exact previously delivered personal Beta"
    before_beta_081_identity = same_install_identity(PKG)
    old_detour = signed_old_detour(before, detour)
    ui("Выбрать сервер PersonalUpgrade", scroll=True, click=True)
    before = active((old_detour[0], hashlib.sha256((fixture + "#PersonalUpgrade").encode()).hexdigest()))
if STANDALONE and (target_code == 109 or re.search(r'versionName = "([^"]+)"', gradle)[1] == "0.3.82"):
    assert beta_082, "Version .82/109 requires the reviewed exact-source signed-upgrade proof"
if beta_082:
    assert target_code == 109 and baseline == (108, "0.3.81"), "Expected delivered .81 -> .82"
    before_beta_082_identity = same_install_identity(PKG)
    ui("Вкладка Настройки", click=True)
    ui("Тема оформления", scroll=True, click=True)
    ui("Светлая", scroll=True, click=True)
    adb("shell", "input", "keyevent", "KEYCODE_BACK")
    ui("Светлая", scroll=True)
    ui("Вкладка Главная", click=True)
    ui("Подключено")
    old_beta_082_detour = signed_connected_detour(before, detour)
    ui("Выбрать сервер PersonalUpgrade", scroll=True, click=True)
    before = active((old_beta_082_detour[0], hashlib.sha256((fixture + "#PersonalUpgrade").encode()).hexdigest()))
    print("BETA_082_SIGNED_BASELINE prior=.81 detourConnected=true lightThemeSet=true", flush=True)
if STANDALONE and (target_code == 110 or re.search(r'versionName = "([^"]+)"', gradle)[1] == "0.3.83"):
    assert beta_083, "Version .83/110 requires the reviewed exact-source signed-upgrade proof"
if beta_083:
    assert target_code == 110 and baseline == (109, "0.3.82"), "Expected delivered .82 -> .83"
    before_beta_083_identity = same_install_identity(PKG)
    ui("Вкладка Настройки", click=True)
    ui("Тема оформления", scroll=True, click=True)
    ui("Светлая", scroll=True, click=True)
    adb("shell", "input", "keyevent", "KEYCODE_BACK")
    ui("Светлая", scroll=True)
    ui("Вкладка Главная", click=True)
    ui("Подключено")
    old_beta_083_detour = signed_connected_detour(before, detour)
    signed_public_refresh(refresh_label_083, False)
    assert active() == old_beta_083_detour, "Old failed refresh changed the active TUN session"
    adb("shell", "input", "swipe", "540", "600", "540", "1680", "350")
    ui("Выбрать сервер PersonalUpgrade", scroll=True, click=True)
    before = active((old_beta_083_detour[0], hashlib.sha256((fixture + "#PersonalUpgrade").encode()).hexdigest()))
if ipc_upgrade:
    assert baseline == (103, "0.3.76"), "Official .76 must already be installed"
    before_identity = same_install_identity(PKG)
    ui("Вкладка Настройки", click=True)
    ui("Тема оформления", scroll=True, click=True)
    ui("Светлая", scroll=True, click=True)
    adb("shell", "input", "keyevent", "KEYCODE_BACK")
    ui("Светлая", scroll=True)
    ui("Вкладка Главная", click=True)
    ui("Подключено")
test_migration = not STANDALONE and baseline == (97, "0.3.70") and target_code >= 98
if test_migration:
    # Turn on the old channel via the actual UI. Only observe the preference from ADB.
    ui("Настройки", click=True)
    ui("О приложении", scroll=True, click=True)
    ui("Получать бета-обновления", click=True)
    ui("Вкладка Главная", click=True)
    ui("Подключено")
    assert snapshot()[0].get("beta_apk_updates") == "true", "Legacy beta opt-in did not persist"
    print("Confirmed legacy opt-in before replacement", flush=True)
if beta_upgrade:
    before = timed_switches(baseline[1], before)
adb("shell", "input", "keyevent", "KEYCODE_HOME")
install("signed/Phantom.apk", "-r")
code, version = installed()
assert code == target_code
assert version == re.search(r'versionName = "([^"]+)"', gradle)[1]
if beta_080:
    assert (code, version) == (107, "0.3.80")
    assert same_install_identity(PKG) == before_beta_080_identity, "Private Beta installation identity changed"
    print("BETA_080_SIGNED_IDENTITY same_UID=true same_firstInstallTime=true", flush=True)
if beta_081:
    assert (code, version) == (108, "0.3.81")
    assert same_install_identity(PKG) == before_beta_081_identity, "Private .81 installation identity changed"
    print("BETA_081_SIGNED_IDENTITY same_UID=true same_firstInstallTime=true", flush=True)
if beta_082:
    require_beta082_identity((code, version), same_install_identity(PKG), before_beta_082_identity)
    print("BETA_082_SIGNED_IDENTITY same_UID=true same_firstInstallTime=true", flush=True)
if beta_083:
    require_beta083_identity((code, version), same_install_identity(PKG), before_beta_083_identity)
    print("BETA_083_SIGNED_IDENTITY same_UID=true same_firstInstallTime=true", flush=True)
if beta_upgrade:
    assert code > baseline[0]
    print("Active Phantom Beta upgrade", baseline, "to", version, code, flush=True)
elif STANDALONE:
    assert baseline == (code, version)
    print("Active same-version replacement of Phantom Beta", version, code, flush=True)
else:
    assert code > old
    print("Upgrade", previous, old, "to", version, code, flush=True)
# Neither foreground launch nor an ADB service start may help the updated app.
resumed = active(before)
print("Same XHTTP profile resumed and transferred data before reopening Phantom", flush=True)
adb("shell", "am", "start", "-W", "-n", ACTIVITY)
ui("PersonalUpgrade")
if beta_082:
    ui("Вкладка Настройки", click=True)
    ui("Светлая", scroll=True)
    ui("Вкладка Главная", click=True)
    ui("Подключено")
    print("BETA_082_SIGNED_LIGHT_THEME_RETAINED", flush=True)
if beta_083:
    ui("Вкладка Настройки", click=True)
    ui("Светлая", scroll=True)
    ui("Вкладка Главная", click=True)
    ui("Подключено")
    print("BETA_083_SIGNED_LIGHT_THEME_RETAINED", flush=True)
if ipc_upgrade:
    assert (code, version) == (104, "0.3.77")
    assert same_install_identity(PKG) == before_identity, "UID/firstInstallTime changed on replacement"
    ui("Вкладка Настройки", click=True)
    ui("Светлая", scroll=True)
    ui("Вкладка Главная", click=True)
    ui("Подключено")
    print("IPC_077_SIGNED_IDENTITY same_UID=true same_firstInstallTime=true retained_light_theme=true", flush=True)
if test_migration:
    assert snapshot()[0].get("beta_apk_updates", "false") == "false", "Legacy beta opt-in survived upgrade"
    print("Legacy beta preference cleared after upgrade", flush=True)
diagnostic_versions = {
    "5c6f66e49f6f57270c6541c8f4f8973acf365007": (105, "0.3.78"),
    "b6ce5c59c9d8c743cc85eab4effb359bf9d1a79f": (106, "0.3.79"),
    "b486739fe65b072eff43264fc99c823c12683592": (107, "0.3.80"),
    "9cd1cdbd082c2bf1e3a371dfe02098e2b9b432d8": (108, "0.3.81"),
    BETA_082_SOURCE: (109, "0.3.82"),
    BETA_083_SOURCE: (110, "0.3.83"),
}
if STANDALONE and (expected_beta := diagnostic_versions.get(Path("signed/source-commit.txt").read_text().strip())):
    assert (code, version) == expected_beta
    if code == 106:
        assert beta_upgrade and baseline == (105, "0.3.78"), "Expected the previous diagnostic Beta"
    ui("Вкладка Настройки", click=True)
    ui("Подключение", scroll=True, click=True)
    ui("Диагностика сети", scroll=True, click=True)
    ui("Проверить напрямую")
    ui("Проверить профиль", click=True, absent=("Сравнить маршруты",))
    # A fixture may have no public internet. Require completion, not a particular external RTT.
    time.sleep(9)
    ui("Проверить профиль", absent=("Сравнить маршруты", "Проверка прервана. Попробуйте ещё раз.",
        "Сеть или профиль недоступны либо изменились. Повторите проверку."))
    report = "/sdcard/diagnostics-078.xml"
    adb("shell", "uiautomator", "dump", report)
    match = re.search(r"Ответов HTTPS 204: ([012]) из 2", adb("shell", "cat", report))
    assert match, "Expected two completed checks without direct fallback"
    if beta_083:
        assert match[1] == "2", "Both signed profile HTTPS checks must succeed for .83"
    print("BETA_DIAGNOSTICS profile HTTPS 204 responses:", match[1], flush=True)
    adb("shell", "input", "keyevent", "KEYCODE_BACK")
    ui("Пинг серверов", scroll=True)
    ui("Вкладка Главная", click=True)
    ui("Подключено")
    assert active() == resumed, "Network check changed the active VPN session"
    print("BETA_DIAGNOSTICS verified profile-only action, return, same session and TUN transfer", flush=True)
if beta_upgrade:
    switched = timed_switches(version, resumed)
    if beta_081:
        # Select the identical old imported detour, now strictly confirmed.
        ui("Выбрать сервер OwnerDetour", scroll=True, click=True)
        corrected = active((switched[0], old_detour[1]))
        adb("shell", "input", "swipe", "540", "600", "540", "1680", "350")
        ui("Подключено")
        assert same_install_identity(PKG) == before_beta_081_identity
        assert corrected[1] == old_detour[1]
        print("BETA_081_SIGNED_DETOUR_AB oldDegraded=true newConnected=true sameProfile=true tx=1048576 rx=1048576", flush=True)
    if beta_082:
        corrected = signed_connected_detour(switched, detour)
        assert corrected[1] == old_beta_082_detour[1], "Different detour profile after replacement"
        require_beta082_identity((code, version), same_install_identity(PKG), before_beta_082_identity)
        print("BETA_082_SIGNED_DETOUR_AB baseline=.81 candidate=.82 sameProfile=true tx=1048576 rx=1048576", flush=True)
    if beta_083:
        corrected = signed_connected_detour(switched, detour)
        assert corrected[1] == old_beta_083_detour[1], "Different signed detour/profile after replacement"
        signed_public_refresh(refresh_label_083, True)
        assert active() == corrected, "Subscription refresh changed active VPN session"
        require_beta083_identity((code, version), same_install_identity(PKG), before_beta_083_identity)
        print("BETA_083_SIGNED_DETOUR_AB baseline=.82 candidate=.83 sameProfile=true tx=1048576 rx=1048576", flush=True)
        if qa_detour_telemetry_enabled():
            print("QA_TUN_DETOUR_FIRST_ATTEMPT_PASS", flush=True)
            for cycle in range(2):
                previous = timed_switches(version, corrected)
                corrected = signed_connected_detour(previous, detour)
                assert corrected[1] == old_beta_083_detour[1]
                print("QA_TUN_DETOUR_REPEAT_PASS", cycle + 1, flush=True)
        adb("shell", "input", "swipe", "540", "600", "540", "1680", "350")
ui("Отключить VPN", click=True)
ui("Отключено")
for _ in range(20):
    if stopped():
        break
    time.sleep(.5)
else:
    raise AssertionError("Explicit UI disconnect did not persist")

if beta_082:
    require_no_direct_fixture_response()

if beta_083:
    require_no_direct_fixture_response()
    beta_083_persisted = synthetic_store_marker()
    if qa_detour_telemetry_enabled():
        print("QA_TUN_DETOUR_DIAGNOSTIC_COMPLETE allFirstAttempts=true", flush=True)
        raise SystemExit(0)

# A same-version package replacement also sends MY_PACKAGE_REPLACED.
adb("shell", "input", "keyevent", "KEYCODE_HOME")
install("signed/Phantom.apk", "-r")
assert installed() == (code, version)
if beta_083:
    require_beta083_identity((code, version), same_install_identity(PKG), before_beta_083_identity)
if beta_082:
    require_beta082_identity((code, version), same_install_identity(PKG), before_beta_082_identity)
for _ in range(15):
    time.sleep(1)
    assert stopped(), "Package replacement reactivated a manually stopped VPN"
adb("shell", "am", "start", "-W", "-n", ACTIVITY)
ui("Отключено")
assert stopped(), "Opening the app reactivated a manually stopped VPN"
if beta_083:
    assert synthetic_store_marker() == beta_083_persisted, "Synthetic subscription store lost on replacement/reopen"
    assert_public_fixture_server(refresh_label_083)
    print("BETA_083_SIGNED_REFRESH_PERSISTED afterReplacement=true serverVisible=true", flush=True)
print("Explicit disconnect retained through replacement and relaunch", flush=True)
ui("Настройки", click=True)
ui("О приложении", scroll=True, click=True)
if code < 98:
    ui("Версия " + version, click=True)
    ui("Личная бета")
    ui("Отмена", click=True)
    ui("Личная бета" if STANDALONE else "Получать бета-обновления")
else:
    forbidden = ("Получать бета-обновления", "Отмена", "Включить", "Код доступа")
    if not STANDALONE:
        forbidden += ("Личная бета", "PHANTOM BETA")
    ui("PHANTOM BETA" if STANDALONE else "PHANTOM", absent=forbidden)
    ui("Версия " + version, click=True)
    ui("Автообновление по Wi-Fi", absent=forbidden)
    if STANDALONE:
        ui("Личная бета", click=True, absent=forbidden)
        ui("Включить")
        ui("Отмена", click=True)
        ui("Личная бета")
    ui("Проверить обновление приложения", scroll=True, absent=forbidden)
if STANDALONE:
    adb("shell", "input", "keyevent", "KEYCODE_HOME")
    adb("shell", "am", "start", "-W", "-n", MAIN_ACTIVITY)
    ui("StableOnly", package=MAIN)
    assert installed(MAIN) == (old, previous) and installed() == (code, version)
    assert stopped(), "Returning to the main app unexpectedly activated VPN"
    print("Original Phantom", previous, old, "still opens with its own profile", flush=True)
print("Signed replacement, profile retention and update channel UI verified", version, flush=True)
