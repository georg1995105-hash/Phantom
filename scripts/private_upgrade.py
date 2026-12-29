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


def verify_tun_transfer(host="198.18.0.1"):
    # A separate Android UID enters TUN. This synthetic address exists only
    # behind the XHTTP peer, so a direct request cannot pass the check.
    payload = secrets.token_bytes(1048576)
    request = (f"POST /VpnTransfer HTTP/1.1\r\nHost: {host}:34301\r\n"
               f"Content-Length: {len(payload)}\r\nConnection: close\r\n\r\n").encode() + payload
    started = time.monotonic()
    response = subprocess.run(["adb", "shell", "-T", "toybox", "nc", "-w", "5", "-W", "12", host, "34301"],
                              input=request, capture_output=True, timeout=25)
    headers, _, body = response.stdout.partition(b"\r\n\r\n")
    if (response.returncode != 0 or not re.match(rb"HTTP/1\.[01] 200\b", headers) or
            body != hashlib.sha256(payload).digest() * 32768):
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


def owner_loopback_profile(link):
    # Reuse the pinned XHTTP peer. Only the fallback redispatches.
    # Both possible payload paths end at the same VLESS proxy.
    profile = owner_detour_profile(link)
    profile["outbounds"].append({"tag": "reserve-loop", "protocol": "loopback",
                                 "settings": {"inboundTag": "reserve-in"}})
    profile["routing"] = {
        "domainStrategy": "AsIs",
        "balancers": [{"tag": "primary", "selector": ["proxy"],
                       "strategy": {"type": "roundRobin"}, "fallbackTag": "reserve-loop"}],
        "rules": [
            {"type": "field", "inboundTag": ["reserve-in"], "network": "tcp,udp", "outboundTag": "proxy"},
            {"type": "field", "network": "tcp,udp", "balancerTag": "primary"},
        ],
    }
    profile["burstObservatory"] = {"subjectSelector": ["proxy"], "pingConfig": {
        "destination": "http://198.18.0.1:34301/Observe", "interval": "10s",
        "timeout": "2s", "sampling": 1, "httpMethod": "GET"}}
    return profile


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
            print("Signed baseline status=degraded sameProfile=true real_TUN=true", flush=True)
            return since, ref
        time.sleep(1)
    raise AssertionError("Signed baseline must reproduce the verified detour regression on exactly the imported profile")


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
beta_082 = STANDALONE and Path("signed/source-commit.txt").read_text().strip() == "4918afe0e7bd1bf9b587f51059eea6b872b71043"
if beta_082:
    assert beta_upgrade and Path("beta-base/source-commit.txt").read_text().strip() == "9cd1cdbd082c2bf1e3a371dfe02098e2b9b432d8"
    with Path("previous-beta.apk").open("rb") as previous_signed:
        assert hashlib.file_digest(previous_signed, "sha256").hexdigest() == "0c589acdf84eea3ba8a5f17d089892b327d678068b93a1eaede69e181254c892"
    detour = owner_loopback_profile(fixture)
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

adb("shell", "appops", "set", PKG, "ACTIVATE_VPN", "allow")
if beta_upgrade:
    profiles = [fixture + "#" + label for label in ("PersonalUpgrade", "SwitchPeer")]
    if beta_081 or beta_082:
        # Import the exact detour once on the original signed installation;
        # it must survive in-place replacement rather than be re-imported.
        profiles.append(detour)
    adb("shell", shlex.join(["am", "start", "-W", "-n", ACTIVITY, "-a", "android.intent.action.SEND",
                             "-t", "text/plain", "--es", "android.intent.extra.TEXT", json.dumps(profiles)]))
else:
    adb("shell", shlex.join(["am", "start", "-W", "-n", ACTIVITY, "-a", "android.intent.action.VIEW",
                             "-d", fixture + "#PersonalUpgrade"]))
ui("PersonalUpgrade")
ui("Подключить VPN", click=True)
ui("Подключено")
before = active()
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
if beta_082:
    assert target_code == 109 and baseline == (108, "0.3.81")
if beta_081 or beta_082:
    before_detour_identity = same_install_identity(PKG)
    old_detour = signed_old_detour(before, detour)
    ui("Выбрать сервер PersonalUpgrade", scroll=True, click=True)
    before = active((old_detour[0], hashlib.sha256((fixture + "#PersonalUpgrade").encode()).hexdigest()))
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
    assert same_install_identity(PKG) == before_detour_identity, "Private .81 installation identity changed"
    print("BETA_081_SIGNED_IDENTITY same_UID=true same_firstInstallTime=true", flush=True)
if beta_082:
    assert (code, version) == (109, "0.3.82")
    assert same_install_identity(PKG) == before_detour_identity, "Private .82 installation identity changed"
    print("BETA_082_SIGNED_IDENTITY same_UID=true same_firstInstallTime=true", flush=True)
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
diagnostic_versions = {\n    "4918afe0e7bd1bf9b587f51059eea6b872b71043": (109, "0.3.82"),
    "5c6f66e49f6f57270c6541c8f4f8973acf365007": (105, "0.3.78"),
    "b6ce5c59c9d8c743cc85eab4effb359bf9d1a79f": (106, "0.3.79"),
    "b486739fe65b072eff43264fc99c823c12683592": (107, "0.3.80"),
    "9cd1cdbd082c2bf1e3a371dfe02098e2b9b432d8": (108, "0.3.81"),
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
    print("BETA_DIAGNOSTICS profile HTTPS 204 responses:", match[1], flush=True)
    adb("shell", "input", "keyevent", "KEYCODE_BACK")
    ui("Пинг серверов", scroll=True)
    ui("Вкладка Главная", click=True)
    ui("Подключено")
    assert active() == resumed, "Network check changed the active VPN session"
    print("BETA_DIAGNOSTICS verified profile-only action, return, same session and TUN transfer", flush=True)
if beta_upgrade:
    switched = timed_switches(version, resumed)
    if beta_081 or beta_082:
        # Select the identical old imported detour, now strictly confirmed.
        ui("Выбрать сервер OwnerDetour", scroll=True, click=True)
        corrected = active((switched[0], old_detour[1]))
        adb("shell", "input", "swipe", "540", "600", "540", "1680", "350")
        ui("Подключено")
        assert same_install_identity(PKG) == before_detour_identity
        assert corrected[1] == old_detour[1]
        label = "BETA_082_SIGNED_LOOPBACK_AB" if beta_082 else "BETA_081_SIGNED_DETOUR_AB"
        print(label, "oldDegraded=true newConnected=true sameProfile=true tx=1048576 rx=1048576", flush=True)
ui("Отключить VPN", click=True)
ui("Отключено")
for _ in range(20):
    if stopped():
        break
    time.sleep(.5)
else:
    raise AssertionError("Explicit UI disconnect did not persist")

# A same-version package replacement also sends MY_PACKAGE_REPLACED.
adb("shell", "input", "keyevent", "KEYCODE_HOME")
install("signed/Phantom.apk", "-r")
assert installed() == (code, version)
for _ in range(15):
    time.sleep(1)
    assert stopped(), "Package replacement reactivated a manually stopped VPN"
adb("shell", "am", "start", "-W", "-n", ACTIVITY)
ui("Отключено")
assert stopped(), "Opening the app reactivated a manually stopped VPN"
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
