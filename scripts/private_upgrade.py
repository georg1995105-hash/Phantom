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


def fixture_selection_suffix(raw):
    # SubscriptionParser.parseLink hashes the exact Java UTF-16 code units.
    value = 0
    units = raw.encode("utf-16-be")
    for offset in range(0, len(units), 2):
        value = (31 * value + int.from_bytes(units[offset:offset + 2], "big")) & 0xFFFFFFFF
    signed = value if value < 0x80000000 else value - 0x100000000
    return f"-{signed}"


def switch_observation(state, tun, previous, expected_selection):
    since = int(state.get("vpn_connected_since_elapsed") or 0)
    profile = state.get("vpn_last_profile_ref")
    same = previous is not None and profile == previous[1]
    selection = state.get("selected_server_id") or ""
    selected = selection.startswith("vless-") and selection.endswith(expected_selection)
    status = state.get("vpn_status", "unavailable")
    if status not in {"connected", "degraded", "starting", "error", "disconnected"}:
        status = "other"
    return (selected, same, previous is not None and since > previous[0], tun, status)


def report_switch_timeout(history):
    if not history:
        summary = "VPN state unavailable"
    elif not any(ob[0] for ob in history):
        summary = "Selected fixture was not observed in persistent UI selection"
    elif not any(ob[1] for ob in history):
        summary = "Selection persisted, but the service never recorded the requested profile"
    elif not any(ob[1] and ob[2] for ob in history):
        summary = "Requested profile recorded, but the VPN startup clock did not advance"
    else:
        summary = "New profile startup recorded, but the connected TUN state was not observed"
    print(f"XHTTP SWITCH DIAGNOSTICS {summary}; ordered states {history[-12:]}", flush=True)

def active(previous=None, expected_selection=None):
    history = []
    deadline = time.monotonic() + 65
    while time.monotonic() < deadline:
        state, tun = snapshot()
        since = int(state.get("vpn_connected_since_elapsed") or 0)
        profile = state.get("vpn_last_profile_ref")
        if expected_selection is not None:
            observation = switch_observation(state, tun, previous, expected_selection)
            if not history or observation != history[-1]:
                history.append(observation)
        if (tun and state.get("vpn_status") == "connected" and profile and since > 0
                and (previous is None or (since > previous[0] and profile == previous[1]))):
            assert adb("shell", "id", "-u").strip() == "2000"
            verify_tun_transfer()
            return since, profile
        time.sleep(1)
    if expected_selection is not None:
        report_switch_timeout(history)
    raise AssertionError("Expected a fresh TUN connection with the selected XHTTP profile")


def timed_switches(version, previous, pairs=2):
    # One local XHTTP peer, two named profiles. Remove country RTT from the comparison.
    # This measures input dispatch through native startup, separately from HTTPS verification.
    for number, name in enumerate(("SwitchPeer", "PersonalUpgrade") * pairs, 1):
        print(f"XHTTP SWITCH BEGIN {version} #{number} -> {name}", flush=True)
        expected = hashlib.sha256((fixture + "#" + name).encode()).hexdigest()
        assert previous[1] != expected
        began, retired = ui("Выбрать сервер " + name, timed=True, scroll=True)
        previous = active((previous[0], expected), fixture_selection_suffix(fixture + "#" + name))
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
stable_switches = not STANDALONE and os.environ.get("PROOF_STABLE_XHTTP_MANUAL") == "true"
exercise_manual_switches = beta_upgrade or stable_switches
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
if exercise_manual_switches:
    profiles = [fixture + "#" + label for label in ("PersonalUpgrade", "SwitchPeer")]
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
if exercise_manual_switches:
    before = timed_switches(baseline[1], before)
adb("shell", "input", "keyevent", "KEYCODE_HOME")
install("signed/Phantom.apk", "-r")
code, version = installed()
assert code == target_code
assert version == re.search(r'versionName = "([^"]+)"', gradle)[1]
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
if test_migration:
    assert snapshot()[0].get("beta_apk_updates", "false") == "false", "Legacy beta opt-in survived upgrade"
    print("Legacy beta preference cleared after upgrade", flush=True)
if exercise_manual_switches:
    timed_switches(version, resumed, pairs=4 if stable_switches else 2)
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
