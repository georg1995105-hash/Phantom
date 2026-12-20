#!/usr/bin/env python3
"""Exercise the shipped 0.3.71 updater on a fresh, offline API 33 CI emulator.

Only the original stable APK is installed using ADB. The app must fetch metadata
and the delta over HTTPS, reconstruct the exact signed candidate and invoke the
system installer. No public release, production traffic or APK modifications.
The test TLS root exists only in this throwaway AVD's writable system overlay.
No full APK endpoint is served, so a failed delta cannot silently pass.
"""
import argparse
import base64
import contextlib
import hashlib
import http.server
import json
import os
from pathlib import Path
import re
import shlex
import shutil
import ssl
import subprocess
import tempfile
import threading
import time

from build_apk_delta import make_patch
import ci_ota_install as ota
from ci_device_ready import wait_ready
from ci_ota_install import adb, PACKAGE, ACTIVITY
from ci_prepare_ota_proof import REPO, digest, version

BASE = ("0.3.71", 98, "d24ee2ecb8622e30af6fc0273e0b6261016aff2a61683a2cedcfb8166093a535")
RELEASES = f"/{REPO}/releases"
METADATA = RELEASES + "/latest/download/phantom-ota-metadata.json"
PROVIDERS = {"one.test": ("FirstPlan", "EastNode", 443),
             "two.test": ("SecondPlan", "WestNode", 8443)}
HOSTS = ["github.com", "api.github.com", *PROVIDERS]


def certificates(root):
    # One-use local test PKI. Neither key leaves the runner's temp directory.
    def openssl(*args):
        return subprocess.check_output(["openssl", *args], cwd=root, text=True,
                                       stderr=subprocess.DEVNULL).strip()
    openssl("req", "-new", "-x509", "-nodes", "-newkey", "rsa:2048", "-days", "1",
            "-subj", "/CN=Phantom offline OTA fixture", "-keyout", "ca.key", "-out", "ca.pem",
            "-addext", "basicConstraints=critical,CA:TRUE,pathlen:0",
            "-addext", "keyUsage=critical,keyCertSign,cRLSign")
    openssl("req", "-new", "-nodes", "-newkey", "rsa:2048", "-subj", "/CN=Offline fixture",
            "-keyout", "server.key", "-out", "server.csr")
    (root / "extensions").write_text("basicConstraints=CA:FALSE\nextendedKeyUsage=serverAuth\n"
                                     "subjectAltName=" + ",".join("DNS:" + h for h in HOSTS) + "\n")
    openssl("x509", "-req", "-in", "server.csr", "-days", "1", "-CA", "ca.pem",
            "-CAkey", "ca.key", "-CAcreateserial", "-extfile", "extensions", "-out", "server.pem")
    return openssl("x509", "-in", "ca.pem", "-subject_hash_old", "-noout") + ".0"


def release(info, patch):
    tag = "v" + info["version"]

    def asset(name, sha, size):
        return {"name": name, "digest": "sha256:" + sha, "size": size, "state": "uploaded",
                "browser_download_url": f"https://github.com{RELEASES}/download/{tag}/{name}"}

    return {"draft": False, "prerelease": False, "tag_name": tag,
            "assets": [asset("phantom-universal-release.apk", info["sha256"], info["bytes"]),
                       asset(patch.name, digest(patch), patch.stat().st_size)]}


@contextlib.contextmanager
def local_server(root, data, patch):
    enabled = threading.Event()
    fetched = []
    patch_url = data["assets"][1]["browser_download_url"].removeprefix("https://github.com")

    class Handler(http.server.BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass  # Never persist request headers, device identifiers or paths.

        def do_GET(self):
            host = self.headers.get("Host", "")
            title = None
            if host in PROVIDERS and self.path == "/json":
                title, node, port = PROVIDERS[host]
                body = f"vless://00000000-0000-4000-8000-000000000001@192.0.2.1:{port}#{node}".encode()
                response = title
            elif host == "github.com" and self.path == METADATA:
                candidate_available = enabled.is_set()
                body = json.dumps(data if candidate_available else
                                  dict(data, tag_name="v" + BASE[0], assets=[])).encode()
                response = "metadata" if candidate_available else "baseline-metadata"
            elif host == "github.com" and self.path == patch_url and enabled.is_set():
                body = patch
            else:
                if host in ("github.com", "api.github.com"):
                    fetched.append("REST fallback rejected" if host == "api.github.com" else "unexpected GitHub request")
                self.send_error(404)
                return
            self.send_response(200)
            if title:
                self.send_header("profile-title", title)
            self.send_header("Content-Length", str(patch.stat().st_size if body is patch else len(body)))
            self.send_header("Cache-Control", "no-store")
            # The fixture closes each response; OkHttp's manual check shares the startup connection pool.
            self.send_header("Connection", "close")
            self.end_headers()
            if body is patch:
                with patch.open("rb") as source:
                    shutil.copyfileobj(source, self.wfile)
                fetched.append("delta")
            else:
                self.wfile.write(body)
                fetched.append(response)

    tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    tls.load_cert_chain(root / "server.pem", root / "server.key")
    with http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
        server.socket = tls.wrap_socket(server.socket, server_side=True)
        worker = threading.Thread(target=server.serve_forever, daemon=True)
        worker.start()
        try:
            yield server.server_port, enabled, fetched
        finally:
            server.shutdown()
            worker.join()


def route_devices():
    """Enumerate defaults; Android netd's verified dummy blackhole is not egress."""
    routes = {
        family: adb("shell", "ip", family, "route", "show", "table", "all")
        for family in ("-4", "-6")
    }
    external, dummy_defaults = set(), 0
    is_dummy = None
    for lines in routes.values():
        for line in lines.splitlines():
            if not re.match(r"^default\s", line):
                continue
            matches = re.findall(r"(?:^|\s)dev\s+(\S+)(?=\s|$)", line)
            if matches == ["dummy0"] and not {"via", "nexthop"}.intersection(line.split()):
                if is_dummy is None:
                    # Query the kernel's interface-kind filter, not its name alone.
                    devices = adb("shell", "ip", "-o", "link", "show", "type", "dummy")
                    is_dummy = bool(re.search(r"(?m)^\d+:\s+dummy0(?:@[^: ]+)?(?=:)", devices))
                if is_dummy:
                    dummy_defaults += 1
                    continue
            assert matches, "Unknown default-route layout; cannot isolate this test AVD"
            for device in matches:
                assert re.fullmatch(r"[a-zA-Z0-9._-]{1,15}", device), "Malformed AVD route interface"
                external.add(device)
    return external, dummy_defaults


def require_offline(wait=0):
    deadline = time.monotonic() + wait
    while True:
        external, dummy_defaults = route_devices()
        if not external:
            print("Isolated AVD has no external default routes; verified dummy blackhole routes:", dummy_defaults, flush=True)
            return
        assert time.monotonic() < deadline, "External route on test AVD: " + ", ".join(sorted(external))
        time.sleep(.25)


def isolate_fixture_routes():
    """Only invoked after the original CI/root/fresh-AVD checks and radio shutdown."""
    devices, dummy_defaults = route_devices()
    for device in sorted(devices):
        assert re.fullmatch(r"(?:eth|wlan|rmnet(?:_data)?|wwan|usb)[0-9]+", device), (
            "Unexpected default route interface on disposable AVD: " + device)
        adb("shell", "ip", "link", "set", "dev", device, "down")
    print("AVD isolation: disabled external interfaces", sorted(devices),
          "verified dummy blackhole routes retained", dummy_defaults, flush=True)


def prepare_avd(receipt, evidence):
    # Refuse non-CI devices, non-disposable images and previously populated AVDs.
    assert os.environ.get("GITHUB_ACTIONS") == "true" and os.environ.get("RUNNER_ENVIRONMENT") == "github-hosted"
    assert os.environ.get("GITHUB_REPOSITORY") == REPO
    serial = adb("get-serialno")
    assert serial.startswith("emulator-")
    assert adb("shell", "getprop", "ro.kernel.qemu") == "1"
    assert adb("shell", "getprop", "ro.build.version.sdk") == "33"
    assert ota.installed() is None
    ota.require_root(receipt)
    # The disposable system overlay may need a boot before it can be mounted.
    remount = adb("remount")
    print(remount, flush=True)
    if "Now reboot your device for settings to take effect" in remount:
        adb("reboot")
        adb("wait-for-device", timeout=90)
        wait_ready(evidence)
        assert adb("get-serialno") == serial and ota.installed() is None
        ota.require_root(receipt)
        remount = adb("remount")
        print(remount, flush=True)
    assert "Now reboot your device" not in remount, "The test AVD remount still needs a reboot"
    adb("shell", "test", "-w", "/system/etc/hosts")
    adb("shell", "test", "-w", "/system/etc/security/cacerts")

    ota.network(False)
    adb("shell", "wm", "dismiss-keyguard")
    isolate_fixture_routes()
    require_offline(wait=20)
    ota.device_form_factor("phone")


@contextlib.contextmanager
def offline_fixture(root, data, patch):
    cert_name = certificates(root)
    assert re.fullmatch(r"[a-f0-9]{8}\.0", cert_name)
    cert = "/system/etc/security/cacerts/" + cert_name
    hosts = "/system/etc/hosts"
    adb("shell", "test", "!", "-e", cert)
    adb("pull", hosts, str(root / "original"))
    entries = "\n" + "".join(f"127.0.0.1 {host}\n" for host in HOSTS)
    (root / "hosts").write_bytes((root / "original").read_bytes() + entries.encode())
    with local_server(root, data, patch) as (port, enabled, fetched):
        adb("reverse", "tcp:443", f"tcp:{port}")
        try:
            adb("push", str(root / "hosts"), hosts)
            adb("push", str(root / "ca.pem"), cert)
            adb("shell", "chmod", "644", hosts, cert)
            adb("shell", "restorecon", hosts, cert)
            require_offline()
            for host in HOSTS:
                resolution = adb("shell", "ping", "-n", "-c", "1", "-W", "1", host)
                assert "(127.0.0.1)" in resolution.splitlines()[0], f"{host} must resolve to the fixture loopback"
            yield enabled, fetched
            require_offline()
        finally:
            adb("reverse", "--remove", "tcp:443")
            adb("shell", "rm", "-f", cert)
            adb("push", str(root / "original"), hosts)
            adb("shell", "chmod", "644", hosts)
            adb("shell", "restorecon", hosts)


def snapshot():
    prefs = ota.read_prefs("phantom_data")
    assert prefs["subscriptions"].startswith("encrypted:")
    # Home creates a third identity for its account page. Check these two
    # specific HTTPS origins independently, not the total number of IDs.
    providers = {}
    for host in PROVIDERS:
        origin = hashlib.sha256(f"https://{host}:443".encode()).digest()
        key = "provider_hwid_" + base64.urlsafe_b64encode(origin).decode().rstrip("=")
        providers[host] = prefs[key]
    assert len(set(providers.values())) == 2 and all(providers.values())
    chosen = ota.selection()
    assert chosen["theme"] == "LIGHT"
    assert chosen["favorite_servers"] == [chosen["selected_subscription_id"] + ":" + chosen["selected_server_id"]]
    return ota.installed_app_uid(), chosen, providers, prefs["subscriptions"], prefs.get("subscription_picks")


def seed(ui):
    for host, (title, node, _) in PROVIDERS.items():
        adb("shell", shlex.join(["am", "start", "-W", "-n", ACTIVITY,
                                  "-a", "android.intent.action.VIEW", "-d", f"https://{host}/json"]))
        ui.wait("Вкладка Главная")
        ui.scroll_to("Обновить подписку " + title)
        if title == "FirstPlan":
            ui.scroll_to("Выбрать сервер " + node)
            ui.tap("Свернуть подписку " + title)
            first_id = ota.read_prefs("phantom_preferences")["selected_subscription_id"]
    ui.tap("Раскрыть подписку SecondPlan")
    ui.tap_node(ui.scroll_to("Выбрать сервер WestNode"))
    ui.tap_node(ui.scroll_to("В избранное"))
    ui.wait("Убрать из избранного")
    ui.tap("Вкладка Настройки")
    ui.tap("Тема оформления")
    ui.tap_node(ui.scroll_to("Светлая"))
    adb("shell", "input", "keyevent", "KEYCODE_BACK")
    ui.wait("Светлая")
    ui.tap_node(ui.scroll_to("О приложении"))
    state = snapshot()
    assert state[1]["selected_subscription_id"] != first_id
    return state


def exercise(ui, target, receipt, data, enabled, fetched):
    before = seed(ui)
    assert all(title in fetched for title, _, _ in PROVIDERS.values())
    print("Imported two HTTPS subscriptions, selected the second server, set favorite and light theme", flush=True)
    assert "baseline-metadata" in fetched, "Startup check did not reach the stable metadata fixture"
    adb("shell", "appops", "set", PACKAGE, "REQUEST_INSTALL_PACKAGES", "deny")
    receipt["install_source"] = PACKAGE
    label = "Проверить обновление приложения"
    ui.scroll_to(label)
    tree = ui.tree()
    parents = {child: parent for parent in tree.iter() for child in parent}
    action = ui.named(tree, label, {PACKAGE})
    assert action is not None, "Missing update-check action in About"
    while action.get("clickable") != "true" and action in parents:
        action = parents[action]
    assert action.get("clickable") == "true" and action.get("package") == PACKAGE
    enabled.set()
    ui.tap_node(action)
    deadline = time.monotonic() + 35
    while time.monotonic() < deadline:
        tree = ui.tree()
        if ui.named(tree, "Обновление Phantom", {PACKAGE}) is not None:
            break
        if ui.named(tree, "Установлена актуальная версия", {PACKAGE}) is not None:
            raise AssertionError("Manual check treated the available candidate as the installed release")
        if ui.named(tree, "Скачать APK", {PACKAGE}) is not None:
            messages = [node.get("text", "") for node in tree.iter("node") if node.get("package") == PACKAGE]
            errors = [message for message in messages if message.startswith((
                "Ошибка", "Не удалось", "Нет доступа", "GitHub временно", "Сервис обновлений",
                "Проверка обновлений:", "Сервер не ответил", "Доступна версия"))]
            raise AssertionError("Manual OTA check failed: " + (" / ".join(errors) or "APK recovery action displayed"))
    else:
        ui.capture("no-update-offer", tree)
        raise AssertionError("Manual check did not display the update offer")
    ui.wait("Версия " + target["version"])
    assert "metadata" in fetched and "delta" not in fetched
    receipt["operation_started"] = ui.tap("Обновить")
    ota.wait_unknown_source(ui, time.monotonic() + 180, receipt)
    assert fetched.count("delta") == 1
    ota.verify_prepared_ota(target, data["assets"][1], receipt, patch_removed_after_success=True)
    ota.grant_source_and_return(ui, receipt)
    ota.finish_system_install(ui, target, receipt)
    adb("shell", "am", "force-stop", PACKAGE)
    adb("shell", "am", "start", "-W", "-n", ACTIVITY)
    ui.tap("Вкладка Главная")
    for title, node, _ in PROVIDERS.values():
        ui.scroll_to("Обновить подписку " + title)
        expand = ui.named(ui.tree(), "Раскрыть подписку " + title)
        if expand is not None:
            ui.tap_node(expand)
        ui.scroll_to("Выбрать сервер " + node)
        if title == "FirstPlan":
            ui.tap("Свернуть подписку " + title)
    ui.scroll_to("Убрать из избранного")
    ui.tap("Вкладка Настройки")
    ui.wait("Светлая")
    assert before == snapshot(), "Subscription bytes, provider bindings, selection, favorite, theme or UID changed"
    receipt["retained_two_https_subscriptions_and_settings"] = True


def main():
    if not __debug__:
        raise RuntimeError("Assertions required")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--previous", required=True, type=Path)
    parser.add_argument("--target", required=True, type=Path)
    parser.add_argument("--target-sha256", required=True)
    args = parser.parse_args()
    sdk = Path(os.environ["ANDROID_HOME"]) / "build-tools/35.0.0"
    previous, target = (ota.apk_info(apk, sdk) for apk in (args.previous, args.target))
    assert (previous["version"], previous["version_code"], previous["sha256"]) == BASE
    assert target["sha256"] == args.target_sha256 and target["version_code"] > BASE[1]
    assert re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", target["version"])
    assert version(target["version"]) > version(BASE[0])
    receipt = {"baseline": previous, "target": target, "scope": "offline emulator HTTPS delta, Android installer"}
    with tempfile.TemporaryDirectory() as temp:
        root = Path(temp)
        patch = root / f"phantom-delta-from-v{BASE[0]}.apkdelta"
        assert make_patch(str(args.previous), str(args.target), str(patch))
        data = release(target, patch)
        prepare_avd(receipt, root)
        ui = ota.Ui(root / "screens")
        with offline_fixture(root, data, patch) as (enabled, fetched):
            ota.stage_previous(args.previous, previous, receipt)
            try:
                exercise(ui, target, receipt, data, enabled, fetched)
            except Exception:
                print("Fixture responses:", fetched, flush=True)
                with contextlib.suppress(Exception):
                    windows = {n.get("package") for n in ui.tree().iter("node")}
                    print("Foreground packages:", windows, flush=True)
                raise
    print("STABLE_OTA_PASS", json.dumps(receipt, sort_keys=True), flush=True)


if __name__ == "__main__":
    main()
