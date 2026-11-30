#!/usr/bin/env python3
"""Exercise the unchanged signed APK through real Android installation UI.

Only disposable, rooted CI emulators are accepted. `published` uses the real
GitHub release check/download/delta, then grants Android's per-source install
permission and returns with Back. `resume-fixture` seeds only an already
downloaded, persisted operation; it does NOT prove network/delta delivery.
`fresh-full` downloads the public full APK on the host and opens that exact file
in Android Files, including the ordinary source permission and installer UI.
No HTTPS interception, app test hooks, private-key signing or version bypasses.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import subprocess
import tempfile
import time
import urllib.request
import xml.etree.ElementTree as ET
import zipfile

from ci_prepare_ota_proof import OFFICIAL_CERT, REPO, certificate, digest, download

PACKAGE = "xyz.wraithnet.phantom"
ACTIVITY = PACKAGE + "/.MainActivity"
APP_DATA = "/data/user/0/" + PACKAGE
OFFICIAL_ABIS = {"arm64-v8a", "armeabi-v7a", "x86", "x86_64"}
INSTALLERS = {"com.android.packageinstaller", "com.google.android.packageinstaller",
              "com.android.permissioncontroller", "com.google.android.permissioncontroller"}
FIXTURE_NAME = "OtaKeepCheck"


def command(*args, timeout=90):
    try:
        return subprocess.check_output(args, text=True, stderr=subprocess.STDOUT,
                                       timeout=timeout).strip()
    except subprocess.CalledProcessError as error:
        # All commands in this disposable scenario use public APKs or reserved
        # synthetic profiles. Preserve the concrete installer/storage failure.
        print(error.output, flush=True)
        raise


def adb(*args, timeout=90):
    return command("adb", *args, timeout=timeout)


def installed():
    text = adb("shell", "dumpsys", "package", PACKAGE)
    version = re.search(r"\bversionName=(\S+)", text)
    code = re.search(r"\bversionCode=(\d+)", text)
    return (version.group(1), int(code.group(1))) if version and code else None


def apk_info(path, sdk):
    assert certificate(path, sdk) == OFFICIAL_CERT, "APK is not officially signed"
    badging = command(str(sdk / "aapt"), "dump", "badging", str(path))
    version = re.search(r"\bversionName='([^']+)'", badging).group(1)
    code = int(re.search(r"\bversionCode='(\d+)'", badging).group(1))
    with zipfile.ZipFile(path) as archive:
        abis = {name.split("/")[1] for name in archive.namelist()
                if name.startswith("lib/") and name.endswith(".so")}
    assert abis == OFFICIAL_ABIS, "The official universal APK must contain all four ABIs"
    return {"version": version, "version_code": code, "sha256": digest(path),
            "bytes": path.stat().st_size, "certificate_sha256": OFFICIAL_CERT,
            "abis": sorted(abis)}


def public_release(tag="latest"):
    endpoint = "latest" if tag == "latest" else "tags/" + tag
    request = urllib.request.Request(
        f"https://api.github.com/repos/{REPO}/releases/{endpoint}",
        headers={"Accept": "application/vnd.github+json", "User-Agent": "Phantom-CI-UI-OTA"})
    with urllib.request.urlopen(request, timeout=30) as response:
        raw = response.read(2 * 1024 * 1024 + 1)
    assert len(raw) <= 2 * 1024 * 1024
    release = json.loads(raw)
    assert not release["draft"] and not release["prerelease"]
    assert re.fullmatch(r"v[0-9]+\.[0-9]+\.[0-9]+", release["tag_name"])
    return release


def release_asset(release, name):
    values = [item for item in release["assets"] if item["name"] == name and item["state"] == "uploaded"]
    assert len(values) == 1, "Expected exactly one uploaded release asset: " + name
    asset = values[0]
    assert re.fullmatch(r"sha256:[a-f0-9]{64}", asset.get("digest", ""))
    assert asset["browser_download_url"].startswith(f"https://github.com/{REPO}/releases/download/")
    return asset


def bind_release(info, release):
    asset = release_asset(release, "phantom-universal-release.apk")
    assert release["tag_name"] == "v" + info["version"]
    assert asset["digest"] == "sha256:" + info["sha256"]
    assert asset["size"] == info["bytes"]
    return asset


class Ui:
    def __init__(self, evidence):
        self.evidence = evidence
        evidence.mkdir(parents=True, exist_ok=True)

    def tree(self):
        adb("shell", "uiautomator", "dump", "/sdcard/phantom-ota-ui.xml", timeout=20)
        return ET.fromstring(adb("shell", "cat", "/sdcard/phantom-ota-ui.xml"))

    def capture(self, name, tree=None):
        tree = self.tree() if tree is None else tree
        ET.ElementTree(tree).write(self.evidence / (name + ".xml"), encoding="utf-8")
        (self.evidence / (name + ".png")).write_bytes(
            subprocess.check_output(["adb", "exec-out", "screencap", "-p"], timeout=20))

    @staticmethod
    def named(tree, name, packages=None):
        return next((n for n in tree.iter("node")
                     if name in (n.get("text", ""), n.get("content-desc", ""))
                     and n.get("enabled", "true") == "true"
                     and (packages is None or n.get("package") in packages)), None)

    def wait(self, name, seconds=30, packages=None):
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            tree = self.tree()
            result = self.named(tree, name, packages)
            if result is not None:
                return result
            time.sleep(.3)
        self.capture("missing-element", tree)
        raise AssertionError("Missing visible UI element: " + name)

    @staticmethod
    def tap_node(item):
        bounds = list(map(int, re.findall(r"\d+", item.get("bounds", ""))))
        assert len(bounds) == 4 and bounds[2] > bounds[0] and bounds[3] > bounds[1]
        adb("shell", "input", "tap", str((bounds[0] + bounds[2]) // 2),
            str((bounds[1] + bounds[3]) // 2))

    def tap(self, name):
        self.tap_node(self.wait(name))

    def scroll_to(self, name, max_swipes=14):
        for _ in range(max_swipes + 1):
            tree = self.tree()
            found = self.named(tree, name)
            if found is not None:
                return found
            bounds = [list(map(int, re.findall(r"\d+", n.get("bounds", ""))))
                      for n in tree.iter("node")]
            bounds = [b for b in bounds if len(b) == 4]
            assert bounds, "UI exposes no display bounds"
            width, height = max(b[2] for b in bounds), max(b[3] for b in bounds)
            adb("shell", "input", "swipe", str(width // 2), str(height * 3 // 4),
                str(width // 2), str(height // 4), "300")
        self.capture("unreachable-element", tree)
        raise AssertionError("UI action is not reachable by scrolling: " + name)


def network(enabled):
    for medium in ("wifi", "data"):
        adb("shell", "svc", medium, "enable" if enabled else "disable")


def read_prefs(name):
    text = adb("shell", "cat", f"{APP_DATA}/shared_prefs/{name}.xml")
    root = ET.fromstring(text)
    return {item.get("name"): sorted(child.text or "" for child in item)
            if item.tag == "set" else item.text or item.get("value") for item in root}


def selection():
    prefs = read_prefs("phantom_preferences")
    keys = ("selected_server_id", "selected_subscription_id", "favorite_servers", "theme")
    selected = {key: prefs.get(key) for key in keys}
    assert all(selected.values()), "The UI fixture did not persist selection, favorite and theme"
    return selected


def stage_previous(path, info, receipt):
    staged = "/data/local/tmp/phantom-ota-previous.apk"
    started = time.monotonic()
    try:
        adb("push", str(path), staged)
        transfer = time.monotonic() - started
        assert adb("shell", "sha256sum", staged).split()[0] == info["sha256"]
        started = time.monotonic()
        result = adb("shell", "pm", "install", "-g", staged, timeout=180)
        assert result == "Success", result
        receipt["baseline_setup"] = {"adb_transport_seconds": transfer,
                                     "package_manager_seconds": time.monotonic() - started}
        assert installed() == (info["version"], info["version_code"])
    finally:
        adb("shell", "rm", "-f", staged)


def seed_ui_data(ui):
    network(False)
    for name, port in ((FIXTURE_NAME, 443), ("OtaOtherOwner", 8443)):
        uri = f"vless://00000000-0000-4000-8000-000000000001@192.0.2.1:{port}#{name}"
        adb("shell", shlex.join(["am", "start", "-W", "-n", ACTIVITY,
                                "-a", "android.intent.action.VIEW", "-d", uri]))
        ui.scroll_to(name)
    ui.tap("Главная")
    # A fresh store chooses the first import. Explicitly select it again after
    # adding another owner so selection persistence is not an empty default.
    try:
        row = ui.scroll_to("Выбрать сервер " + FIXTURE_NAME, max_swipes=4)
    except AssertionError:
        ui.tap("Главная")
        ui.tap_node(ui.scroll_to("Раскрыть подписку " + FIXTURE_NAME))
        row = ui.scroll_to("Выбрать сервер " + FIXTURE_NAME)
    ui.tap_node(row)
    ui.tap("Главная")
    ui.tap_node(ui.scroll_to("В избранное"))
    ui.tap("Настройки")
    ui.tap("Тема оформления")
    ui.tap_node(ui.scroll_to("Светлая"))
    adb("shell", "input", "keyevent", "KEYCODE_BACK")
    ui.wait("Светлая")
    ui.tap("Главная")
    ui.capture("baseline-fixture")
    return selection()


def wait_unknown_source(ui, deadline, receipt, allow_settings_button=False):
    last_stage = None
    stages = []
    while time.monotonic() < deadline:
        tree = ui.tree()
        switches = [item for item in tree.iter("node")
                    if item.get("package") == "com.android.settings"
                    and item.get("checkable") == "true"]
        if len(switches) == 1:
            assert switches[0].get("checked") == "false", "Source permission was not revoked"
            ui.capture("install-source-permission-denied", tree)
            receipt["observed_download_stages"] = stages
            return
        if allow_settings_button:
            button = next((ui.named(tree, label, INSTALLERS)
                           for label in ("Settings", "Настройки")
                           if ui.named(tree, label, INSTALLERS) is not None), None)
            if button is not None:
                ui.capture("android-source-permission-request", tree)
                ui.tap_node(button)
                allow_settings_button = False
                continue
        stage = next((item.get("text", "") for item in tree.iter("node")
                      if item.get("package") == PACKAGE and "%" in item.get("text", "")), None)
        if stage and stage != last_stage:
            stages.append({"elapsed_seconds": time.monotonic() - receipt["operation_started"], "text": stage})
            last_stage = stage
        time.sleep(.3)
    ui.capture("permission-did-not-open")
    raise AssertionError("Android did not open the real source installation permission screen")


def grant_source_and_back(ui, receipt):
    tree = ui.tree()
    switches = [item for item in tree.iter("node")
                if item.get("package") == "com.android.settings" and item.get("checkable") == "true"]
    assert len(switches) == 1 and switches[0].get("checked") == "false"
    ui.tap_node(switches[0])
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        tree = ui.tree()
        checked = [item for item in tree.iter("node") if item.get("package") == "com.android.settings"
                   and item.get("checkable") == "true" and item.get("checked") == "true"]
        if len(checked) == 1:
            ui.capture("install-source-permission-granted", tree)
            receipt["permission_back_at"] = time.monotonic()
            adb("shell", "input", "keyevent", "KEYCODE_BACK")
            return
        time.sleep(.3)
    raise AssertionError("The actual Android permission switch did not become enabled")


def finish_system_install(ui, info, receipt):
    deadline = time.monotonic() + 120
    confirmed_at = None
    while time.monotonic() < deadline:
        if installed() == (info["version"], info["version_code"]):
            completed = time.monotonic()
            receipt["permission_back_to_installed_seconds"] = completed - receipt["permission_back_at"]
            receipt["operation_to_installed_seconds"] = completed - receipt["operation_started"]
            receipt["system_confirmation_required"] = confirmed_at is not None
            if confirmed_at is not None:
                receipt["confirmation_to_installed_seconds"] = completed - confirmed_at
            ui.capture("android-install-complete")
            paths = adb("shell", "pm", "path", PACKAGE).splitlines()
            assert len(paths) == 1 and paths[0].startswith("package:")
            assert adb("shell", "sha256sum", paths[0].removeprefix("package:")).split()[0] == info["sha256"]
            receipt["installed_apk_sha256"] = info["sha256"]
            return
        tree = ui.tree()
        # The app's own "Обновить" button is never a fallback. Permission
        # return must reach the genuine Android installer without a second tap.
        button = next((ui.named(tree, label, INSTALLERS)
                       for label in ("Install", "Update", "Установить", "Обновить")
                       if ui.named(tree, label, INSTALLERS) is not None), None)
        if button is not None and confirmed_at is None:
            ui.capture("android-install-confirmation", tree)
            confirmed_at = time.monotonic()
            receipt["permission_back_to_confirmation_seconds"] = confirmed_at - receipt["permission_back_at"]
            ui.tap_node(button)
        time.sleep(.3)
    ui.capture("android-install-timeout")
    raise AssertionError("Permission return did not install the exact APK through Android")


def seed_pending_operation(target, info, directory):
    # The app is stopped while its narrowly scoped synthetic fixture is
    # written. Production signature/hash/version checks remain intact.
    adb("shell", "am", "force-stop", PACKAGE)
    app_uid = re.search(r"\buserId=(\d+)", adb("shell", "dumpsys", "package", PACKAGE)).group(1)
    cache = f"{APP_DATA}/cache/updates"
    name = f"phantom-{info['version']}-{info['sha256']}.apk"
    record = {"version": info["version"], "sha256": info["sha256"], "size": info["bytes"], "beta": False}
    xml = ET.Element("map")
    ET.SubElement(xml, "string", {"name": "permission_request"}).text = json.dumps(record, separators=(",", ":"))
    pending = directory / "pending.xml"
    ET.ElementTree(xml).write(pending, encoding="utf-8", xml_declaration=True)
    staged = "/data/local/tmp/phantom-ota-resume-fixture.apk"
    staged_xml = "/data/local/tmp/phantom-ota-resume-fixture.xml"
    try:
        adb("push", str(target), staged)
        adb("push", str(pending), staged_xml)
        adb("shell", "mkdir", "-p", cache)
        adb("shell", "cp", staged, cache + "/" + name)
        adb("shell", "cp", staged_xml, f"{APP_DATA}/shared_prefs/phantom_ota_install.xml")
        for path in (cache, cache + "/" + name, f"{APP_DATA}/shared_prefs/phantom_ota_install.xml"):
            adb("shell", "chown", app_uid + ":" + app_uid, path)
            adb("shell", "restorecon", path)
        adb("shell", "chmod", "700", cache)
        adb("shell", "chmod", "600", cache + "/" + name, f"{APP_DATA}/shared_prefs/phantom_ota_install.xml")
        assert adb("shell", "sha256sum", cache + "/" + name).split()[0] == info["sha256"]
    finally:
        adb("shell", "rm", "-f", staged, staged_xml)


def verify_prepared_ota(info, patch, receipt):
    record = json.loads(read_prefs("phantom_ota_install")["permission_request"])
    assert record["version"] == info["version"] and record["sha256"] == info["sha256"]
    assert record["size"] == info["bytes"] and record["beta"] is False
    cache = f"{APP_DATA}/cache/updates"
    name = f"phantom-{info['version']}-{info['sha256']}.apk"
    assert adb("shell", "sha256sum", cache + "/" + name).split()[0] == info["sha256"]
    if patch is not None:
        patch_sha = patch["digest"].removeprefix("sha256:")
        patch_path = f"{cache}/delta-{info['version']}-{patch_sha[:16]}.apkdelta"
        assert adb("shell", "sha256sum", patch_path).split()[0] == patch_sha
        events = json.loads(read_prefs("phantom_diagnostics").get("recent_events", "[]"))
        messages = [item.get("reason", "") for item in events]
        assert any(message.startswith("Delta OTA:") for message in messages), "No successful delta reconstruction event"
        assert not any("полный APK" in message or "Полная загрузка" in message for message in messages), (
            "The nominal delta scenario fell back to full download")
        receipt["verified_delta_asset_bytes"] = patch["size"]
        receipt["verified_delta_asset_sha256"] = patch_sha
        receipt["download_byte_scope"] = "verified payload size; excludes HTTP/TLS headers and retransmission"


def verify_retained_ui(ui, selected):
    adb("shell", "am", "start", "-W", "-n", ACTIVITY)
    ui.wait("Главная")
    ui.tap("Главная")
    ui.scroll_to(FIXTURE_NAME)
    ui.scroll_to("Убрать из избранного")
    ui.scroll_to("OtaOtherOwner")
    assert selection() == selected, "OTA changed selection, favorites or theme"
    ui.capture("retained-subscriptions-favorite")
    ui.tap("Настройки")
    ui.wait("Светлая")
    ui.capture("retained-theme")


def run(args, receipt, ui, folder):
    assert adb("shell", "getprop", "ro.kernel.qemu") == "1", "Only disposable CI emulators are allowed"
    assert int(adb("shell", "getprop", "ro.build.version.sdk")) >= 26
    receipt["disposable_emulator_verified"] = True
    adb("root")
    adb("wait-for-device")
    assert adb("shell", "id", "-u") == "0", "This evidence scenario requires a standard root-enabled AVD"
    receipt["device"] = {key: adb("shell", "getprop", prop) for key, prop in (
        ("sdk", "ro.build.version.sdk"), ("release", "ro.build.version.release"),
        ("fingerprint", "ro.build.fingerprint"), ("abis", "ro.product.cpu.abilist"))}
    receipt["device"]["page_size"] = adb("shell", "getconf", "PAGE_SIZE")
    sdk = Path(os.environ["ANDROID_HOME"]) / "build-tools/35.0.0"
    info = apk_info(args.target, sdk)
    assert info["sha256"] == args.target_sha256, "Target is not the accepted exact signed candidate"
    receipt["target"] = info
    if installed() is not None:
        assert args.reset_fixture, "Use a fresh AVD or explicitly allow disposable fixture replacement"
        adb("uninstall", PACKAGE)
    if args.mode == "fresh-full":
        asset = bind_release(info, public_release())
        full = folder / "phantom-public-full.apk"
        receipt["public_full_host_download_seconds"] = download(
            asset["browser_download_url"], full, info["bytes"], info["sha256"])
        assert apk_info(full, sdk) == info
        destination = "/sdcard/Download/Phantom-public-full.apk"
        started = time.monotonic()
        adb("push", str(full), destination)
        receipt["adb_transport_seconds"] = time.monotonic() - started
        assert adb("shell", "sha256sum", destination).split()[0] == info["sha256"]
        adb("shell", "am", "start", "-W", "-a", "android.intent.action.VIEW", "-t", "vnd.android.document/directory",
            "-d", "content://com.android.externalstorage.documents/document/primary%3ADownload")
        entry = ui.wait("Phantom-public-full.apk")
        source = entry.get("package")
        assert source in {"com.android.documentsui", "com.google.android.documentsui"}
        adb("shell", "appops", "set", source, "REQUEST_INSTALL_PACKAGES", "deny")
        receipt["install_source"] = source
        receipt["operation_started"] = time.monotonic()
        ui.tap_node(entry)
        wait_unknown_source(ui, time.monotonic() + 45, receipt, allow_settings_button=True)
    else:
        assert args.previous is not None, "The OTA modes require the previous official APK"
        previous = apk_info(args.previous, sdk)
        bind_release(previous, public_release("v" + previous["version"]))
        assert info["version_code"] > previous["version_code"], "A real newer signed version is required"
        receipt["updater_under_test"] = previous
        stage_previous(args.previous, previous, receipt)
        selected = seed_ui_data(ui)
        adb("shell", "appops", "set", PACKAGE, "REQUEST_INSTALL_PACKAGES", "deny")
        patch = None
        if args.mode == "published":
            release = public_release()
            bind_release(info, release)
            patch = release_asset(release, f"phantom-delta-from-v{previous['version']}.apkdelta")
            assert 92 <= patch["size"] < info["bytes"] * .8, "Published delta is not eligible for the normal app path"
            ui.tap("Настройки")
            ui.tap_node(ui.scroll_to("О приложении"))
            network(True)
            ui.tap_node(ui.scroll_to("Проверить обновление приложения"))
            ui.wait("Обновление Phantom", seconds=60)
            ui.wait("Версия " + info["version"])
            ui.capture("official-update-offer")
            receipt["operation_started"] = time.monotonic()
            ui.tap("Обновить")
        else:
            seed_pending_operation(args.target, info, folder)
            adb("shell", "am", "start", "-W", "-n", ACTIVITY)
            ui.wait("Главная")
            receipt["operation_started"] = time.monotonic()
            adb("shell", "am", "start", "-W", "-a", "android.settings.MANAGE_UNKNOWN_APP_SOURCES",
                "-d", "package:" + PACKAGE)
        permission_wait = args.timeout if args.mode == "published" else 45
        wait_unknown_source(ui, time.monotonic() + permission_wait, receipt)
        receipt["prepare_until_permission_seconds"] = time.monotonic() - receipt["operation_started"]
        verify_prepared_ota(info, patch, receipt)
        if args.kill_before_return:
            adb("shell", "am", "kill", PACKAGE)
            deadline = time.monotonic() + 10
            while time.monotonic() < deadline:
                result = subprocess.run(["adb", "shell", "pidof", PACKAGE], capture_output=True, text=True)
                if not result.stdout.strip():
                    break
                time.sleep(.25)
            else:
                raise AssertionError("Phantom's background process did not exit for the recovery test")
            receipt["process_death_before_permission_return"] = True
    grant_source_and_back(ui, receipt)
    finish_system_install(ui, info, receipt)
    if args.mode != "fresh-full":
        verify_retained_ui(ui, selected)
        receipt["retained_selection_favorite_subscriptions_theme"] = True
    else:
        adb("shell", "am", "start", "-W", "-n", ACTIVITY)
        ui.wait("Главная")
        ui.capture("fresh-official-app-started")
    receipt["success"] = True


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("published", "resume-fixture", "fresh-full"))
    parser.add_argument("--target", required=True, type=Path)
    parser.add_argument("--target-sha256", required=True)
    parser.add_argument("--previous", type=Path)
    parser.add_argument("--reset-fixture", action="store_true")
    parser.add_argument("--kill-before-return", action="store_true")
    parser.add_argument("--timeout", type=int, default=600)
    parser.add_argument("--evidence", type=Path, default=Path("ota-install-evidence"))
    args = parser.parse_args()
    assert re.fullmatch(r"[a-f0-9]{64}", args.target_sha256)
    assert 30 <= args.timeout <= 1200
    ui = Ui(args.evidence / args.mode)
    receipt = {"schema": 1, "mode": args.mode, "success": False,
               "scope": "persisted operation + Android permission/installer; network/delta not exercised"
               if args.mode == "resume-fixture" else "public release + real Android installation UI"}
    try:
        with tempfile.TemporaryDirectory(prefix="phantom-ota-ui-") as temporary:
            run(args, receipt, ui, Path(temporary))
    except BaseException as error:
        receipt["error"] = str(error)
        if receipt.get("disposable_emulator_verified"):
            try:
                ui.capture("failure")
            except Exception:
                pass
        raise
    finally:
        # Public fixture only: no profile stores, backup archives or private
        # preference contents are included in the evidence bundle.
        receipt.pop("operation_started", None)
        receipt.pop("permission_back_at", None)
        (ui.evidence / "result.json").write_text(json.dumps(receipt, indent=2, ensure_ascii=False) + "\n")
        print("PHANTOM_OTA_UI " + json.dumps(receipt, ensure_ascii=False), flush=True)
        if receipt.get("disposable_emulator_verified"):
            network(True)


if __name__ == "__main__":
    main()
