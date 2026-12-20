#!/usr/bin/env python3
"""Verify replacement of the official app through Files on a clean CI emulator."""

import argparse
import base64
from contextlib import contextmanager, ExitStack, suppress
import hashlib
import http.server
import json
import os
from pathlib import Path
import shlex
import tempfile
import threading
import time

from build_apk_delta import make_patch
import ci_ota_install as ota
from ci_ota_install import ACTIVITY, PACKAGE, adb
from ci_prepare_ota_proof import REPO, digest

BASELINE = ("0.3.71", 98, "d24ee2ecb8622e30af6fc0273e0b6261016aff2a61683a2cedcfb8166093a535")
PROFILES = (("FirstPlan", "EastNode", 443), ("SecondPlan", "WestNode", 8443))


@contextmanager
def subscription(title, node, endpoint_port):
    body = f"vless://00000000-0000-4000-8000-000000000001@192.0.2.1:{endpoint_port}#{node}".encode()

    class Handler(http.server.BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def do_GET(self):
            if self.path != "/subscription":
                self.send_error(404)
                return
            self.send_response(200)
            self.send_header("profile-title", title)
            self.send_header("Content-Type", "text/plain")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

    with http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
        port = f"tcp:{server.server_port}"
        worker = threading.Thread(target=server.serve_forever)
        worker.start()
        try:
            adb("reverse", port, port)
            try:
                yield f"http://127.0.0.1:{server.server_port}"
            finally:
                adb("reverse", "--remove", port)
        finally:
            server.shutdown()
            worker.join()


def open_phantom(*intent):
    adb("shell", shlex.join(["am", "start", "-W", "-n", ACTIVITY, *intent]))


def seed(ui, origins):
    for (title, node, _), origin in zip(PROFILES, origins):
        open_phantom("-a", "android.intent.action.VIEW", "-d", origin + "/subscription")
        ui.wait("Вкладка Главная", packages={PACKAGE})
        ui.scroll_to("Обновить подписку " + title)
        ensure_expanded(ui, title)
        ui.scroll_to("Выбрать сервер " + node)
        if title == "FirstPlan":
            ui.tap("Свернуть подписку " + title)
    ui.tap_node(ui.scroll_to("Выбрать сервер WestNode"))
    ui.tap_node(ui.scroll_to("В избранное"))
    ui.wait("Убрать из избранного", packages={PACKAGE})
    ui.tap("Вкладка Настройки")
    ui.tap("Тема оформления")
    ui.tap_node(ui.scroll_to("Светлая"))
    adb("shell", "input", "keyevent", "KEYCODE_BACK")
    ui.wait("Светлая", packages={PACKAGE})


def ensure_expanded(ui, title):
    collapsed = ota.Ui.named(ui.tree(), "Раскрыть подписку " + title, {PACKAGE})
    if collapsed is not None:
        ui.tap_node(collapsed)


def snapshot(origins):
    data = ota.read_prefs("phantom_data")
    subscriptions = data["subscriptions"]
    assert subscriptions.startswith("encrypted:")
    providers = []
    for origin in origins:
        hashed = hashlib.sha256(origin.encode()).digest()
        key = "provider_hwid_" + base64.urlsafe_b64encode(hashed).decode().rstrip("=")
        providers.append(data[key])
    assert all(providers) and len(set(providers)) == len(origins)
    chosen = ota.selection()
    assert chosen["theme"] == "LIGHT"
    assert chosen["favorite_servers"] == [chosen["selected_subscription_id"] + ":" + chosen["selected_server_id"]]
    return ota.installed_app_uid(), subscriptions, providers, chosen, data.get("subscription_picks")


def install_from_files(ui, apk, target, receipt):
    intent = ota.files_directory_intent()
    resolved = adb("shell", "cmd", "package", "resolve-activity", "--brief", *intent).splitlines()
    assert resolved and resolved[-1].partition("/")[0] in ota.FILES_PACKAGES, "Android Files is unavailable"
    name = "Phantom-test-update.apk"
    destination = "/sdcard/Download/" + name
    adb("push", str(apk), destination, timeout=180)
    assert adb("shell", "sha256sum", destination).split()[0] == target["sha256"]
    adb("shell", "am", "start", "-W", *intent)
    entry = ui.wait(name, packages=ota.FILES_PACKAGES)
    source = entry.get("package")
    adb("shell", "appops", "set", source, "REQUEST_INSTALL_PACKAGES", "deny")
    receipt["install_source"] = source
    # Open Android's per-source consent page directly. Files variants differ
    # in whether tapping a blocked APK opens that page or shows an interstitial.
    adb("shell", "am", "start", "-W", "-a", "android.settings.MANAGE_UNKNOWN_APP_SOURCES",
        "-d", "package:" + source)
    deadline = time.monotonic() + 30
    while True:
        consent = ota.source_switch(ui.tree(), source)
        if consent is not None:
            break
        assert time.monotonic() < deadline, "Android did not show the Files install-source setting"
        time.sleep(.3)
    assert consent.get("checked") == "false" and consent.get("enabled") == "true"
    ui.tap_node(consent)
    deadline = time.monotonic() + 15
    while True:
        consent = ota.source_switch(ui.tree(), source)
        if consent is not None and consent.get("checked") == "true":
            break
        assert time.monotonic() < deadline, "Android did not apply the Files install-source setting"
        time.sleep(.3)
    ota.verify_install_source_permission(ui, receipt)
    adb("shell", "am", "start", "-W", *intent)
    receipt["permission_return_at"] = time.monotonic()
    entry = ui.wait(name, packages={source})
    receipt["operation_started"] = ui.tap_node(entry)
    ota.finish_system_install(ui, target, receipt)
    assert receipt["system_confirmation_required"]


def verify_ui(ui):
    adb("shell", "am", "force-stop", PACKAGE)
    open_phantom()
    ui.tap("Вкладка Главная")
    for title, node, _ in PROFILES:
        ui.scroll_to("Обновить подписку " + title)
        ensure_expanded(ui, title)
        ui.scroll_to("Выбрать сервер " + node)
        if title == "FirstPlan":
            ui.tap("Свернуть подписку " + title)
    ui.scroll_to("Убрать из избранного")
    ui.tap("Вкладка Настройки")
    ui.wait("Светлая", packages={PACKAGE})


def main():
    if not __debug__:
        raise RuntimeError("Checks must not be disabled")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--previous", required=True, type=Path)
    parser.add_argument("--target", required=True, type=Path)
    parser.add_argument("--target-sha256", required=True)
    args = parser.parse_args()
    assert os.environ.get("GITHUB_REPOSITORY") == REPO
    assert os.environ.get("GITHUB_ACTIONS") == "true" and os.environ.get("RUNNER_ENVIRONMENT") == "github-hosted"
    assert adb("get-serialno").startswith("emulator-") and adb("shell", "getprop", "ro.kernel.qemu") == "1"
    assert ota.installed() is None
    sdk = Path(os.environ["ANDROID_HOME"]) / "build-tools/35.0.0"
    previous, target = (ota.apk_info(apk, sdk) for apk in (args.previous, args.target))
    assert (previous["version"], previous["version_code"], previous["sha256"]) == BASELINE
    assert target["sha256"] == args.target_sha256 and target["version_code"] > previous["version_code"]
    receipt = {"baseline": previous, "target": target, "scope": "local delta proof and signed Android Files upgrade"}
    with tempfile.TemporaryDirectory() as work, ExitStack() as fixtures:
        directory = Path(work)
        patch = directory / "candidate.apkdelta"
        assert make_patch(str(args.previous), str(args.target), str(patch))
        receipt["verified_delta_sha256"] = digest(patch)
        ota.require_root(receipt)
        ota.device_form_factor("phone")
        ota.stage_previous(args.previous, previous, receipt)
        origins = [fixtures.enter_context(subscription(*profile)) for profile in PROFILES]
        ui = ota.Ui(directory / "screens")
        seed(ui, origins)
        before = snapshot(origins)
        print("Two loopback URL subscriptions, selected server, favorite and theme seeded", flush=True)
        try:
            install_from_files(ui, args.target, target, receipt)
            verify_ui(ui)
            assert snapshot(origins) == before, "Updating changed the app UID, subscription data, provider IDs or settings"
        except Exception:
            with suppress(Exception):
                packages = sorted({item.get("package") for item in ui.tree().iter("node") if item.get("package")})
                print("Foreground packages:", packages, flush=True)
            print("Installed release:", ota.installed(), flush=True)
            raise
        receipt["retained_subscriptions_and_settings"] = True
    print("SIGNED_INSTALL_PASS", json.dumps(receipt, sort_keys=True), flush=True)


if __name__ == "__main__":
    main()
