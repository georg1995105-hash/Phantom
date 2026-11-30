#!/usr/bin/env python3
"""Exercise the unchanged signed APK through real Android installation UI.

Only disposable CI emulators are accepted. Synthetic resume/private-cache
proofs require a standard rooted image. Public TV installation can instead
use only system UI and public before/after exports, without root. `published` uses the real
GitHub release check/download/delta, then grants Android's per-source install
permission and observes Android's automatic return or returns with Back while
Settings is still visible. `resume-fixture` seeds only an already
downloaded, persisted operation; it does NOT prove network/delta delivery.
`published-full` starts the ordinary updater in official .44, which has no
matching delta in latest, and measures the public full download on Android.
`fresh-full` downloads the public full APK on the host and opens that exact file
in Android Files, including the ordinary source permission and installer UI.
The requested phone/tablet/TV profile is verified from actual display/features;
TV actions use D-pad focus and Center, including Settings and the installer.
No HTTPS interception, app test hooks, private-key signing or version bypasses.
"""
import argparse
import hashlib
import io
import json
import os
from pathlib import Path
import re
import shlex
import subprocess
import tempfile
import threading
import time
import urllib.request
import xml.etree.ElementTree as ET
import zipfile

from ci_prepare_ota_proof import OFFICIAL_CERT, REPO, certificate, digest, download
from ci_device_ready import page_size

PACKAGE = "xyz.wraithnet.phantom"
ACTIVITY = PACKAGE + "/.MainActivity"
APP_DATA = "/data/user/0/" + PACKAGE
OFFICIAL_ABIS = {"arm64-v8a", "armeabi-v7a", "x86", "x86_64"}
INSTALLERS = {"com.android.packageinstaller", "com.google.android.packageinstaller",
              "com.android.permissioncontroller", "com.google.android.permissioncontroller"}
SETTINGS_PACKAGES = {"com.android.settings", "com.android.tv.settings", "com.google.android.tv.settings"}
FILES_PACKAGES = {"com.android.documentsui", "com.google.android.documentsui"}
TV_SOURCE_PACKAGE = "xyz.wraithnet.otatestfiles"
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


def installed_app_uid():
    packages = adb("shell", "pm", "list", "packages", "--user", "0", "-U", PACKAGE)
    matches = re.findall(r"^package:" + re.escape(PACKAGE) + r" uid:(\d+)$",
                         packages, re.MULTILINE)
    assert len(matches) == 1, "Expected exactly one installed Phantom UID for user 0"
    uid = matches[0]
    assert int(uid) >= 10000, "Phantom must have an application UID"
    owner = adb("shell", "stat", "-c", "%u", APP_DATA)
    assert owner == uid, "Installed package UID does not own Phantom's private data"
    return uid


def apk_info(path, sdk):
    assert certificate(path, sdk) == OFFICIAL_CERT, "APK is not officially signed"
    badging = command(str(sdk / "aapt"), "dump", "badging", str(path))
    package = re.search(r"^package: name='([^']+)'", badging, re.MULTILINE)
    assert package and package.group(1) == PACKAGE, "APK has the wrong application ID"
    version = re.search(r"\bversionName='([^']+)'", badging).group(1)
    code = int(re.search(r"\bversionCode='(\d+)'", badging).group(1))
    with zipfile.ZipFile(path) as archive:
        abis = {name.split("/")[1] for name in archive.namelist()
                if name.startswith("lib/") and name.endswith(".so")}
    assert abis == OFFICIAL_ABIS, "The official universal APK must contain all four ABIs"
    return {"version": version, "version_code": code, "sha256": digest(path),
            "bytes": path.stat().st_size, "certificate_sha256": OFFICIAL_CERT,
            "abis": sorted(abis)}


class NoMetadataRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        # The host token belongs only to the fixed GitHub metadata endpoint.
        return None


def public_release(tag="latest"):
    endpoint = "latest" if tag == "latest" else "tags/" + tag
    headers = {"Accept": "application/vnd.github+json", "User-Agent": "Phantom-CI-UI-OTA"}
    token = os.environ.get("GH_TOKEN")
    if token:
        headers["Authorization"] = "Bearer " + token
    request = urllib.request.Request(
        f"https://api.github.com/repos/{REPO}/releases/{endpoint}",
        headers=headers)
    with urllib.request.build_opener(NoMetadataRedirect()).open(request, timeout=30) as response:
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
        self.remote = False
        self.remote_actions = []
        evidence.mkdir(parents=True, exist_ok=True)

    def tree(self):
        path = "/sdcard/phantom-ota-ui.xml"
        for attempt in range(4):
            # A failed dump must never reuse a previous screen's hierarchy.
            adb("shell", "rm", "-f", path)
            output = adb("shell", "uiautomator", "dump", path, timeout=20)
            try:
                return ET.fromstring(adb("shell", "cat", path, timeout=5))
            except subprocess.CalledProcessError as error:
                if error.returncode != 1 or "No such file or directory" not in error.output:
                    raise
                # A cold activity may briefly have no accessibility root.
                # Retry only the missing dump, without dismissing any dialog
                # or restarting the app to conceal a crash or an ANR.
                assert PACKAGE not in adb("logcat", "-b", "crash", "-d", "-t", "100", timeout=5), (
                    "Phantom crashed while the UI hierarchy was unavailable")
                assert PACKAGE not in adb("shell", "dumpsys", "activity", "lastanr", timeout=5), (
                    "Phantom ANR while the UI hierarchy was unavailable")
                with (self.evidence / "ui-dump-retries.txt").open("a") as evidence:
                    evidence.write(f"Attempt {attempt + 1}: missing hierarchy; dump output: {output!r}\n")
                if attempt == 3:
                    raise AssertionError("Android did not produce a fresh UI hierarchy after four attempts") from error
                time.sleep(.3)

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
    def visible_bounds(item):
        match = re.fullmatch(r"\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]", item.get("bounds", ""))
        if match is None:
            return None
        bounds = tuple(map(int, match.groups()))
        return bounds if (bounds[0] >= 0 and bounds[1] >= 0 and
                          bounds[2] > bounds[0] and bounds[3] > bounds[1]) else None

    @staticmethod
    def bounds(item):
        bounds = Ui.visible_bounds(item)
        assert bounds is not None, "UI target has no visible bounds"
        return bounds

    @staticmethod
    def focused(tree):
        items = [node for node in tree.iter("node") if node.get("focused") == "true"
                 and Ui.visible_bounds(node) is not None]

        def area(node):
            left, top, right, bottom = Ui.bounds(node)
            return (right - left) * (bottom - top)

        # Ignore the containing Android root when a real child owns focus.
        return min(items, key=area) if items else None

    @staticmethod
    def has_target_focus(focused, target):
        if focused is None:
            return False
        outer, inner = Ui.bounds(focused), Ui.bounds(target)
        return (focused is target or outer == inner or
                (focused.get("clickable") == "true" and
                 outer[0] <= inner[0] and outer[1] <= inner[1] and
                 outer[2] >= inner[2] and outer[3] >= inner[3]))

    def remote_focus(self, template):
        selector = {key: template.get(key) for key in ("text", "content-desc", "resource-id") if template.get(key)}
        assert selector, "TV target has no stable accessible label or resource ID"
        anchor = self.bounds(template)
        tried = {}
        last_direction = "DPAD_DOWN"
        for _ in range(48):
            tree = self.tree()
            matches = [node for node in tree.iter("node")
                       if node.get("package") == template.get("package")
                       and node.get("enabled", "true") == "true"
                       and self.visible_bounds(node) is not None
                       and all(node.get(key) == value for key, value in selector.items())]
            focused = self.focused(tree)
            target = min(matches, key=lambda node: sum(abs(a - b) for a, b in zip(self.bounds(node), anchor))) if matches else None
            if target is not None and self.has_target_focus(focused, target):
                return tree, focused, target
            if focused is None:
                direction = "DPAD_DOWN"
            elif target is None:
                direction = {"DPAD_DOWN": "DPAD_UP", "DPAD_UP": "DPAD_DOWN",
                             "DPAD_LEFT": "DPAD_RIGHT", "DPAD_RIGHT": "DPAD_LEFT"}[last_direction]
            else:
                box, goal = self.bounds(focused), self.bounds(target)
                dx, dy = goal[0] + goal[2] - box[0] - box[2], goal[1] + goal[3] - box[1] - box[3]
                horizontal = "DPAD_RIGHT" if dx >= 0 else "DPAD_LEFT"
                vertical = "DPAD_DOWN" if dy >= 0 else "DPAD_UP"
                preferred = [horizontal, vertical] if abs(dx) >= abs(dy) else [vertical, horizontal]
                choices = preferred + ["DPAD_DOWN", "DPAD_UP", "DPAD_RIGHT", "DPAD_LEFT"]
                identity = (focused.get("bounds"), focused.get("text"), focused.get("content-desc"), target.get("bounds"))
                used = tried.setdefault(identity, set())
                direction = next((choice for choice in choices if choice not in used), None)
                assert direction is not None, "D-pad cannot reach the visible target: " + repr(selector)
                used.add(direction)
            adb("shell", "input", "keyevent", "KEYCODE_" + direction)
            last_direction = direction
            time.sleep(.12)
        self.capture("remote-focus-failure")
        raise AssertionError("D-pad did not focus the actual target: " + repr(selector))

    def tap_node(self, item):
        if self.remote:
            tree, focused, target = self.remote_focus(item)
            action = {"target": target.get("text") or target.get("content-desc") or target.get("resource-id"),
                      "package": target.get("package"), "focused_bounds": focused.get("bounds"),
                      "key": "DPAD_CENTER"}
            self.remote_actions.append(action)
            self.capture(f"remote-action-{len(self.remote_actions):02d}", tree)
            activated_at = time.monotonic()
            adb("shell", "input", "keyevent", "KEYCODE_DPAD_CENTER")
            return activated_at
        bounds = self.bounds(item)
        activated_at = time.monotonic()
        adb("shell", "input", "tap", str((bounds[0] + bounds[2]) // 2),
            str((bounds[1] + bounds[3]) // 2))
        return activated_at

    def tap(self, name):
        return self.tap_node(self.wait(name))

    def scroll_to(self, name, max_swipes=14, obstruction=None):
        if self.remote:
            # Native TV lists and Phantom's grid scroll with focus. Never
            # substitute a swipe/touch after a failed remote-navigation check.
            directions = (["DPAD_RIGHT"] + ["DPAD_DOWN"] * (max_swipes * 2) +
                          ["DPAD_UP"] * (max_swipes * 2) + ["DPAD_LEFT"] + ["DPAD_DOWN"] * max_swipes)
            for direction in directions:
                tree = self.tree()
                if obstruction is not None and obstruction(tree):
                    continue
                found = self.named(tree, name)
                if found is not None:
                    return found
                adb("shell", "input", "keyevent", "KEYCODE_" + direction)
                time.sleep(.12)
            self.capture("unreachable-remote-element", tree)
            raise AssertionError("TV action is not reachable with D-pad: " + name)
        for _ in range(max_swipes + 1):
            tree = self.tree()
            if obstruction is not None and obstruction(tree):
                continue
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
    features = {line.split("=", 1)[0] for line in adb("shell", "pm", "list", "features").splitlines()}
    mediums = ("wifi", "data") if "feature:android.hardware.telephony" in features else ("wifi",)
    for medium in mediums:
        adb("shell", "svc", medium, "enable" if enabled else "disable")


def require_root(receipt):
    response = adb("root", timeout=15)
    receipt["adb_root_response"] = response
    adb("wait-for-device", timeout=15)
    deadline = time.monotonic() + 10
    while time.monotonic() < deadline:
        try:
            uid = adb("shell", "id", "-u", timeout=3)
            receipt["adb_root_uid"] = uid
            if uid == "0":
                return
        except subprocess.SubprocessError as error:
            receipt["adb_root_wait_error"] = str(error)
        if "cannot run as root" in response.lower():
            break
        time.sleep(.25)
    raise AssertionError("This evidence scenario requires a standard root-enabled AVD")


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


def seed_ui_data(ui, baseline_version, inspect_private=True):
    launcher_recovered = False

    def dismiss_baseline_launcher_anr(tree):
        nonlocal launcher_recovered
        if launcher_recovered:
            return False
        titles = [n for n in tree.iter("node") if n.get("package") == "android" and
                  n.get("text") == "Quickstep isn't responding"]
        buttons = [n for n in tree.iter("node") if n.get("package") == "android" and
                   n.get("text") == "Close app" and n.get("class") == "android.widget.Button" and
                   n.get("enabled") == "true" and n.get("clickable") == "true"]
        if len(titles) != 1 or len(buttons) != 1:
            return False
        windows = adb("shell", "dumpsys", "window", timeout=10)
        focused_anr = re.search(
            r"(?m)^\s*mCurrentFocus=Window\{[^\n}]* Application Not Responding: com\.android\.launcher3\}\s*$",
            windows)
        at_fault = re.search(
            r"(?m)^\s*Application at fault: ActivityRecord\{[^\n}]* "
            r"com\.android\.launcher3/\.uioverrides\.QuickstepLauncher(?:\s|$)", windows)
        if focused_anr is None or at_fault is None:
            return False
        assert installed() == baseline_version, "Launcher recovery is confined to the authenticated baseline"
        ui.capture("baseline-launcher-anr", tree)
        (ui.evidence / "baseline-launcher-anr-window.txt").write_text(windows)
        ui.tap_node(buttons[0])
        launcher_recovered = True
        print("Dismissed the observed baseline Quickstep ANR via Close app; continuing the existing import", flush=True)
        return True

    network(False)
    for name, port in ((FIXTURE_NAME, 443), ("OtaOtherOwner", 8443)):
        uri = f"vless://00000000-0000-4000-8000-000000000001@192.0.2.1:{port}#{name}"
        adb("shell", shlex.join(["am", "start", "-W", "-n", ACTIVITY,
                                "-a", "android.intent.action.VIEW", "-d", uri]))
        # Dismiss at most one verified launcher obstruction within the existing
        # iteration budget; never reimport or restart the already seeded app.
        ui.scroll_to(name, obstruction=dismiss_baseline_launcher_anr)
    ui.tap("Главная")
    chosen = FIXTURE_NAME if inspect_private else "OtaOtherOwner"
    # The UI-only TV proof deliberately picks the second owner, so an OTA
    # resetting selection to the first imported item cannot pass unnoticed.
    try:
        row = ui.scroll_to("Выбрать сервер " + chosen, max_swipes=4)
    except AssertionError:
        ui.tap("Главная")
        ui.tap_node(ui.scroll_to("Раскрыть подписку " + chosen))
        row = ui.scroll_to("Выбрать сервер " + chosen)
    ui.tap_node(row)
    ui.tap("Главная")
    if inspect_private:
        ui.tap_node(ui.scroll_to("В избранное"))
    else:
        ui.scroll_to("Выбрать сервер " + chosen)
        tree = ui.tree()
        row = ui.named(tree, "Выбрать сервер " + chosen, {PACKAGE})
        assert row is not None
        # The authenticated .47 TV layout exposes the favorite as a sibling
        # of the server-selection node, not a descendant inside its bounds.
        # Find the smallest actual enclosing row with exactly this one server.
        parents = {child: parent for parent in tree.iter() for child in parent}
        owner = row
        favorites = []
        while owner in parents:
            owner = parents[owner]
            selectors = [node for node in owner.iter("node")
                         if node.get("package") == PACKAGE
                         and node.get("content-desc", "").startswith("Выбрать сервер ")]
            if selectors != [row]:
                break
            bounds = ui.visible_bounds(owner)
            if bounds is None:
                continue
            left, top, right, bottom = bounds
            favorites = [node for node in owner.iter("node")
                         if node.get("package") == PACKAGE and node.get("content-desc") == "В избранное"
                         and (box := ui.visible_bounds(node)) is not None
                         and left <= box[0] < box[2] <= right and top <= box[1] < box[3] <= bottom]
            if favorites:
                break
        assert len(favorites) == 1, "The chosen TV server must expose its own favorite action"
        ui.tap_node(favorites[0])
    ui.tap("Настройки")
    ui.tap("Тема оформления")
    ui.tap_node(ui.scroll_to("Светлая"))
    adb("shell", "input", "keyevent", "KEYCODE_BACK")
    ui.wait("Светлая")
    ui.tap("Главная")
    ui.capture("baseline-fixture")
    return selection() if inspect_private else {"server_label": chosen, "theme": "LIGHT"}


def source_switch(tree, source):
    switches = [item for item in tree.iter("node") if item.get("package") in SETTINGS_PACKAGES
                and item.get("checkable") == "true"]
    # Some TV Settings versions show every source instead of a single-app
    # page. Match the requested source's own row, never the first switch.
    names = ({"phantom"} if source == PACKAGE else {"ota test files"} if source == TV_SOURCE_PACKAGE
             else {"files", "файлы", "documents", "документы"})
    if len(switches) == 1 and (switches[0].get("package") == "com.android.settings" or
            any(node.get("package") in SETTINGS_PACKAGES and node.get("text", "").casefold() in names
                for node in tree.iter("node"))):
        return switches[0]
    parents = {child: parent for parent in tree.iter() for child in parent}
    for label in tree.iter("node"):
        if label.get("package") not in SETTINGS_PACKAGES or label.get("text", "").casefold() not in names:
            continue
        if label in switches:
            return label
        row = label
        while row in parents:
            row = parents[row]
            children = [item for item in row.iter("node") if item in switches]
            if len(children) == 1:
                return children[0]
            if len(children) > 1:
                break
    return None


def system_action(tree, labels):
    choices = {label.casefold() for label in labels}
    return next((node for node in tree.iter("node")
                 if node.get("package") in INSTALLERS and node.get("enabled", "true") == "true"
                 and node.get("text", "").casefold() in choices), None)


class OtaPhaseObserver:
    """Bracket legacy updater file publications without changing app files.

    .45/.46/.47 share PhantomUpdates blob e931b595262234b812234134112cbc598eebe9c3:
    patchPart.renameTo(patchFile) follows the patch SHA check; publication of
    phantom-<version>-<sha>.apk follows reconstruction, output SHA and APK checks.
    These are phase bounds, not pure network or wire-byte measurements.
    """
    POLL_SECONDS = .2
    ADB_TIMEOUT = 2

    def __init__(self, info, patch, timeout):
        version, sha = info["version"], info["sha256"]
        patch_sha = patch["digest"].removeprefix("sha256:")
        assert re.fullmatch(r"[0-9]+(?:\.[0-9]+)+", version)
        assert all(re.fullmatch(r"[a-f0-9]{64}", value) for value in (sha, patch_sha))
        assert 0 < timeout <= 1200
        cache = APP_DATA + "/cache"
        directory = cache + "/updates"
        patch_path = f"{directory}/delta-{version}-{patch_sha[:16]}.apkdelta"
        self.paths = {"part": patch_path + ".part", "patch": patch_path,
                      "apk": f"{directory}/phantom-{version}-{sha}.apk"}
        # Only id/test/printf are allowed here. A missing updates directory is
        # normal before the first download; inaccessible/non-file paths are not.
        self.script = (
            f'[ "$(id -u)" = 0 ] && [ -r {shlex.quote(cache)} ] && [ -x {shlex.quote(cache)} ] || exit 70; '
            f'if [ -e {shlex.quote(directory)} ]; then '
            f'[ -d {shlex.quote(directory)} ] && [ -r {shlex.quote(directory)} ] && '
            f'[ -x {shlex.quote(directory)} ] || exit 71; fi; '
            f'for p in {shlex.join(self.paths.values())}; do '
            'if [ -L "$p" ]; then exit 72; '
            'elif [ -f "$p" ]; then printf "1\\n"; '
            'elif [ -e "$p" ]; then exit 73; else printf "0\\n"; fi; done'
        )
        self.timeout, self.samples, self.error = timeout, [], None
        self.stop = threading.Event()
        self.thread = None

    def snapshot(self):
        started = time.monotonic()
        output = subprocess.check_output(["adb", "shell", self.script], text=True,
                                         stderr=subprocess.STDOUT, timeout=self.ADB_TIMEOUT)
        finished = time.monotonic()
        values = output.splitlines()
        assert len(values) == 3 and all(value in ("0", "1") for value in values), (
            "Malformed read-only OTA cache observation")
        self.samples.append({"started": started, "finished": finished,
                             **dict(zip(self.paths, (value == "1" for value in values)))})

    def start(self):
        try:
            self.snapshot()
            if any(self.samples[0][key] for key in self.paths):
                self.error = "Payload already existed before the update action; cold phase bounds unavailable"
                return
        except Exception as error:
            self.error = "Initial read-only observation failed: " + str(error)
            return
        self.deadline = time.monotonic() + self.timeout
        self.thread = threading.Thread(target=self.observe, name="ota-phase-observer")
        try:
            self.thread.start()
        except RuntimeError as error:
            self.thread = None
            self.error = "Cannot start the read-only phase observer: " + str(error)

    def observe(self):
        try:
            while not self.stop.is_set() and time.monotonic() < self.deadline:
                self.snapshot()
                if self.samples[-1]["apk"]:
                    return
                self.stop.wait(self.POLL_SECONDS)
            if not self.stop.is_set():
                self.error = "Read-only phase observer reached its finite deadline"
        except Exception as error:
            self.error = "Read-only phase observation failed: " + str(error)

    def finish(self, activated_at):
        self.stop.set()
        if self.thread is not None:
            self.thread.join(self.ADB_TIMEOUT + 1)
            assert not self.thread.is_alive(), "The bounded OTA observer did not retire"
        result = {
            "status": "incomplete", "clock": "host monotonic; ADB read intervals",
            "precision": "bounded intervals only; no exact phase point estimates",
            "poll_interval_seconds": self.POLL_SECONDS, "adb_timeout_seconds": self.ADB_TIMEOUT,
            "snapshot_count": len(self.samples), "partial_file_seen": any(s["part"] for s in self.samples),
            "payload_identity_verified": False,
            "scope": "patch acquisition + patch verification; then APK reconstruction + verification; excludes installer and permission UI",
        }
        if self.error or activated_at is None:
            result["reason"] = self.error or "Update action was not dispatched successfully"
            return result
        boundaries = {}
        for key in ("patch", "apk"):
            first = next((i for i, sample in enumerate(self.samples) if sample[key]), None)
            if first is None or first == 0 or any(not sample[key] for sample in self.samples[first:]):
                result["reason"] = "Missing or non-monotonic publication boundary: " + key
                return result
            absent, present = self.samples[first - 1], self.samples[first]
            if present["finished"] <= activated_at:
                result["reason"] = "Payload appeared before the update action: " + key
                return result
            boundaries[key] = {
                "last_absent_seconds": [absent["started"] - activated_at, absent["finished"] - activated_at],
                "first_present_seconds": [present["started"] - activated_at, present["finished"] - activated_at],
                "lower_seconds": max(0, absent["started"] - activated_at),
                "upper_seconds": present["finished"] - activated_at,
            }
        patch, apk = boundaries["patch"], boundaries["apk"]
        if apk["upper_seconds"] < patch["lower_seconds"]:
            result["reason"] = "APK publication preceded the verified patch"
            return result
        acquisition = {key: patch[key] for key in ("lower_seconds", "upper_seconds")}
        reconstruction = {"lower_seconds": max(0, apk["lower_seconds"] - patch["upper_seconds"]),
                          "upper_seconds": apk["upper_seconds"] - patch["lower_seconds"]}
        for bounds in (acquisition, reconstruction):
            bounds["uncertainty_seconds"] = bounds["upper_seconds"] - bounds["lower_seconds"]
        result.update({"status": "bounded" if reconstruction["lower_seconds"] > 0 else "overlapping_bounds",
                       "boundaries": boundaries, "patch_acquisition_and_verification": acquisition,
                       "apk_reconstruction_and_verification": reconstruction})
        return result


class FullOtaPhaseObserver(OtaPhaseObserver):
    """Observe the unchanged .44 full path using only file sizes/publication.

    .44 uses the same e931b595 updater as .45/.46/.47. Reaching the expected
    .part length precedes SHA/package/certificate verification and rename.
    A missed complete-part sample yields a combined interval, never invented
    network/verification timings. The inherited polling/deadline is unchanged.
    """
    def __init__(self, info, timeout):
        version, sha, self.size = info["version"], info["sha256"], info["bytes"]
        assert re.fullmatch(r"[0-9]+(?:\.[0-9]+)+", version)
        assert re.fullmatch(r"[a-f0-9]{64}", sha) and self.size > 1024
        assert 0 < timeout <= 1200
        cache = APP_DATA + "/cache"
        directory = cache + "/updates"
        self.paths = {"part": f"{directory}/phantom-{version}-{sha[:12]}.part",
                      "apk": f"{directory}/phantom-{version}-{sha}.apk"}
        part, apk = (shlex.quote(self.paths[key]) for key in ("part", "apk"))
        self.script = (
            f'[ "$(id -u)" = 0 ] && [ -r {shlex.quote(cache)} ] && [ -x {shlex.quote(cache)} ] || exit 70; '
            f'if [ -e {shlex.quote(directory)} ]; then '
            f'[ -d {shlex.quote(directory)} ] && [ -r {shlex.quote(directory)} ] && '
            f'[ -x {shlex.quote(directory)} ] || exit 71; fi; '
            f'if [ -L {part} ]; then exit 72; '
            f'elif [ -f {part} ]; then stat -c %s {part} 2>/dev/null || '
            f'{{ [ ! -e {part} ] && printf "%s\\n" -1; }} || exit 74; '
            f'elif [ -e {part} ]; then exit 73; else printf "%s\\n" -1; fi; '
            f'if [ -L {apk} ]; then exit 72; '
            f'elif [ -f {apk} ]; then printf "1\\n"; '
            f'elif [ -e {apk} ]; then exit 73; else printf "0\\n"; fi'
        )
        self.timeout, self.samples, self.error = timeout, [], None
        self.stop = threading.Event()
        self.thread = None

    def snapshot(self):
        started = time.monotonic()
        output = subprocess.check_output(["adb", "shell", self.script], text=True,
                                         stderr=subprocess.STDOUT, timeout=self.ADB_TIMEOUT)
        finished = time.monotonic()
        values = output.splitlines()
        assert len(values) == 2 and re.fullmatch(r"-1|[0-9]+", values[0]) and values[1] in ("0", "1"), (
            "Malformed read-only full OTA observation")
        length, published = int(values[0]), values[1] == "1"
        assert -1 <= length <= self.size, "Full OTA partial exceeds the authenticated asset size"
        self.samples.append({"started": started, "finished": finished,
                             "part": length >= 0, "part_bytes": length, "apk": published,
                             "received": length == self.size or published})

    def finish(self, activated_at):
        self.stop.set()
        if self.thread is not None:
            self.thread.join(self.ADB_TIMEOUT + 1)
            assert not self.thread.is_alive(), "The bounded full OTA observer did not retire"
        result = {
            "status": "incomplete", "clock": "host monotonic; ADB read intervals",
            "precision": "bounded intervals only; no exact network or verification point estimates",
            "scope": "Android full APK acquisition then SHA/package/certificate verification; no reconstruction; excludes permission/installer",
            "poll_interval_seconds": self.POLL_SECONDS, "adb_timeout_seconds": self.ADB_TIMEOUT,
            "snapshot_count": len(self.samples), "partial_file_seen": any(s["part"] for s in self.samples),
            "complete_partial_file_seen": any(s["part_bytes"] == self.size for s in self.samples),
            "distinct_partial_sizes": len({s["part_bytes"] for s in self.samples if s["part"]}),
            "payload_identity_verified": False,
        }
        if self.error or activated_at is None:
            result["reason"] = self.error or "Update action was not dispatched successfully"
            return result

        def boundary(key):
            first = next((i for i, sample in enumerate(self.samples) if sample[key]), None)
            if first is None or first == 0 or any(not sample[key] for sample in self.samples[first:]):
                return None
            absent, present = self.samples[first - 1], self.samples[first]
            if present["finished"] <= activated_at:
                return None
            return {"lower_seconds": max(0, absent["started"] - activated_at),
                    "upper_seconds": present["finished"] - activated_at}

        apk = boundary("apk")
        if apk is None:
            result["reason"] = "Missing or non-monotonic verified APK publication boundary"
            return result
        result["full_download_and_verification"] = apk
        if not result["complete_partial_file_seen"]:
            result.update({"status": "combined_only", "reason": "Complete .part was renamed between observations; phases cannot be separated"})
            return result
        received = boundary("received")
        if received is None or apk["upper_seconds"] < received["lower_seconds"]:
            result["reason"] = "Missing or inconsistent full acquisition boundary"
            return result
        verification = {"lower_seconds": max(0, apk["lower_seconds"] - received["upper_seconds"]),
                        "upper_seconds": apk["upper_seconds"] - received["lower_seconds"]}
        for bounds in (received, verification, apk):
            bounds["uncertainty_seconds"] = bounds["upper_seconds"] - bounds["lower_seconds"]
        result.update({"status": "bounded" if verification["lower_seconds"] > 0 else "overlapping_bounds",
                       "full_apk_acquisition": received, "apk_verification": verification})
        return result


def wait_unknown_source(ui, deadline, receipt, allow_settings_button=False):
    last_stage = None
    stages = []
    while time.monotonic() < deadline:
        tree = ui.tree()
        switch = source_switch(tree, receipt["install_source"])
        if switch is not None:
            assert switch.get("checked") == "false", "Source permission was not revoked"
            ui.capture("install-source-permission-denied", tree)
            receipt["observed_download_stages"] = stages
            return
        if allow_settings_button:
            button = system_action(tree, ("Settings", "Настройки"))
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


def verify_install_source_permission(ui, receipt):
    source = receipt["install_source"]
    assert (source == PACKAGE or source in FILES_PACKAGES or
            (source == TV_SOURCE_PACKAGE and receipt.get("tv_test_file_source") is True)), "Unexpected installation source"
    # Read the effective operation for the exact user/package that opened the
    # APK. The only grant is the preceding user-facing Settings action.
    output = adb("shell", "appops", "get", "--user", "0", source, "REQUEST_INSTALL_PACKAGES")
    (ui.evidence / "install-source-appops.txt").write_text(source + "\n" + output + "\n")
    modes = re.findall(r"(?:^|\n)\s*(?:Uid mode:\s*)?REQUEST_INSTALL_PACKAGES:\s*(\w+)", output)
    assert modes and all(mode == "allow" for mode in modes), (
        "Android did not allow REQUEST_INSTALL_PACKAGES for the exact installation source")
    receipt["install_source_permission_verified"] = {"package": source, "user": 0, "mode": "allow"}


def grant_source_and_return(ui, receipt):
    tree = ui.tree()
    switch = source_switch(tree, receipt["install_source"])
    assert switch is not None and switch.get("checked") == "false"
    ui.tap_node(switch)
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        tree = ui.tree()
        observed_at = time.monotonic()
        button = system_action(tree, ("Install", "Update", "Установить", "Обновить"))
        if button is not None and Ui.visible_bounds(button) is not None:
            verify_install_source_permission(ui, receipt)
            ui.capture("install-source-automatic-return", tree)
            receipt["permission_return_mode"] = "automatic-return"
            receipt["permission_return_at"] = observed_at
            return
        checked = source_switch(tree, receipt["install_source"])
        if checked is not None and checked.get("checked") == "true":
            verify_install_source_permission(ui, receipt)
            ui.capture("install-source-permission-granted", tree)
            # Capturing evidence/read-only verification takes time. Refresh
            # before Back so an automatic return during that work cannot
            # dismiss the genuine installer using a stale Settings snapshot.
            latest = ui.tree()
            checked = source_switch(latest, receipt["install_source"])
            button = system_action(latest, ("Install", "Update", "Установить", "Обновить"))
            if button is not None and Ui.visible_bounds(button) is not None:
                receipt["permission_return_mode"] = "automatic-return"
                receipt["permission_return_at"] = time.monotonic()
                ui.capture("install-source-automatic-return", latest)
                return
            if checked is not None and checked.get("checked") == "true":
                receipt["permission_return_mode"] = "back"
                receipt["permission_return_at"] = time.monotonic()
                adb("shell", "input", "keyevent", "KEYCODE_BACK")
                return
        time.sleep(.3)
    raise AssertionError("Android did not show a granted source switch or return to the real installer")


def finish_system_install(ui, info, receipt):
    deadline = time.monotonic() + 120
    confirmed_at = None
    while time.monotonic() < deadline:
        if installed() == (info["version"], info["version_code"]):
            completed = time.monotonic()
            receipt["permission_return_to_installed_seconds"] = completed - receipt["permission_return_at"]
            receipt["operation_to_installed_seconds"] = completed - receipt["operation_started"]
            receipt["system_confirmation_required"] = confirmed_at is not None
            if confirmed_at is not None:
                receipt["confirmation_to_installed_seconds"] = completed - confirmed_at
            ui.capture("android-install-complete")
            paths = adb("shell", "pm", "path", PACKAGE).splitlines()
            assert len(paths) == 1 and paths[0].startswith("package:")
            assert adb("shell", "sha256sum", paths[0].removeprefix("package:")).split()[0] == info["sha256"]
            receipt["installed_apk_sha256"] = info["sha256"]
            if ui.remote:
                result_action = system_action(ui.tree(), ("Open", "Открыть", "Done", "Готово"))
                if result_action is not None:
                    receipt["installer_result_remote_action"] = result_action.get("text")
                    ui.tap_node(result_action)
            return
        tree = ui.tree()
        # The app's own "Обновить" button is never a fallback. Permission
        # return must reach the genuine Android installer without a second tap.
        button = system_action(tree, ("Install", "Update", "Установить", "Обновить"))
        if button is not None and confirmed_at is None:
            ui.capture("android-install-confirmation", tree)
            confirmed_at = ui.tap_node(button)
            receipt["permission_return_to_confirmation_seconds"] = confirmed_at - receipt["permission_return_at"]
        time.sleep(.3)
    ui.capture("android-install-timeout")
    raise AssertionError("Permission return did not install the exact APK through Android")


def seed_pending_operation(target, info, directory):
    # The app is stopped while its narrowly scoped synthetic fixture is
    # written. Production signature/hash/version checks remain intact.
    adb("shell", "am", "force-stop", PACKAGE)
    app_uid = installed_app_uid()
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


def verify_prepared_ota(info, patch, receipt, require_full=False):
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
    if require_full:
        assert patch is None
        events = json.loads(read_prefs("phantom_diagnostics").get("recent_events", "[]"))
        messages = [item.get("reason", "") for item in events]
        expected = f"APK {info['bytes'] // 1048576} МиБ; средняя скорость "
        assert any(message.startswith(expected) for message in messages), "No successful ordinary full APK download event"
        assert not any(message.startswith("Delta OTA:") or "Delta недоступна" in message or
                       "Delta пропущена" in message for message in messages), (
            "The nominal full scenario unexpectedly attempted a delta")
        receipt["verified_full_asset_bytes"] = info["bytes"]
        receipt["verified_full_asset_sha256"] = info["sha256"]
        receipt["download_byte_scope"] = "verified Android full payload size; excludes HTTP/TLS headers and retransmission"


def verify_retained_ui(ui, selected, inspect_private=True):
    adb("shell", "am", "start", "-W", "-n", ACTIVITY)
    ui.wait("Главная")
    ui.tap("Главная")
    ui.scroll_to(FIXTURE_NAME)
    ui.scroll_to("Убрать из избранного")
    ui.scroll_to("OtaOtherOwner")
    if inspect_private:
        assert selection() == selected, "OTA changed selection, favorites or theme"
    ui.capture("retained-subscriptions-favorite")
    ui.tap("Настройки")
    ui.wait("Светлая")
    ui.capture("retained-theme")


def tv_backup_identity(data, suffix, selected):
    if suffix == ".json":
        legacy = json.loads(data)
        assert (legacy["format"], legacy["version"]) == ("phantom-backup", 2)
        records, settings, device_id = legacy["subscriptions"], legacy["settings"], legacy.get("deviceId")
    else:
        assert suffix == ".zip"
        with zipfile.ZipFile(io.BytesIO(data)) as archive:
            assert sum(entry.file_size for entry in archive.infolist()) <= 2 * 1024 * 1024
            assert archive.testzip() is None
            expected = ["manifest.json", "subscriptions/0.json", "subscriptions/1.json"]
            assert archive.namelist() == expected, "OTA did not retain both fixture subscriptions"
            manifest = json.loads(archive.read(expected[0]))
            assert (manifest["format"], manifest["version"], manifest["backupVersion"], manifest["count"]) == (
                "phantom-backup-archive", 1, 2, 2)
            records = [json.loads(archive.read(name)) for name in expected[1:]]
            settings, device_id = manifest["settings"], manifest.get("deviceId")
    assert len(records) == 2 and {record["title"] for record in records} == {FIXTURE_NAME, "OtaOtherOwner"}
    assert sum(len(record["servers"]) for record in records) == 2
    for record in records:
        server = record["servers"][0]
        assert server["name"] == record["title"]
        port = 443 if server["name"] == FIXTURE_NAME else 8443
        assert server["raw"] == f"vless://00000000-0000-4000-8000-000000000001@192.0.2.1:{port}#{server['name']}"
    owner = next(record for record in records if record["title"] == selected["server_label"])
    server = owner["servers"][0]
    assert settings["selected_subscription_id"] == owner["id"]
    assert settings["selected_server_id"] == server["id"]
    assert set(settings["favorite_servers"]) == {owner["id"] + ":" + server["id"]}
    assert settings["theme"] == selected["theme"]
    identity = {
        "deviceId": device_id,
        "owners": sorted(({"id": record["id"], "title": record["title"], "source": record["source"],
                           "selectedServerId": record.get("selectedServerId"),
                           "servers": sorted(record["servers"], key=lambda item: item["id"])}
                          for record in records), key=lambda item: item["id"]),
        "selection": {key: settings[key] for key in ("selected_subscription_id", "selected_server_id", "theme")},
        "favorites": sorted(settings["favorite_servers"]),
    }
    return hashlib.sha256(json.dumps(identity, sort_keys=True, separators=(",", ":"),
                                    ensure_ascii=False).encode()).hexdigest()


def verify_tv_public_backup(ui, selected, evidence_name):
    """Compare ordinary exports across JSON/ZIP; never read an app-private fallback."""
    ui.tap("Настройки")
    ui.tap_node(ui.scroll_to("Резервная копия"))
    ui.tap("Сохранить резервную копию")
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        tree = ui.tree()
        saved = [node.get("text", "") for node in tree.iter("node")
                 if node.get("package") == PACKAGE and "Сохранено:" in node.get("text", "")]
        names = re.findall(r"Загрузки/Phantom/(phantom-backup-[0-9]+\.(?:json|zip))", "\n".join(saved))
        if len(names) == 1:
            ui.capture(evidence_name, tree)
            break
        assert not saved, "The previous app exported only an app-private fallback; public before/after evidence is unavailable"
        time.sleep(.25)
    else:
        raise AssertionError("The TV did not export a completed public backup")
    path = "/sdcard/Download/Phantom/" + names[0]
    size = adb("shell", "stat", "-c", "%s", path)
    assert size.isdigit() and 0 < int(size) <= 2 * 1024 * 1024
    data = subprocess.check_output(["adb", "exec-out", "cat", path], timeout=15)
    sha = hashlib.sha256(data).hexdigest()
    assert len(data) == int(size) and adb("shell", "sha256sum", path).split()[0] == sha
    semantic_sha = tv_backup_identity(data, Path(path).suffix, selected)
    # On the pinned .47 TV the hardware BACK exits the Activity from this
    # export subpage (actual launcher XML in the previous failed run). Use
    # its own accessible Settings return action via real D-pad focus.
    ui.tap("К настройкам")
    ui.wait("Вкладка Настройки", packages={PACKAGE})
    assert ui.named(ui.tree(), "Сохранить резервную копию", {PACKAGE}) is None, "Backup subpage did not close"
    # Neither contents nor device/profile IDs are written to CI artifacts.
    return {"path": path, "bytes": len(data), "sha256": sha, "semantic_sha256": semantic_sha,
            "subscriptions": 2, "servers": 2, "verified_selected_owner_server_favorite_theme": True}


def verify_geo_assets_after_ui_start(ui, apk, version_code, *, legacy):
    from ci_geo_assets_proof import ASSET_ROOT, NAMES, verify_runtime_assets
    ui.tap("Главная")
    # The pinned .47 test endpoint is deliberately non-routable. Its
    # START can finish with the ordinary terminal error between XML dumps.
    # Only for a fresh .47 baseline, independently prove that START caused
    # both assets to materialize; never count a pre-existing file as proof.
    cold_legacy = legacy and version_code == 74
    if cold_legacy:
        absence = " && ".join(shlex.join(["test", "!", "-e", ASSET_ROOT + "/" + name]) for name in NAMES)
        assert adb("shell", absence + " && echo cold-legacy") == "cold-legacy", "Legacy geo files pre-exist START"
    consent_accepted = False
    observed_legacy_terminal = False
    ui.tap("Подключить VPN")
    failure = None
    try:
        deadline = time.monotonic() + 20
        while time.monotonic() < deadline:
            tree = ui.tree()
            consent = next((node for node in tree.iter("node")
                            if node.get("package") == "com.android.vpndialogs"
                            and node.get("resource-id") == "android:id/button1"
                            and node.get("enabled", "true") == "true"), None)
            if consent is not None:
                ui.capture(f"geo-{version_code}-vpn-permission", tree)
                ui.tap_node(consent)
                consent_accepted = True
                continue
            # .47 phone ConnectionPage has a disabled spinner and the exact
            # visible status "Подключение…" rather than .49's cancel action.
            # Only the pinned legacy baseline may use that observed START state;
            # verify_runtime_assets still checks both actual installed-file hashes.
            start_names = ("Отменить подключение", "Отключить VPN")
            if legacy and version_code == 74:
                start_names += ("Подключение…",)
            if any(ui.named(tree, name, {PACKAGE}) is not None for name in start_names):
                ui.capture(f"geo-{version_code}-ordinary-start", tree)
                break
            if (cold_legacy and consent_accepted and
                    ui.named(tree, "Соединение не установлено", {PACKAGE}) is not None and
                    ui.named(tree, "Причина ошибки", {PACKAGE}) is not None and
                    ui.named(tree, "Подключить VPN", {PACKAGE}) is not None):
                links = adb("shell", "ip", "-o", "link", "show", timeout=8)
                assert not re.search(r"(?m)^\d+:\s+tun\d+(?:@[^:]+)?:", links), "Legacy error left a VPN interface"
                assert PACKAGE not in adb("logcat", "-b", "crash", "-d", "-t", "100", timeout=5), "Legacy app crashed"
                assert PACKAGE not in adb("shell", "dumpsys", "activity", "lastanr", timeout=5), "Legacy app ANR"
                observed_legacy_terminal = True
                ui.capture("geo-74-consented-start-terminal", tree)
                break
            time.sleep(.25)
        else:
            raise AssertionError("The ordinary VPN START did not reach its active/cancellable state")
        # The reserved fixture cannot provide VPN egress. Asset installation
        # happens during preparation, so Connected is deliberately not a gate.
        # A terminal .47 error is not evidence on its own: both actual files
        # must have appeared from the cold state and match the pinned APK.
        result = verify_runtime_assets(apk, version_code, legacy=legacy)
        if observed_legacy_terminal:
            result["start_evidence"] = "cold assets, ordinary consent and terminal no-TUN error; both exact hashes"
        return result
    except BaseException as error:
        failure = error
        raise
    finally:
        try:
            if legacy and version_code == 74:
                # The .47 spinner is intentionally disabled while connecting.
                # Wait for the normal STOP control or terminal connection error
                # from the reserved endpoint; never use force-stop as a pass.
                deadline = time.monotonic() + 45
                while True:
                    tree = ui.tree()
                    stop = ui.named(tree, "Отключить VPN", {PACKAGE})
                    if stop is not None:
                        ui.tap_node(stop)
                        ui.wait("Отключено", seconds=45, packages={PACKAGE})
                        break
                    if any(ui.named(tree, name, {PACKAGE}) is not None
                           for name in ("Отключено", "Соединение не установлено")):
                        links = adb("shell", "ip", "-o", "link", "show", timeout=8)
                        if not re.search(r"(?m)^\d+:\s+tun\d+(?:@[^:]+)?:", links):
                            ui.capture("geo-74-legacy-terminal-no-tun", tree)
                            break
                    assert time.monotonic() < deadline, "Legacy geo START did not reach STOP or a terminal no-TUN state"
                    time.sleep(.25)
            else:
                tree = ui.tree()
                stop = next((node for name in ("Отменить подключение", "Отключить VPN")
                             if (node := ui.named(tree, name, {PACKAGE})) is not None), None)
                if stop is not None:
                    ui.tap_node(stop)
                ui.wait("Отключено", seconds=45, packages={PACKAGE})
        except Exception as stop_error:
            # Cleanup only this disposable app after a failed UI STOP. This
            # never turns a failed check into a successful proof.
            try:
                adb("shell", "am", "force-stop", PACKAGE)
            except Exception as cleanup_error:
                stop_error.add_note("Disposable cleanup also failed: " + str(cleanup_error))
            if failure is None:
                raise
            failure.add_note("Geo-assets UI STOP failed: " + str(stop_error))


def device_form_factor(requested):
    features = adb("shell", "pm", "list", "features")
    television = "android.software.leanback" in features
    size, density = adb("shell", "wm", "size"), adb("shell", "wm", "density")
    assert "Override" not in size and "Override" not in density, "Use a real AVD profile, not a resized phone"
    dimensions = re.search(r"Physical size:\s*(\d+)x(\d+)", size)
    dpi = re.search(r"Physical density:\s*(\d+)", density)
    assert dimensions and dpi, "Cannot verify emulator display geometry"
    short_dp = min(map(int, dimensions.groups())) * 160 / int(dpi.group(1))
    actual = "tv" if television else "tablet" if short_dp >= 600 else "phone"
    assert actual == requested, f"Requested {requested} proof is running on an actual {actual} AVD"
    return {"form_factor": actual, "leanback": television,
            "physical_size": dimensions.group(0), "physical_density": int(dpi.group(1)),
            "smallest_width_dp": short_dp}


def files_directory_intent():
    return ("-a", "android.intent.action.VIEW", "-t", "vnd.android.document/directory",
            "-d", "content://com.android.externalstorage.documents/document/primary%3ADownload")


def run(args, receipt, ui, folder):
    assert adb("shell", "getprop", "ro.kernel.qemu") == "1", "Only disposable CI emulators are allowed"
    assert int(adb("shell", "getprop", "ro.build.version.sdk")) >= 26
    receipt["disposable_emulator_verified"] = True
    geometry = device_form_factor(args.form_factor)
    if args.mode == "published-full":
        assert args.form_factor == "phone", "Full Android acquisition proof is scoped to the rooted phone AVD"
    ui.remote = args.form_factor == "tv"
    receipt["device"] = {key: adb("shell", "getprop", prop) for key, prop in (
        ("sdk", "ro.build.version.sdk"), ("release", "ro.build.version.release"),
        ("fingerprint", "ro.build.fingerprint"), ("abis", "ro.product.cpu.abilist"),
        ("build_type", "ro.build.type"), ("debuggable", "ro.debuggable"))}
    receipt["device"].update(page_size())
    receipt["device"].update(geometry)
    ui_only_tv = args.form_factor == "tv" and args.mode in ("published", "fresh-full")
    if ui_only_tv:
        receipt["adb_root_attempted"] = False
        receipt["adb_shell_uid"] = adb("shell", "id", "-u")
        receipt["data_verification_scope"] = (
            "visible UI and an ordinary public backup; private preferences/cache are not read"
            if args.mode == "published" else "visible fresh app startup; no prior user data")
        receipt["delivery_verification_scope"] = (
            "public OTA UI and exact installed APK; no private payload/delta reconstruction measurement"
            if args.mode == "published" else "public full APK host download and real Android Files/installer UI")
    else:
        # Synthetic persisted operations and private-cache proofs still
        # require a standard rooted disposable AVD, including on television.
        require_root(receipt)
    sdk = Path(os.environ["ANDROID_HOME"]) / "build-tools/35.0.0"
    info = apk_info(args.target, sdk)
    assert info["sha256"] == args.target_sha256, "Target is not the accepted exact signed candidate"
    receipt["target"] = info
    if args.verify_geo_assets:
        assert (args.mode, args.form_factor, info["version"], info["version_code"]) == (
            "published", "phone", "0.3.49", 76), "Geo-assets proof requires the official .47 to .49 phone OTA"
    if args.mode == "fresh-full":
        resolver = adb("shell", "cmd", "package", "resolve-activity", "--brief", *files_directory_intent())
        components = [line for line in resolver.splitlines() if re.fullmatch(r"[\w.]+/[\w.$]+", line)]
        stock_files = len(components) == 1 and components[0].split("/", 1)[0] in FILES_PACKAGES
        if stock_files:
            receipt["files_activity"] = components[0]
        else:
            assert ui_only_tv and args.tv_test_file_source, (
                "This image has no supported Android Files entry for a normal first APK installation; "
                "ADB install is not a substitute for this user-facing proof")
            receipt["tv_test_file_source"] = True
            receipt["stock_files_available"] = False
            receipt["delivery_verification_scope"] = (
                "public APK host download; disposable read-only file-source activity, real D-pad and Android permission/installer; not stock Files")
    if installed() is not None:
        assert args.reset_fixture, "Use a fresh AVD or explicitly allow disposable fixture replacement"
        adb("uninstall", PACKAGE)
    if args.mode == "fresh-full":
        asset = bind_release(info, public_release())
        full = folder / "phantom-public-full.apk"
        receipt["public_full_host_download_seconds"] = download(
            asset["browser_download_url"], full, info["bytes"], info["sha256"])
        assert apk_info(full, sdk) == info
        if receipt.get("tv_test_file_source"):
            from ci_tv_install_source import prepare_source
            # This installs ONLY the small file-source fixture via ADB. The
            # actual Phantom target is opened through its ordinary visible
            # file entry and installed only by the genuine system installer.
            receipt["file_source_fixture"] = prepare_source(full, info["sha256"], sdk, adb)
            source = TV_SOURCE_PACKAGE
            adb("shell", "appops", "set", source, "REQUEST_INSTALL_PACKAGES", "deny")
            adb("shell", "am", "start", "-W", "-n", source + "/.OpenActivity")
            entry = ui.wait("Phantom-public-full.apk", packages={source})
        else:
            destination = "/sdcard/Download/Phantom-public-full.apk"
            started = time.monotonic()
            adb("push", str(full), destination)
            receipt["adb_transport_seconds"] = time.monotonic() - started
            assert adb("shell", "sha256sum", destination).split()[0] == info["sha256"]
            adb("shell", "am", "start", "-W", *files_directory_intent())
            entry = ui.wait("Phantom-public-full.apk")
            source = entry.get("package")
            assert source in FILES_PACKAGES
            adb("shell", "appops", "set", source, "REQUEST_INSTALL_PACKAGES", "deny")
        receipt["install_source"] = source
        receipt["operation_started"] = ui.tap_node(entry)
        wait_unknown_source(ui, time.monotonic() + 45, receipt, allow_settings_button=True)
    else:
        assert args.previous is not None, "The OTA modes require the previous official APK"
        previous = apk_info(args.previous, sdk)
        bind_release(previous, public_release("v" + previous["version"]))
        assert info["version_code"] > previous["version_code"], "A real newer signed version is required"
        if args.mode == "published-full":
            assert (previous["version"], previous["version_code"], previous["sha256"]) == (
                "0.3.44", 71, "8fe1be621bdb2a7acf50180db4ba3df32ff0f7a23efdb417cd8c105f444028e5"), (
                "Full proof requires the pinned official .44 updater without a matching latest delta")
        if args.verify_geo_assets:
            assert (previous["version"], previous["version_code"]) == ("0.3.47", 74)
        receipt["updater_under_test"] = previous
        stage_previous(args.previous, previous, receipt)
        # Android TV API30 kills the package when REQUEST_INSTALL_PACKAGES
        # changes (confirmed ApplicationExitInfo, reason 13). Set the cold
        # permission state before any baseline UI work, not after export.
        if ui_only_tv:
            adb("shell", "appops", "set", PACKAGE, "REQUEST_INSTALL_PACKAGES", "deny")
        selected = seed_ui_data(ui, (previous["version"], previous["version_code"]),
                                inspect_private=not ui_only_tv)
        if ui_only_tv:
            receipt["public_backup_before"] = verify_tv_public_backup(
                ui, selected, "before-update-public-backup")
        if args.verify_geo_assets:
            network(True)
            receipt["geo_assets_before"] = verify_geo_assets_after_ui_start(
                ui, args.previous, previous["version_code"], legacy=True)
            # Keep the physical network that was already restored for the
            # cold geo-assets START/STOP. Do not bounce Wi-Fi again just
            # before the real release metadata request.
        receipt["install_source"] = PACKAGE
        if not ui_only_tv:
            adb("shell", "appops", "set", PACKAGE, "REQUEST_INSTALL_PACKAGES", "deny")
        patch = None
        if args.mode in ("published", "published-full"):
            release = public_release()
            full_asset = bind_release(info, release)
            delta_name = f"phantom-delta-from-v{previous['version']}.apkdelta"
            if args.mode == "published-full":
                assert not any(asset["name"] == delta_name for asset in release["assets"]), (
                    "The ordinary updater would select a matching delta; this is not a full-download scenario")
                receipt["public_full_delivery"] = {
                    "source": "ordinary Android updater; no target/payload staging",
                    "url": full_asset["browser_download_url"], "digest": full_asset["digest"],
                    "bytes": full_asset["size"], "absent_delta_asset": delta_name,
                }
            else:
                patch = release_asset(release, delta_name)
                assert 92 <= patch["size"] < info["bytes"] * .8, "Published delta is not eligible for the normal app path"
            ui.tap("Настройки")
            ui.tap_node(ui.scroll_to("О приложении"))
            network(True)
            # Observe the actual default network before asking the app to
            # query GitHub. No HTTP interception, cache seeding or retry tap.
            deadline = time.monotonic() + 30
            while True:
                connectivity = adb("shell", "dumpsys", "connectivity", timeout=8)
                active = re.search(r"(?m)^\s*Active default network:\s*(\d+)\s*$", connectivity)
                if active is not None:
                    break
                assert time.monotonic() < deadline, "Android has no physical default network before update check"
                time.sleep(.25)
            (ui.evidence / "before-update-connectivity.txt").write_text(connectivity)
            if ui_only_tv:
                # The production TV user image denies shell netlink access.
                # Use the actual ConnectivityService current network records,
                # not historical network requests, to establish no active VPN.
                current = connectivity.split("Current Networks:", 1)
                assert len(current) == 2, "Missing current network records"
                records = re.findall(r"(?m)^\s*NetworkAgentInfo\{[^\n]+", current[1].split("Restrict background:", 1)[0])
                assert records, "Missing live network agents"
                default_records = [line for line in records if re.search(r"\bnetwork\{" + active.group(1) + r"\}", line)]
                assert len(default_records) == 1 and "NOT_VPN" in default_records[0], "Default network is not physical"
                assert all("NOT_VPN" in line and not re.search(r"InterfaceName:\s*tun\d+\b", line) for line in records), "A fixture VPN is still active during OTA"
            else:
                assert not re.search(r"(?m)^\d+:\s+tun\d+(?:@[^:]+)?:", adb("shell", "ip", "-o", "link", "show", timeout=8)), "A fixture VPN is still active during OTA"
            ui.tap_node(ui.scroll_to("Проверить обновление приложения"))
            deadline = time.monotonic() + 60
            while True:
                tree = ui.tree()
                if ui.named(tree, "Обновление Phantom", {PACKAGE}) is not None:
                    break
                for error_label in ("Не удалось проверить обновления. Проверьте соединение.", "Установлена актуальная версия"):
                    if ui.named(tree, error_label, {PACKAGE}) is not None:
                        ui.capture("update-check-terminal-message", tree)
                        raise AssertionError("Android update check returned: " + error_label)
                if time.monotonic() >= deadline:
                    ui.capture("update-check-timeout", tree)
                    raise AssertionError("Missing visible UI element: Обновление Phantom")
                time.sleep(.3)
            ui.wait("Версия " + info["version"])
            ui.capture("official-update-offer")
            update_button = ui.wait("Обновить")
            observer = (FullOtaPhaseObserver(info, args.timeout) if args.mode == "published-full" else
                        OtaPhaseObserver(info, patch, args.timeout)
                        if args.form_factor == "phone" and previous["version"] in ("0.3.45", "0.3.46", "0.3.47")
                        else None)
            phase_key = "android_full_phase_bounds" if args.mode == "published-full" else "android_delta_phase_bounds"
            try:
                if observer is not None:
                    observer.start()
                    if args.mode == "published-full":
                        assert observer.error is None, "Full download requires a confirmed cold Android cache: " + str(observer.error)
                        receipt["public_full_delivery"]["cold_cache_verified"] = True
                receipt["operation_started"] = ui.tap_node(update_button)
                wait_unknown_source(ui, time.monotonic() + args.timeout, receipt)
                permission_reached_at = time.monotonic()
            finally:
                if observer is not None:
                    receipt[phase_key] = observer.finish(receipt.get("operation_started"))
        else:
            seed_pending_operation(args.target, info, folder)
            adb("shell", "am", "start", "-W", "-n", ACTIVITY)
            ui.wait("Главная")
            receipt["operation_started"] = time.monotonic()
            adb("shell", "am", "start", "-W", "-a", "android.settings.MANAGE_UNKNOWN_APP_SOURCES",
                "-d", "package:" + PACKAGE)
            wait_unknown_source(ui, time.monotonic() + 45, receipt)
            permission_reached_at = time.monotonic()
        receipt["prepare_until_permission_seconds"] = permission_reached_at - receipt["operation_started"]
        if ui_only_tv:
            receipt["private_cache_verification"] = "not available in this user/UI-only TV scenario"
            if patch is not None:
                receipt["published_expected_delta_bytes"] = patch["size"]
                receipt["published_expected_delta_sha256"] = patch["digest"].removeprefix("sha256:")
        else:
            verify_prepared_ota(info, patch, receipt, require_full=args.mode == "published-full")
            if "android_delta_phase_bounds" in receipt:
                receipt["android_delta_phase_bounds"]["payload_identity_verified"] = True
            if "android_full_phase_bounds" in receipt:
                receipt["android_full_phase_bounds"]["payload_identity_verified"] = True
                assert receipt["android_full_phase_bounds"]["status"] in ("bounded", "overlapping_bounds", "combined_only"), (
                    "The cold full download did not produce valid Android acquisition observations")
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
    grant_source_and_return(ui, receipt)
    finish_system_install(ui, info, receipt)
    if args.mode != "fresh-full":
        verify_retained_ui(ui, selected, inspect_private=not ui_only_tv)
        if ui_only_tv:
            receipt["public_backup_after"] = verify_tv_public_backup(
                ui, selected, "after-update-public-backup")
            assert receipt["public_backup_before"]["semantic_sha256"] == receipt["public_backup_after"]["semantic_sha256"], (
                "OTA changed public-backup profile/device IDs, data, selection, favorites or theme")
        receipt["retained_selection_favorite_subscriptions_theme"] = True
        if args.verify_geo_assets:
            from ci_geo_assets_proof import verify_runtime_assets
            receipt["geo_assets_after"] = verify_geo_assets_after_ui_start(
                ui, args.target, info["version_code"], legacy=False)
            receipt["geo_assets_legacy_after"] = verify_runtime_assets(
                args.previous, previous["version_code"], legacy=True, wait_seconds=0)
            assert selection() == selected, "Geo-assets verification changed the user's selected data"
    else:
        adb("shell", "am", "start", "-W", "-n", ACTIVITY)
        ui.wait("Главная")
        ui.capture("fresh-official-app-started")
    receipt["success"] = True


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("published", "published-full", "resume-fixture", "fresh-full"))
    parser.add_argument("--target", required=True, type=Path)
    parser.add_argument("--target-sha256", required=True)
    parser.add_argument("--previous", type=Path)
    parser.add_argument("--form-factor", choices=("phone", "tablet", "tv"), default="phone",
                        help="actual AVD profile; TV uses verified D-pad focus for every UI action")
    parser.add_argument("--reset-fixture", action="store_true")
    parser.add_argument("--kill-before-return", action="store_true")
    parser.add_argument("--verify-geo-assets", action="store_true",
                        help="verify old/new geo files through ordinary START/STOP on official .47 to .49 published phone OTA")
    parser.add_argument("--tv-test-file-source", action="store_true",
                        help="explicit alternate fresh TV proof when stock Files is absent; not a stock Files PASS")
    parser.add_argument("--timeout", type=int, default=600)
    parser.add_argument("--evidence", type=Path, default=Path("ota-install-evidence"))
    args = parser.parse_args()
    assert re.fullmatch(r"[a-f0-9]{64}", args.target_sha256)
    assert 30 <= args.timeout <= 1200
    assert not args.tv_test_file_source or (args.mode, args.form_factor) == ("fresh-full", "tv")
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
        cleanup_failure = None
        if receipt.get("disposable_emulator_verified"):
            try:
                network(True)
            except Exception as error:
                receipt["cleanup_error"] = str(error)
                receipt["success"] = False
                if "error" not in receipt:
                    receipt["error"] = "Failed to restore the emulator network: " + str(error)
                    cleanup_failure = error
        # Public fixture only: no profile stores, backup archives or private
        # preference contents are included in the evidence bundle.
        receipt.pop("operation_started", None)
        receipt.pop("permission_return_at", None)
        receipt["input_mode"] = "dpad" if ui.remote else "touch"
        if ui.remote:
            receipt["verified_remote_center_actions"] = len(ui.remote_actions)
            (ui.evidence / "remote-actions.json").write_text(json.dumps(ui.remote_actions, indent=2, ensure_ascii=False) + "\n")
        (ui.evidence / "result.json").write_text(json.dumps(receipt, indent=2, ensure_ascii=False) + "\n")
        print("PHANTOM_OTA_UI " + json.dumps(receipt, ensure_ascii=False), flush=True)
        if cleanup_failure is not None:
            raise cleanup_failure


if __name__ == "__main__":
    main()
