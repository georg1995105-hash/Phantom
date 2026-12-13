"""Verify the signed production upgrade and its four destinations on the CI emulator."""
from pathlib import Path
import hashlib
import ipaddress
import os
import re
import json
import secrets
import shlex
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
import urllib.request
from ci_verify_installed_native import verify_native
from ci_endpoint_proof import processes, tunnels, persisted_state, tcp_probe, udp_dns_probe
from ci_upgrade_support import fresh_ui_xml as dump_fresh_ui, wait_for_verified_main_exit

PACKAGE = "xyz.wraithnet.phantom"
ACTIVITY = PACKAGE + "/.MainActivity"
TILE_COMPONENT = PACKAGE + "/.service.PhantomQuickTileService"
BASELINE_CODE = int(os.environ.get("PHANTOM_UPGRADE_BASELINE_CODE", "55"))
BASELINE_NAME = os.environ.get("PHANTOM_UPGRADE_BASELINE_NAME", "0.3.28")


def adb(*args):
    return subprocess.check_output(["adb", *args], text=True)


def fresh_ui_xml(package, allow_missing=False):
    # Retry only the Android 17 UIAutomator *process* connection timeout.
    # Require fresh XML after the retry. Never accept an application crash or ANR.
    try:
        return dump_fresh_ui(package, allow_missing=allow_missing)
    except subprocess.CalledProcessError as error:
        if error.returncode != 137 or error.cmd[:4] != ["adb", "shell", "uiautomator", "dump"]:
            raise
        crash = adb("logcat", "-b", "crash", "-d", "-t", "100")
        if ("Timeout while connecting UiAutomation@" not in crash or
                "com.android.commands.uiautomator.DumpCommand.run" not in crash or
                package in crash or package in adb("shell", "dumpsys", "activity", "lastanr")):
            raise
        print("Retrying UIAutomator after verified shell connection timeout", flush=True)
        time.sleep(2)
        return dump_fresh_ui(package, allow_missing=allow_missing)


def report_crash(kind, error, traceback):
    sys.__excepthook__(kind, error, traceback)
    print(adb("logcat", "-b", "crash", "-d", "-t", "180"), flush=True)
    print(adb("shell", "dumpsys", "activity", "exit-info", PACKAGE)[:5000], flush=True)


sys.excepthook = report_crash


def node(label, attempts=8, allow_legacy_update_prompt=False, *, forbidden=None,
         legacy_base=(BASELINE_CODE, BASELINE_NAME)):
    launcher_recovered = False
    legacy_prompt_dismissed = False
    root = None
    # Native JNI tests can temporarily exhaust the shared CI emulator and
    # cause a SYSTEM launcher ANR (Pixel Launcher or AOSP Quickstep). Verify
    # that the focused ANR window belongs to a known launcher package before
    # dismissing it. Never suppress Phantom ANRs or missing UI assertions.
    for _ in range(max(attempts, 20) if label == "UpgradeCheck" else attempts):
        xml = fresh_ui_xml(PACKAGE, allow_missing=True)
        if xml is None:
            time.sleep(.5)
            continue
        root = ET.fromstring(xml)
        if forbidden is not None:
            assert not any(forbidden in (item.get("text"), item.get("content-desc"))
                           for item in root.iter("node") if item.get("package") == PACKAGE), (
                f"Unexpected visible {forbidden!r} while switching the active VPN")
        for item in root.iter("node"):
            values = (item.get("text", "") + "\n" + item.get("content-desc", "")).splitlines()
            if label in values:
                return item
        visible_text = " ".join((item.get("text") or "") for item in root.iter("node"))
        if allow_legacy_update_prompt and not legacy_prompt_dismissed:
            app_nodes = [item for item in root.iter("node") if item.get("package") == PACKAGE]
            texts = {item.get("text", "") for item in app_nodes}
            required = {"Обновление Phantom", "Позже", "Обновить"}
            versions = [match for text in texts if
                        (match := re.fullmatch(r"Версия (\d{1,3})\.(\d{1,3})\.(\d{1,3})", text))]
            if (required <= texts and len(versions) == 1 and
                    tuple(map(int, versions[0].groups())) > tuple(map(int, legacy_base[1].split(".")))):
                assert installed_version() == legacy_base, "Historical OTA prompt is only expected on the baseline"
                path = Path("upgrade-screens")
                path.mkdir(exist_ok=True)
                (path / "baseline-public-update-prompt.xml").write_text(ET.tostring(root, encoding="unicode"))
                screenshot("baseline-public-update-prompt")
                later = next(item for item in app_nodes if item.get("text") == "Позже")
                left, top, right, bottom = map(int, re.findall(r"\d+", later.get("bounds", "")))
                assert right > left and bottom > top
                adb("shell", "input", "tap", str((left + right) // 2), str((top + bottom) // 2))
                legacy_prompt_dismissed = True
                print("Dismissed the observed public " + ".".join(versions[0].groups()) +
                      f" update offer on baseline {legacy_base[1]} via Later", flush=True)
                continue
        known_launcher = ("Pixel Launcher isn't responding" in visible_text or
                          "Quickstep isn't responding" in visible_text)
        focused_window = adb("shell", "dumpsys", "window", "displays") if known_launcher else ""
        launcher_anr = re.search(
            r"mCurrentFocus=.*Application Not Responding: "
            r"(?:com\.android\.launcher3|com\.google\.android\.apps\.nexuslauncher)",
            focused_window,
        ) is not None
        if label == "UpgradeCheck" and not launcher_recovered and launcher_anr:
            dismiss = next((item for item in root.iter("node")
                if item.get("text") == "Close app"), None)
            if dismiss is not None:
                left, top, right, bottom = map(int, re.findall(r"\d+", dismiss.get("bounds", "")))
                adb("shell", "input", "tap", str((left + right) // 2),
                    str((top + bottom) // 2))
                adb("shell", "am", "start", "-W", "-n", ACTIVITY)
                launcher_recovered = True
        time.sleep(0.5)
    visible = [n.get("text") or n.get("content-desc") for n in root.iter("node")] if root is not None else []
    raise AssertionError(f"Missing UI element {label!r}, visible: {list(filter(None, visible))}")


def measured_rows(root):
    prefix = "Выбрать сервер "
    nodes = [n for n in root.iter("node") if n.get("package") == PACKAGE]
    rows = [(n.get("content-desc")[len(prefix):], tile_bounds(n)) for n in nodes
            if n.get("content-desc", "").startswith(prefix)]
    matched = set()
    for item in nodes:
        if not re.fullmatch(r"[1-9][0-9]* мс", item.get("text", "")):
            continue
        x, y, right, bottom = tile_bounds(item)
        owners = [name for name, (l, t, r, b) in rows if l <= x and t <= y and right <= r and bottom <= b]
        if len(owners) == 1:
            matched.add(owners[0])
    return matched


def wait_compact_latencies(min_count=2, attempts=30, required=()):
    """Verify numerical RTTs without old TCP/QUIC/VPN source prefixes."""
    last = []
    for _ in range(attempts):
        xml = fresh_ui_xml(PACKAGE, allow_missing=True)
        if xml is None:
            time.sleep(.5)
            continue
        root = ET.fromstring(xml)
        last = [(item.get("text") or "") for item in root.iter("node")]
        readings = [v for v in last if re.fullmatch(r"[1-9][0-9]* мс", v)]
        assert not any(re.match(r"^(?:VPN|TCP|QUIC) · ", v) for v in last), (
            "Legacy transport labels leaked into server UI"
        )
        # Compose exports the hit target and its contents as siblings.
        # Require a positive reading inside every named, non-overlapping hit target.
        measured = measured_rows(root)
        if len(measured) >= min_count and set(required) <= measured:
            print("Measured fixture rows:", sorted(measured), flush=True)
            return readings
        time.sleep(0.5)
    raise AssertionError(f"Expected {min_count} measured server pings, found {last[:40]}")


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


def tap(label):
    left, top, right, bottom = map(int, re.findall(r"\d+", node(label).get("bounds")))
    adb("shell", "input", "tap", str((left + right) // 2), str((top + bottom) // 2))


def tap_in_list(label):
    for _ in range(4):
        try:
            node(label, attempts=1)
        except AssertionError:
            adb("shell", "input", "swipe", "500", "1650", "500", "800", "320")
        else:
            tap(label)
            return
    tap(label)


def visible_after_scroll(label, max_swipes=6):
    """Prove a CTA is reachable in compact landscape/TV layouts, not only above the fold."""
    for attempt in range(max_swipes + 1):
        try:
            return node(label, attempts=1)
        except AssertionError:
            if attempt == max_swipes:
                raise
            root = ET.fromstring(fresh_ui_xml(PACKAGE))
            bounds = [list(map(int, re.findall(r"\d+", n.get("bounds", ""))))
                      for n in root.iter("node")]
            bounds = [b for b in bounds if len(b) == 4]
            assert bounds, "UI hierarchy has no bounds"
            width = max(b[2] for b in bounds)
            height = max(b[3] for b in bounds)
            assert width > 0 and height > 0, "Invalid Android display bounds"
            adb("shell", "input", "swipe", str(width // 2), str(int(height * .73)),
                str(width // 2), str(int(height * .27)), "360")


def show_servers():
    """Subscriptions start directly after Connected on the single Home page."""
    tap("Главная")
    # The decorative "Серверы" section label and duplicate current-country
    # card were deliberately removed. The Home tab resets scrolling to top.


def screenshot(name, include_ui=False):
    path = Path("upgrade-screens")
    path.mkdir(exist_ok=True)
    if include_ui:
        (path / (name + ".xml")).write_text(fresh_ui_xml(PACKAGE))
    (path / (name + ".png")).write_bytes(subprocess.check_output(["adb", "exec-out", "screencap", "-p"]))


def measured_full_install(apk, *flags):
    """Separate ADB transport from a local full PackageManager install, never incremental."""
    path = Path(apk)
    with path.open("rb") as source:
        digest = hashlib.file_digest(source, "sha256").hexdigest()
    staged = "/data/local/tmp/phantom-upgrade-" + digest[:16] + ".apk"
    transfer_started = time.monotonic()
    try:
        adb("push", str(path), staged)
        transfer_seconds = time.monotonic() - transfer_started
        assert adb("shell", "sha256sum", staged).split()[0] == digest, "APK changed in ADB transport"
        install_started = time.monotonic()
        output = adb("shell", "pm", "install", *flags, staged)
        install_seconds = time.monotonic() - install_started
        assert "Success" in output.splitlines(), "Local full APK installation failed: " + output
    except subprocess.CalledProcessError as error:
        # These commands contain only an official APK path, never profiles.
        # Preserve PackageManager's concrete reason (including ENOSPC).
        print(error.output or str(error), file=sys.stderr, flush=True)
        raise
    finally:
        subprocess.run(["adb", "shell", "rm", "-f", staged], capture_output=True, check=False)
    record = {"apk_sha256": digest, "apk_bytes": path.stat().st_size, "flags": list(flags),
              "adb_transfer_seconds": transfer_seconds, "package_manager_seconds": install_seconds}
    target = Path("upgrade-screens/install-timings.json")
    target.parent.mkdir(exist_ok=True)
    records = json.loads(target.read_text()) if target.exists() else []
    target.write_text(json.dumps(records + [record], indent=2) + "\n")
    print(f"Full APK install ({'+'.join(flags) or 'fresh'}): ADB transport={transfer_seconds:.2f}s, "
          f"PackageManager={install_seconds:.2f}s, bytes={record['apk_bytes']}, SHA256={digest}", flush=True)


def shade_snapshot(name):
    # A failed dump must never reuse an earlier open/closed shade observation.
    command = ["adb", "shell"]
    last_error = ""
    for attempt in range(6):
        subprocess.check_output(command + ["rm", "-f", "/sdcard/phantom-shade.xml"], timeout=8)
        dump = subprocess.run(command + ["uiautomator", "dump", "/sdcard/phantom-shade.xml"],
                              capture_output=True, text=True, timeout=35)
        if dump.returncode == 0:
            saved = subprocess.run(command + ["cat", "/sdcard/phantom-shade.xml"],
                                   capture_output=True, text=True, timeout=8)
            if saved.returncode == 0 and saved.stdout.strip():
                try:
                    root = ET.fromstring(saved.stdout)
                except ET.ParseError as error:
                    last_error = str(error)
                else:
                    path = Path("upgrade-screens")
                    path.mkdir(exist_ok=True)
                    (path / (name + ".xml")).write_text(saved.stdout, encoding="utf-8")
                    return root
            else:
                last_error = saved.stderr.strip() or dump.stdout.strip()
        else:
            last_error = dump.stderr.strip() or dump.stdout.strip()
        if attempt < 5:
            time.sleep(.4)
    screenshot(name + "-dump-failure")
    raise AssertionError(f"SystemUI hierarchy unavailable after six fresh dumps: {last_error}")


def scroll_home_actions_to_end(evidence_name, min_control_pixels):
    previous = None
    labels = ("Добавить подписку или ключ", "Сканировать QR-код подписки")
    for attempt in range(7):
        root = shade_snapshot(evidence_name + "-scroll-" + str(attempt))
        app_nodes = [n for n in root.iter("node") if n.get("package") == PACKAGE]
        viewports = [n for n in app_nodes if n.get("scrollable") == "true"]
        assert len(viewports) == 1, "The combined Home page must have one scroll viewport"
        viewport = tile_bounds(viewports[0])
        navigation = [n for n in app_nodes if n.get("content-desc") == "Вкладка Главная"]
        assert len(navigation) == 1
        navigation_top = tile_bounds(navigation[0])[1]
        actions = []
        for label in labels:
            matches = [n for n in app_nodes if n.get("content-desc") == label]
            assert len(matches) <= 1, "Duplicate final Home action: " + label
            # UIAutomator omits an off-screen QR while the taller import CTA
            # may already expose its first pixels. Finish the bounded scroll
            # before requiring both controls; neither may be absent at the end.
            if not matches:
                assert attempt < 6, "Missing final Home action: " + label
            actions.append(tile_bounds(matches[0]) if matches else None)
        geometry = tuple(actions)
        if all(bounds is not None for bounds in actions) and geometry == previous:
            for label, bounds in zip(labels, actions):
                assert viewport[0] <= bounds[0] < bounds[2] <= viewport[2]
                assert viewport[1] <= bounds[1] < bounds[3] <= min(viewport[3], navigation_top), (
                    "Bottom navigation covers the final action: " + label)
                assert bounds[3] - bounds[1] >= min_control_pixels, "Final Home action is vertically clipped: " + label
            qr = actions[1]
            assert abs((qr[2] - qr[0]) - (qr[3] - qr[1])) <= 2, "The final circular QR action is clipped"
            return
        previous = geometry
        if attempt < 6:
            left, top, right, bottom = viewport
            assert bottom - top > 80
            adb("shell", "input", "swipe", str((left + right) // 2), str(bottom - 12),
                str((left + right) // 2), str(top + 12), "350")
    raise AssertionError("Home footer did not reach stable scroll-end geometry")


def system_shade_visible(root):
    # Status-bar clock/icons alone do not prove that the shade is open. These
    # containers are present in the actual API 35/37 expanded hierarchies.
    containers = {"notification_panel", "notification_stack_scroller",
                  "quick_settings_panel", "quick_qs_panel", "qqs_tile_layout"}
    for item in root.iter("node"):
        if (item.get("package") == "com.android.systemui" and
                item.get("resource-id", "").rsplit("/", 1)[-1] in containers):
            bounds = tuple(map(int, re.findall(r"-?\d+", item.get("bounds", ""))))
            if len(bounds) == 4 and bounds[2] > bounds[0] and bounds[3] > bounds[1]:
                return True
    return False


def collapse_system_shade(evidence_name):
    # `cmd statusbar collapse` returns before the closing animation finishes.
    # Wait for the observed closed UI before the next expand command, otherwise
    # the pending collapse can close that newly requested notification shade.
    primary_error = sys.exc_info()[1]
    try:
        adb("shell", "cmd", "statusbar", "collapse")
        for _ in range(6):
            root = shade_snapshot(evidence_name + "-closed")
            if not system_shade_visible(root):
                return
            time.sleep(.15)
        screenshot(evidence_name + "-collapse-failure")
        raise AssertionError("SystemUI shade did not finish closing before the next UI operation")
    except Exception as cleanup_error:
        if primary_error is None:
            raise
        # Keep the failed assertion as the primary error, with cleanup evidence.
        print(f"SystemUI cleanup also failed: {cleanup_error}", flush=True)


def open_system_shade(kind, evidence_name):
    assert kind in ("settings", "notifications")
    adb("shell", "cmd", "statusbar", "expand-" + kind)
    for attempt in range(6):
        root = shade_snapshot(evidence_name + "-opening-" + str(attempt))
        if system_shade_visible(root):
            return
        screenshot(evidence_name + "-opening-failure-" + str(attempt))
        if attempt in (0, 2):
            bounds = [tuple(map(int, re.findall(r"-?\d+", n.get("bounds", ""))))
                      for n in root.iter("node")]
            bounds = [b for b in bounds if len(b) == 4 and b[2] > b[0] and b[3] > b[1]]
            assert bounds, "Closed SystemUI observation has no display bounds"
            width, height = max(b[2] for b in bounds), max(b[3] for b in bounds)
            # A normal pull-down is allowed only after observing the closed
            # shade. It cannot satisfy the name/state/pixel assertions below.
            adb("shell", "input", "swipe", str(width // 4), "0", str(width // 4), str(height - 1), "450")
        time.sleep(.15)
    packages = sorted({n.get("package", "") for n in root.iter("node")})
    raise AssertionError(f"SystemUI {kind} shade did not open; observed packages: {packages}")


def prepare_visible_quick_tile():
    adb("shell", "cmd", "statusbar", "add-tile", TILE_COMPONENT)
    # Arrange this disposable emulator's QS like a user dragging Phantom to
    # the first page. The assertion below still reads the real SystemUI view.
    for _ in range(12):
        entries = adb("shell", "settings", "get", "secure", "sysui_qs_tiles").strip().split(",")
        ours = next((item for item in entries if PACKAGE in item and "PhantomQuickTileService" in item), None)
        if ours:
            ordered = [ours] + [item for item in entries if item and item != ours]
            adb("shell", shlex.join(["settings", "put", "secure", "sysui_qs_tiles", ",".join(ordered)]))
            return
        time.sleep(.25)
    raise AssertionError("Android did not add the Phantom Quick Settings tile")


def tile_bounds(item):
    bounds = tuple(map(int, re.findall(r"-?\d+", item.get("bounds", ""))))
    assert len(bounds) == 4 and bounds[2] > bounds[0] and bounds[3] > bounds[1], "Tile has no visible bounds"
    return bounds


_resized_phantom_tile_bounds = None


def matching_quick_tiles(root, full_name, connected):
    state = "Подключено" if connected else "Отключено"
    found = []
    for item in root.iter("node"):
        if item.get("package") != "com.android.systemui":
            continue
        compose = item.get("resource-id", "").rsplit("/", 1)[-1] in ("qs_tile_small", "qs_tile_large")
        children = list(item.iter("node")) if compose else [item]
        if not compose and not item.get("text", ""):
            continue
        described = any("Phantom" in child.get("content-desc", "") and
                        (not full_name or full_name in child.get("content-desc", "")) and
                        state in child.get("content-desc", "") for child in children)
        # API 37's resized Compose tile exposes only its visible TextViews,
        # omitting the compact tile's aggregate content-description. Retain
        # identity from that observed Phantom tile and require the same slot,
        # full visible name/state and checked state after the user resize.
        resized = False
        if (item.get("resource-id", "").endswith("/qs_tile_large") and
                _resized_phantom_tile_bounds is not None and
                not any(child.get("content-desc", "") for child in children)):
            left, top, right, bottom = tile_bounds(item)
            old_left, old_top, old_right, old_bottom = _resized_phantom_tile_bounds
            resized = (left == old_left and top == old_top and bottom == old_bottom and right > old_right and
                       item.get("checkable") == "true" and item.get("checked") == str(connected).lower() and
                       has_visible_tile_label(item, full_name or "Phantom") and has_visible_tile_label(item, state))
        if described or resized:
            tile_bounds(item)
            found.append(item)
    return found


def has_visible_tile_label(tile, expected_label):
    left, top, right, bottom = tile_bounds(tile)
    # Compose places the description on the icon and the visible TextView in
    # its sibling. Restrict both to the same tile, never a notification/global label.
    for child in tile.iter("node"):
        text = child.get("text", "").split(", ", 1)[0].split("\n", 1)[0].strip()
        if text != expected_label or child.get("package") != "com.android.systemui":
            continue
        if (tile.get("resource-id", "").endswith("/qs_tile_large") and
                child.get("class") != "android.widget.TextView"):
            continue
        x1, y1, x2, y2 = tile_bounds(child)
        if left <= x1 < x2 <= right and top <= y1 < y2 <= bottom:
            return True
    return False


_shield_pixels = None


def assert_country_icon_pixels(tile, expected_code, evidence_name):
    """Read the rendered pixels, not TileService state or accessibility text."""
    from PIL import Image, ImageOps
    global _shield_pixels
    icons = [n for n in tile.iter("node") if n.get("resource-id", "").endswith("/qs_tile_icon")]
    assert len(icons) == 1, "Compact Phantom tile has no unique visible icon"
    screenshot(evidence_name)
    path = Path("upgrade-screens")
    source = path / (evidence_name + ".png")
    bounds = tile_bounds(icons[0])
    with Image.open(source) as picture:
        assert 0 <= bounds[0] < bounds[2] <= picture.width and 0 <= bounds[1] < bounds[3] <= picture.height
        crop = picture.crop(bounds).convert("RGB")
    crop.save(path / (evidence_name + "-icon.png"))
    gray = ImageOps.grayscale(crop)
    low, high = gray.getextrema()
    assert high - low >= 30, "SystemUI icon crop is blank or illegible"
    gray = ImageOps.autocontrast(gray)
    corners = sorted(gray.getpixel(point) for point in (
        (0, 0), (gray.width - 1, 0), (0, gray.height - 1), (gray.width - 1, gray.height - 1)))
    if corners[1] < 128:
        gray = ImageOps.invert(gray)
    pixels = gray.resize((96, 96)).point(lambda value: 0 if value < 128 else 255).tobytes()
    ocr_input = path / (evidence_name + "-icon-ocr.png")
    ImageOps.expand(gray.resize((gray.width * 6, gray.height * 6), Image.Resampling.LANCZOS),
                    border=30, fill=255).save(ocr_input)
    version = subprocess.check_output(["tesseract", "--version"], text=True, timeout=10).splitlines()[0]
    result = subprocess.run(["tesseract", str(ocr_input), "stdout", "-l", "eng", "--psm", "7",
                             "--dpi", "300", "-c", "tessedit_char_whitelist=ABCDEFGHIJKLMNOPQRSTUVWXYZ"],
                            capture_output=True, text=True, timeout=15, check=True)
    observed = re.sub(r"\s+", "", result.stdout).upper()
    proof = {"source_sha256": hashlib.sha256(source.read_bytes()).hexdigest(), "crop_bounds": bounds,
             "ocr_version": version, "ocr_stdout": result.stdout, "ocr_stderr": result.stderr,
             "expected_code": expected_code, "observed_code": observed}
    (path / (evidence_name + "-icon-ocr.json")).write_text(json.dumps(proof, indent=2) + "\n")
    if expected_code is None:
        assert observed not in ("DE", "SE"), "Disconnected tile retained a country icon"
        if _shield_pixels is None:
            _shield_pixels = pixels
        else:
            mismatch = sum(a != b for a, b in zip(_shield_pixels, pixels)) / len(pixels)
            assert mismatch <= .01, "Disconnected icon differs from the initial Phantom shield control"
        print("Visible SystemUI compact icon: Phantom shield negative control (OCR=" + repr(observed) + ")", flush=True)
    else:
        assert _shield_pixels is not None, "Missing initial visible Phantom shield negative control"
        assert pixels != _shield_pixels, "Connected tile still renders the old Phantom shield"
        assert observed == expected_code, f"Visible SystemUI icon must read {expected_code}, OCR read {observed!r}"
        print(f"Visible SystemUI compact country icon: {expected_code} (actual PNG OCR)", flush=True)


def enlarge_quick_tile(expected_label, evidence_name):
    """Use Android's Edit UI when a full non-country node name needs a large tile."""
    edit = None
    for attempt in range(3):
        root = shade_snapshot(evidence_name + "-expand-" + str(attempt))
        edit = next((n for n in root.iter("node") if n.get("package") == "com.android.systemui" and
                     (n.get("content-desc") in ("Edit", "Изменить", "Edit order of Quick Settings.") or
                      n.get("resource-id", "").endswith("/edit"))), None)
        if edit is not None:
            break
        bounds = [tuple(map(int, re.findall(r"-?\d+", n.get("bounds", "")))) for n in root.iter("node")]
        bounds = [b for b in bounds if len(b) == 4]
        width, height = max(b[2] for b in bounds), max(b[3] for b in bounds)
        # The platform's own SystemUI TAPL uses a downward swipe in the first
        # quarter to expand QQS without touching desktop-window handles.
        adb("shell", "input", "swipe", str(width // 4), "0", str(width // 4), str(height - 1), "450")
    assert edit is not None, "SystemUI exposed no Edit action for its compact custom tile"
    left, top, right, bottom = tile_bounds(edit)
    adb("shell", "input", "tap", str((left + right) // 2), str((top + bottom) // 2))
    tile = None
    for _ in range(8):
        root = shade_snapshot(evidence_name + "-edit")
        grid = next((n for n in root.iter("node") if n.get("resource-id", "").endswith("CurrentTilesGrid")), None)
        if grid is not None:
            tile = next((n for n in grid.iter("node") if n.get("content-desc") in ("Phantom", expected_label)), None)
        if tile is not None:
            break
        time.sleep(.2)
    assert tile is not None, "Phantom was absent from SystemUI's editable current tiles"
    left, top, right, bottom = tile_bounds(tile)
    adb("shell", "input", "tap", str((left + right) // 2), str((top + bottom) // 2))
    root = shade_snapshot(evidence_name + "-edit-selected")
    tile = next((n for n in root.iter("node") if n.get("content-desc") in ("Phantom", expected_label)), None)
    assert tile is not None
    left, top, right, bottom = tile_bounds(tile)
    # AOSP ResizingHandle is a normal clickable target centred on the selected
    # tile's right edge. Its click toggles size; no private SystemUI prefs are written.
    adb("shell", "input", "tap", str(right - 1), str((top + bottom) // 2))
    screenshot(evidence_name + "-edit-resized", include_ui=True)
    adb("shell", "input", "keyevent", "KEYCODE_BACK")


def assert_visible_quick_tile(expected_label, full_name, connected, evidence_name):
    global _resized_phantom_tile_bounds
    resized = False
    try:
        open_system_shade("settings", evidence_name)
        for _ in range(12):
            root = shade_snapshot(evidence_name)
            matches = matching_quick_tiles(root, full_name, connected)
            for item in matches:
                if has_visible_tile_label(item, expected_label):
                    screenshot(evidence_name)
                    print(f"Visible SystemUI primary tile label: {expected_label}; connected={connected}", flush=True)
                    return
                if item.get("resource-id", "").endswith("/qs_tile_small"):
                    country = {"🇩🇪 Германия": "DE", "🇸🇪 Швеция": "SE"}.get(expected_label)
                    if country is not None or (not connected and expected_label == "Phantom"):
                        assert_country_icon_pixels(item, country, evidence_name)
                        return
                    if not resized:
                        screenshot(evidence_name + "-compact-before-resize")
                        _resized_phantom_tile_bounds = tile_bounds(item)
                        enlarge_quick_tile(expected_label, evidence_name)
                        resized = True
                        break
            time.sleep(.25)
        screenshot(evidence_name + "-failure")
        raise AssertionError("SystemUI did not visibly display the expected tile label/country: " + expected_label)
    finally:
        collapse_system_shade(evidence_name)


def assert_vpn_notification(full_name, evidence_name):
    try:
        open_system_shade("notifications", evidence_name)
        for _ in range(10):
            root = shade_snapshot(evidence_name)
            texts = [item.get("text", "") for item in root.iter("node")
                     if item.get("package") == "com.android.systemui"]
            if "Phantom" in texts and any(full_name in text for text in texts) and any(
                    "VPN" in text and ("подключ" in text.lower() or "работает" in text.lower()) for text in texts):
                screenshot(evidence_name)
                print("Visible SystemUI notification: Phantom, full active server and connection state", flush=True)
                return
            time.sleep(.25)
        screenshot(evidence_name + "-failure")
        raise AssertionError("SystemUI did not display Phantom's full active server and connection state")
    finally:
        collapse_system_shade(evidence_name)


def read_private_preferences():
    # Read only on the disposable rooted AVD. Never save the full XML or edit
    # selection behind the UI; the receipt below contains only fixture IDs.
    for attempt in range(5):
        try:
            raw = subprocess.check_output(["adb", "shell", "su", "0", "cat",
                f"/data/user/0/{PACKAGE}/shared_prefs/phantom_preferences.xml"],
                text=True, stderr=subprocess.STDOUT, timeout=8)
            root = ET.fromstring(raw)
            return {item.get("name"): item.text or item.get("value") for item in root}
        except subprocess.CalledProcessError as error:
            if attempt == 4 or "No such file or directory" not in (error.output or ""):
                raise
        except ET.ParseError:
            if attempt == 4:
                raise
        time.sleep(.04)


def active_session_identity(expected_profile):
    owned, tun, state = processes(), tunnels(), persisted_state()
    assert set(owned) == {"vpn", "xray", "singbox"}, "Missing actual Germany TUIC owner or worker"
    assert all(pid > 1 for pid in owned.values()) and len(set(owned.values())) == 3
    assert len(tun) == 1, "Expected exactly one real Android TUN"
    assert state["status"] == "connected" and state["since"] > 0
    assert state["profile_sha256"] == expected_profile, "Active profile changed to the selected replacement"
    return {**owned, "tun_index": tun[0][0], "tun_name": tun[0][1], **state}


def require_same_session(anchor, expected_profile):
    observed = active_session_identity(expected_profile)
    assert observed == anchor, "Main/selection operation changed the live VPN, worker, TUN, profile or timer"
    return observed


def verified_main_identity():
    packages = adb("shell", "pm", "list", "packages", "--user", "0", "-U", PACKAGE).splitlines()
    assert len(packages) == 1
    owner = re.fullmatch(r"package:" + re.escape(PACKAGE) + r" uid:([1-9][0-9]*)", packages[0].strip())
    assert owner and int(owner.group(1)) >= 10000, "Could not authenticate the installed package UID"
    uid = int(owner.group(1))
    pid = adb("shell", "pidof", PACKAGE).strip()
    assert re.fullmatch(r"[1-9][0-9]*", pid) and int(pid) > 1, "Expected one exact main process"

    def read_proc(name):
        return subprocess.check_output(["adb", "shell", "su", "0", "cat", f"/proc/{pid}/{name}"],
                                       text=True, stderr=subprocess.STDOUT, timeout=8)

    assert read_proc("cmdline").rstrip("\0\r\n") == PACKAGE, "PID is not the exact main process"
    actual_uid = re.search(r"(?m)^Uid:\s+(\d+)\s+(\d+)\s+(\d+)\s+(\d+)\s*$", read_proc("status"))
    assert actual_uid and all(int(value) == uid for value in actual_uid.groups()), "Main PID has a different UID"
    fields = read_proc("stat").rsplit(") ", 1)[1].split()
    assert fields[19].isdigit() and int(fields[19]) > 0
    return {"pid": int(pid), "uid": uid, "cmdline": PACKAGE, "start_ticks": int(fields[19])}


def kill_verified_main(identity):
    # Recheck all identities in the SAME root shell immediately before kill.
    # No process search, wildcard, force-stop, or externally supplied PID.
    pid, uid, started = identity["pid"], identity["uid"], identity["start_ticks"]
    assert all(isinstance(value, int) and value > 1 for value in (pid, uid, started))
    assert identity["cmdline"] == PACKAGE and uid >= 10000
    command = (
        'test "$(getprop ro.kernel.qemu)" = 1 && '
        f'test "$(tr -d \'\\000\' < /proc/{pid}/cmdline)" = {shlex.quote(PACKAGE)} && '
        f'test "$(sed -n \'s/^Uid:[[:space:]]*\\([0-9]*\\).*/\\1/p\' /proc/{pid}/status)" = {uid} && '
        f'test "$(sed \'s/^[0-9][0-9]* ([^)]*) //\' /proc/{pid}/stat | cut -d \' \' -f 20)" = {started} && '
        f'kill -9 {pid}'
    )
    subprocess.check_output(["adb", "shell", shlex.join(["su", "0", "sh", "-c", command])],
                            text=True, stderr=subprocess.STDOUT, timeout=8)
    wait_for_verified_main_exit(pid, started)


def verify_active_label_ownership(apk, active_raw):
    """UI selection and UI-process death must not rename the real VPN session."""
    proof = {"schema": 1, "success": False}
    path = Path("upgrade-screens/active-session-ownership.json")
    expected_profile = hashlib.sha256(active_raw.encode()).hexdigest()
    rejected_name = "Sweden-Rejected-Provider"
    # Structurally valid provider JSON must reach native preflight, where the
    # unsupported transport is rejected without replacing the active tunnel.
    # Empty outbounds are now correctly rejected earlier by the importer.
    rejected_profile = json.dumps({"remarks": rejected_name, "outbounds": [
        {"protocol": "vless", "settings": {"vnext": [{"address": "192.0.2.1", "port": 443,
            "users": [{"id": "00000000-0000-4000-8000-000000000001"}]}]},
            "streamSettings": {"network": "quic"}}]}, separators=(",", ":"))
    try:
        assert adb("shell", "getprop", "ro.kernel.qemu").strip() == "1", "Refusing a physical device"
        assert adb("shell", "id", "-u").strip() == "2000", "TUN test traffic must remain a separate shell UID"
        assert adb("shell", "su", "0", "id", "-u").strip() == "0", "Read-only session proof requires the rooted AVD"
        actual_path = adb("shell", "pm", "path", PACKAGE).splitlines()
        assert len(actual_path) == 1 and actual_path[0].startswith("package:")
        with Path(apk).open("rb") as stream:
            expected_apk = hashlib.file_digest(stream, "sha256").hexdigest()
        assert adb("shell", "sha256sum", actual_path[0].removeprefix("package:")).split()[0] == expected_apk
        proof["installed_apk_sha256"] = expected_apk
        anchor = active_session_identity(expected_profile)
        proof["initial_active_session"] = anchor
        initial_selection = read_private_preferences().get("selected_server_id")
        assert initial_selection, "The connected profile has no persisted UI selection"
        proof["initial_selected_server_id"] = initial_selection
        adb("shell", shlex.join(["am", "start", "-W", "-n", ACTIVITY, "-a", "android.intent.action.SEND",
            "-t", "text/plain", "--es", "android.intent.extra.TEXT", rejected_profile]))
        show_servers()
        tap_in_list("Выбрать сервер " + rejected_name)
        for _ in range(20):
            selected_id = read_private_preferences().get("selected_server_id")
            if selected_id and selected_id != initial_selection:
                break
            time.sleep(.1)
        assert selected_id and selected_id != initial_selection, "Ordinary UI did not select the rejected provider"
        proof["selected_server_id"] = selected_id
        node("Подключено")
        assert adb("shell", "id", "-u").strip() == "2000"
        proof["tun_after_rejected_selection"] = {"tcp_204": tcp_probe(), "udp_dns_a": udp_dns_probe()}
        assert all(proof["tun_after_rejected_selection"].values()), "Rejected selection interrupted real TCP/UDP through TUN"
        proof["after_rejected_selection"] = require_same_session(anchor, expected_profile)
        screenshot("selected-rejected-provider-active-germany", include_ui=True)
        assert_visible_quick_tile("🇩🇪 Германия", "Germany-TUIC-v5", True, "tile-germany-rejected-selection")
        assert_vpn_notification("Germany-TUIC-v5", "notification-germany-rejected-selection")
        proof["selected_differs_from_active"] = True

        main = verified_main_identity()
        proof["main_before"] = main
        adb("shell", "input", "keyevent", "KEYCODE_HOME")
        assert verified_main_identity() == main, "Main changed before the targeted process-death test"
        require_same_session(anchor, expected_profile)
        kill_verified_main(main)
        proof["after_main_death"] = require_same_session(anchor, expected_profile)
        adb("shell", "am", "start", "-W", "-n", ACTIVITY)
        node("Подключено")
        replacement = verified_main_identity()
        assert replacement["pid"] != main["pid"] and replacement["uid"] == main["uid"]
        proof["main_after"] = replacement
        assert read_private_preferences().get("selected_server_id") == selected_id
        assert adb("shell", "id", "-u").strip() == "2000"
        proof["tun_after_main_restart"] = {"tcp_204": tcp_probe(), "udp_dns_a": udp_dns_probe()}
        assert all(proof["tun_after_main_restart"].values()), "Main restart interrupted real TCP/UDP through TUN"
        proof["after_main_restart"] = require_same_session(anchor, expected_profile)
        assert_visible_quick_tile("🇩🇪 Германия", "Germany-TUIC-v5", True, "tile-germany-main-restarted")
        assert_vpn_notification("Germany-TUIC-v5", "notification-germany-main-restarted")
        proof["main_restarted_without_session_restart"] = True
        proof["success"] = True
    except Exception as error:
        proof["error"] = str(error)
        raise
    finally:
        path.parent.mkdir(exist_ok=True)
        path.write_text(json.dumps(proof, indent=2) + "\n")
        print("PHANTOM_SYSTEMUI_OWNERSHIP " + json.dumps(proof), flush=True)
    return initial_selection


def installed_version():
    dump = adb("shell", "dumpsys", "package", PACKAGE)
    code = re.search(r"\bversionCode=(\d+)", dump).group(1)
    name = re.search(r"\bversionName=(\S+)", dump).group(1)
    return int(code), name


old, new = sys.argv[1:]
# Native smoke installs a debug package on this disposable emulator.
if PACKAGE in adb("shell", "pm", "list", "packages", PACKAGE):
    adb("uninstall", PACKAGE)
# Separate live replacement from the historic stopped/offline migration below.
# No launch or UI tap on the new version is allowed before proof of egress.
if os.environ.get("PHANTOM_ACTIVE_UPGRADE"):
    active_base = os.environ["PHANTOM_ACTIVE_UPGRADE"]
    measured_full_install(active_base, "-g")
    assert installed_version() == (91, "0.3.64")
    adb("shell", "appops", "set", PACKAGE, "ACTIVATE_VPN", "allow")
    fixture = json.loads(Path("app/src/androidTest/assets/peers.json").read_text())["VLESS-XHTTP"]
    adb("shell", shlex.join(["am", "start", "-W", "-n", ACTIVITY,
                            "-a", "android.intent.action.VIEW", "-d", fixture + "#LiveUpgrade"]))
    # The live 0.3.64 baseline can offer public 0.3.65 during the first UI tap.
    # Handle only that authenticated historical package, before its replacement.
    def live_base_node(label, attempts=10):
        return node(label, attempts=attempts, allow_legacy_update_prompt=True, legacy_base=(91, "0.3.64"))
    live_base_node("LiveUpgrade", attempts=25)
    left, top, right, bottom = tile_bounds(live_base_node("Подключить VPN"))
    adb("shell", "input", "tap", str((left + right) // 2), str((top + bottom) // 2))
    live_base_node("Подключено", attempts=30)
    verify_tun_transfer()
    before = persisted_state()
    assert before["profile_sha256"] and before["since"] > 0
    def update_diagnostics(stage):
        prefs = ET.fromstring(adb("shell", "su", "0", "cat",
            f"/data/user/0/{PACKAGE}/shared_prefs/phantom_preferences.xml"))
        flags = {n.get("name"): n.get("value") for n in prefs if n.get("name") in
                 {"vpn_requested", "vpn_running", "vpn_session_boot", "vpn_connected_since_elapsed"}}
        snap = persisted_state()
        print("Update snapshot", stage, flags, snap["status"], "same profile",
              snap["profile_sha256"] == before["profile_sha256"], "tunnels", tunnels(),
              "appop", adb("shell", "appops", "get", PACKAGE, "ACTIVATE_VPN").strip(),
              "processes", processes(), flush=True)
    update_diagnostics("before")
    adb("shell", "input", "keyevent", "KEYCODE_HOME")
    measured_full_install(new, "-r")
    verify_native(new, PACKAGE)
    update_diagnostics("after")
    deadline = time.monotonic() + 65
    while time.monotonic() < deadline:
        after = persisted_state()
        if (after["status"] == "connected" and after["since"] > before["since"]
                and after["profile_sha256"] == before["profile_sha256"] and tunnels()):
            break
        time.sleep(1)
    else:
        update_diagnostics("timeout")
        for entry in adb("logcat", "-d", "-b", "system", "-s", "ActivityManager", "Vpn",
                         "VpnManagerService", "BroadcastQueue", "ActivityTaskManager").splitlines():
            if PACKAGE in entry and not any(k in entry for k in ("://", "dat=", "extras")):
                print(entry[:450], flush=True)
        for entry in adb("shell", "dumpsys", "activity", "broadcasts").splitlines():
            if "PhantomBootReceiver" in entry or "MY_PACKAGE_REPLACED" in entry:
                print(entry[:220], flush=True)
        raise AssertionError("Previous active profile did not resume after package replacement")
    verify_tun_transfer()
    print("Real XHTTP egress resumed without opening the updated app", flush=True)
    adb("uninstall", PACKAGE)
measured_full_install(old, "-g")
previous_code, previous_name = installed_version()
assert (previous_code, previous_name) == (BASELINE_CODE, BASELINE_NAME), (
    f"In-place upgrade must start at {BASELINE_NAME} ({BASELINE_CODE}), got {previous_code}/{previous_name}"
)
adb("shell", "svc", "wifi", "disable")
adb("shell", "svc", "data", "disable")
adb("shell", "am", "start", "-W", "-n", ACTIVITY, "-a", "android.intent.action.VIEW",
    "-d", "vless://00000000-0000-4000-8000-000000000001@192.0.2.1:443#UpgradeCheck")
node("UpgradeCheck", allow_legacy_update_prompt=True)
tap("Настройки")
tap("Тема оформления")
tap("Светлая")
adb("shell", "input", "keyevent", "4")
node("Светлая")
tap("Главная")
# The historical 0.3.28 already uses the unified Home server list.
# Assert that its persisted favorite survives this in-place upgrade.
visible_after_scroll("В избранное", max_swipes=10)
tap("В избранное")
tap("Главная")
measured_full_install(new, "-r")
verify_native(new, PACKAGE)
current_code, current_name = installed_version()
# The workflow checks the official baseline APK SHA-256 and production signer.
# Compare the new package against Gradle so future version increments do
# not require maintaining hard-coded versions inside this test script.
gradle_source = Path("app/build.gradle.kts").read_text(encoding="utf-8")
expected_code = int(re.search(r'(?m)^\s*versionCode\s*=\s*(\d+)\s*$', gradle_source).group(1))
expected_name = re.search(r'(?m)^\s*versionName\s*=\s*"([^"]+)"', gradle_source).group(1)
assert (current_code, current_name) == (expected_code, expected_name), (
    f"Installed APK version mismatch: {current_code}/{current_name}, expected "
    f"{expected_code}/{expected_name}"
)
assert current_code > previous_code, (
    f"Stable update must increase versionCode: {previous_code} → {current_code}"
)
print(f"Full-file upgrade: {previous_name} ({previous_code}) → {current_name} ({current_code})",
      flush=True)
prepare_visible_quick_tile()
adb("shell", "am", "start", "-W", "-n", ACTIVITY)
visible_after_scroll("UpgradeCheck")
node("Отключено")
# A standalone key cannot be refreshed as a subscription. The redundant
# global refresh CTA was removed; per-owner refresh remains on owner cards.
ui = fresh_ui_xml(PACKAGE)
assert "Обновить выбранную подписку" not in ui
assert 'text="Время"' not in ui
visible_after_scroll("UpgradeCheck")
screenshot("home")
show_servers()
visible_after_scroll("UpgradeCheck")
visible_after_scroll("Убрать из избранного")
screenshot("servers")
visible_after_scroll("Добавить подписку или ключ", max_swipes=18)
tap("Подписка")
node("Купить подписку Phantom")
screenshot("subscriptions")
tap("Настройки")
node("Тема оформления")
node("Светлая")
screenshot("settings")
# Both options require deliberate consent and must survive leaving the screen.
keys = ("smooth_xhttp_auto", "stall_xhttp_auto")
assert all(read_private_preferences().get(key, "false") == "false" for key in keys)
tap("Подключение")
for expected_value in ("true", "false"):
    tap_in_list("Пинг серверов")
    node("Проверка пинга")
    for option in ("Автовыбор XHTTP по трём замерам", "Резерв при зависании XHTTP"):
        visible_after_scroll(option)
        tap(option)
    visible_after_scroll("Сохранить")
    tap("Сохранить")
    node("Пинг серверов")
    actual_flags = read_private_preferences()
    assert all(actual_flags.get(key) == expected_value for key in keys), "Recovery settings not saved"
    print("XHTTP settings persisted", expected_value, flush=True)
tap("Подключение")

# The APK-update action is separate and reachable in About, not on the VPN home.
tap_in_list("О приложении")
tap_in_list("Проверить обновление приложения")
adb("shell", "am", "force-stop", PACKAGE)
adb("shell", "am", "start", "-W", "-n", ACTIVITY)
show_servers()
visible_after_scroll("Убрать из избранного")


# Continue through the native TUN checks in the package installed above.
tap("Настройки")
tap("Тема оформления")
screenshot("theme-gallery-top-independent-frame", include_ui=True)
tap_in_list("Тёмно-зелёная")
screenshot("theme-gallery-forest-independent-frame", include_ui=True)
gallery = ET.fromstring(adb("shell", "cat", "/sdcard/phantom-ui.xml"))
assert sum(n.get("text") == "Тёмно-зелёная" for n in gallery.iter("node")) == 1, (
    "The live theme gallery duplicated Forest within one ordinary frame")
adb("shell", "input", "keyevent", "4")
node("Тёмно-зелёная")
screenshot("forest-settings")
show_servers()
# Switch the real Android VPN between the TUIC and AnyTLS loopback peers. Android
# establishes a real TUN. The production connectivity check verifies HTTPS.
adb("shell", "svc", "wifi", "enable")
adb("shell", "svc", "data", "enable")
peers = json.loads(Path("app/src/androidTest/assets/peers.json").read_text())
profiles = [
    peers["tuic"] + "#Germany-TUIC-v5",
    "vless://00000000-0000-4000-8000-000000000001@10.0.2.2:34304#BareTcp",
    peers["hysteria2"] + "#QuicProbe",
    peers["anytls"] + "#Sweden-AnyTLS",
    peers["VLESS-XHTTP"] + "#XhttpProbe",
]
payload = json.dumps(profiles, separators=(",", ":"))
adb("shell", shlex.join(["am", "start", "-W", "-n", ACTIVITY, "-a", "android.intent.action.SEND",
                        "-t", "text/plain", "--es", "android.intent.extra.TEXT", payload]))
tap_in_list("Раскрыть подписку Germany-TUIC-v5")
tap_in_list("Выбрать сервер Germany-TUIC-v5")
tap("Главная")
node("Germany-TUIC-v5")
# Real system font scaling on the signed candidate, with a separate compact
# phone viewport. This is layout evidence, not another physical device claim.
prior_font_scale = adb("shell", "settings", "get", "system", "font_scale").strip()
try:
    adb("shell", "settings", "put", "system", "font_scale", "1.6")
    assert adb("shell", "settings", "get", "system", "font_scale").strip() == "1.6"
    adb("shell", "wm", "size", "960x1800")
    adb("shell", "wm", "density", "480")
    adb("shell", "am", "force-stop", PACKAGE)
    adb("shell", "am", "start", "-W", "-n", ACTIVITY)
    show_servers()
    visible_after_scroll("Выбрать сервер Germany-TUIC-v5", max_swipes=18)
    screenshot("phone-320dp-font160-server", include_ui=True)
    visible_after_scroll("Добавить подписку или ключ", max_swipes=18)
    # Accessibility bounds are clipped to the viewport: the first visible
    # fragment is insufficient. Finish ordinary scrolling and require the full
    # 48 dp controls at this scenario's verified 480 dpi (3 px/dp).
    scroll_home_actions_to_end("phone-320dp-font160-final-actions", min_control_pixels=144)
    screenshot("phone-320dp-font160-final-actions", include_ui=True)
    tap("Добавить подписку или ключ")
    node("Добавить конфигурацию")
    screenshot("phone-320dp-font160-import-opened", include_ui=True)
finally:
    if prior_font_scale == "null":
        adb("shell", "settings", "delete", "system", "font_scale")
    else:
        adb("shell", "settings", "put", "system", "font_scale", prior_font_scale)
    adb("shell", "wm", "size", "reset")
    adb("shell", "wm", "density", "reset")
    adb("shell", "am", "force-stop", PACKAGE)
    adb("shell", "am", "start", "-W", "-n", ACTIVITY)
    tap("Главная")
adb("shell", "appops", "set", PACKAGE, "ACTIVATE_VPN", "allow")
assert_visible_quick_tile("Phantom", "", False, "tile-initially-disconnected")
tap("Подключить VPN")
node("Подключено")
screenshot("forest-home-connected")
assert_visible_quick_tile("🇩🇪 Германия", "Germany-TUIC-v5", True, "tile-germany-connected")
assert_vpn_notification("Germany-TUIC-v5", "notification-germany-connected")
germany_selection_id = verify_active_label_ownership(new, profiles[0])
adb("shell", "input", "keyevent", "KEYCODE_SLEEP")
time.sleep(4)
adb("shell", "input", "keyevent", "KEYCODE_WAKEUP")
adb("shell", "wm", "dismiss-keyguard")
node("Подключено")
show_servers()
# This port accepts a TCP handshake but has no proxy. The active TUIC peer rejects traffic to it.
def entry_counts():
    with urllib.request.urlopen("http://127.0.0.1:34301/TcpEntryCounts", timeout=2) as response:
        return json.load(response)


visible_after_scroll("XhttpProbe")
wait_compact_latencies(min_count=4, attempts=50, required=("QuicProbe", "BareTcp", "Sweden-AnyTLS", "XhttpProbe"))
before, payloads = entry_counts()
subprocess.run(["adb", "shell", "-T", "toybox", "nc", "-w", "2", "-W", "2", "10.0.2.2", "34304"],
               input=b"via-tun", capture_output=True, timeout=8)
assert entry_counts()[1] == payloads, "Control UID unexpectedly reached the physical TCP entry"
# The per-owner ping control is now visible directly on its card.
visible_after_scroll("Проверить пинг Germany-TUIC-v5", max_swipes=14)
tap("Проверить пинг Germany-TUIC-v5")
# Three TCP peers plus HY2 are measured automatically. The fifth
# reading requires the explicitly requested TUIC HTTPS probe.
wait_compact_latencies(min_count=5, attempts=65, required=("QuicProbe", "BareTcp", "Sweden-AnyTLS", "XhttpProbe", "Germany-TUIC-v5"))
print("Native TUIC ping and original TCP server pings are both visible", flush=True)
for _ in range(30):
    count, sent = entry_counts()
    if count > before:
        break
    time.sleep(.2)
assert count > before and sent == payloads, "Phantom did not open a fresh physical TCP socket"
print("TCP handshake on the physical network with another TUIC node active; zero application bytes", flush=True)


# Real signed-APK LAN acceptance using the already running disposable peers.
# Shell UID stays independent of Phantom's deliberately excluded application UID.
def lan_routes(allow_lan):
    active = tunnels()
    assert len(active) == 1, "LAN proof requires a single established Android TUN"
    tun = active[0][1]
    for family, public, local, protected in (
        (4, ("1.1.1.1", "198.18.0.1", "100.64.0.1"),
         ("10.0.2.2", "192.168.1.1", "172.31.255.254"), ("10.111.0.1",)),
        (6, ("2606:4700:4700::1111", "2001:4860:4860::8888"),
         ("fd12::53", "fc00::1"), ("fd00:1111::2",)),
    ):
        raw = adb("shell", "su", "0", "ip", f"-{family}", "route", "show", "table", "all")
        routes = []
        for line in raw.splitlines():
            fields = line.split()
            if not fields or "dev" not in fields:
                continue
            index = fields.index("dev")
            if index + 1 == len(fields) or fields[index + 1] != tun:
                continue
            first = fields[0]
            if first == "default":
                first = "0.0.0.0/0" if family == 4 else "::/0"
            try:
                network = ipaddress.ip_network(first, strict=False)
            except ValueError:
                continue
            if network.version == family:
                routes.append(network)
        assert routes, f"No actual IPv{family} routes on {tun}"
        def covered(address):
            return any(ipaddress.ip_address(address) in route for route in routes)
        assert all(covered(address) for address in (*public, *protected)), (
            f"LAN policy lost an IPv{family} public or internal route")
        assert all(covered(address) != allow_lan for address in local), (
            f"IPv{family} LAN routing does not match requested state {allow_lan}")
        print(f"LAN policy: IPv{family} actual TUN routes={len(routes)} allow={allow_lan}", flush=True)


def set_lan(enabled):
    node("Подключено")
    active_session_identity(hashlib.sha256(profiles[0].encode()).hexdigest())
    selected_before = read_private_preferences().get("selected_server_id")
    tap("Настройки")
    try:
        node("DNS", attempts=1)
    except AssertionError:
        tap("Подключение")
    visible_after_scroll("Разрешить LAN подключения")
    before = read_private_preferences().get("allow_lan", "false") == "true"
    assert before != enabled, "LAN proof must exercise an actual preference change"
    tap("Разрешить LAN подключения")
    deadline = time.monotonic() + 10
    while read_private_preferences().get("allow_lan", "false") != str(enabled).lower():
        assert time.monotonic() < deadline, "LAN preference was not durably saved"
        time.sleep(.1)
    screenshot("lan-enabled" if enabled else "lan-disabled", include_ui=True)
    tap("Главная")
    node("Подключено", attempts=30)
    # Applying LAN must reload the ACTIVE profile, even when another imported
    # subscription is selected in the UI. No manual stop/start is permitted.
    active_session_identity(hashlib.sha256(profiles[0].encode()).hexdigest())
    assert read_private_preferences().get("selected_server_id") == selected_before


def local_tcp_payloads():
    before = entry_counts()[1]
    subprocess.run(["adb", "shell", "-T", "toybox", "nc", "-w", "2", "-W", "2", "-q", "2",
                    "10.0.2.2", "34304"], input=b"phantom-lan-proof",
                   capture_output=True, timeout=8)
    return entry_counts()[1] - before


def local_udp_echo():
    packet = secrets.token_bytes(24)
    reply = subprocess.run(["adb", "shell", "-T", "toybox", "nc", "-u", "-w", "3", "-W", "4",
                            "-q", "4", "10.0.2.2", "34305"],
                           input=packet, capture_output=True, timeout=8)
    return reply.stdout == packet


tap("Главная")
node("Подключено")
node("Germany-TUIC-v5")
assert read_private_preferences().get("allow_lan", "false") == "false", "New LAN setting is not opt-in"
lan_routes(False)
set_lan(True)
lan_routes(True)
assert local_tcp_payloads() == 1, "Enabled LAN failed to deliver TCP to the physical listener"
assert local_udp_echo(), "Enabled LAN failed to echo a real UDP datagram"
assert tcp_probe() and udp_dns_probe(), "Enabled LAN broke independent TUN TCP or UDP DNS"
set_lan(False)
lan_routes(False)
assert local_tcp_payloads() == 0, "Disabled LAN allowed physical TCP application data"
assert tcp_probe() and udp_dns_probe(), "Disabled LAN broke independent TUN TCP or UDP DNS"
print("Signed APK LAN proof: real local IPv4 TCP/UDP, restored capture when disabled, "
      "IPv4/IPv6 installed route policy and tunneled TCP/UDP DNS passed", flush=True)
node("Подключено")
node("Germany-TUIC-v5")
show_servers()
screenshot("forest-servers")
# Observe the running, officially signed APK without navigating away or resetting
# scroll between the tap and geometry checks. Compose tests cover each transient
# state deterministically; these samples cover the real service/Activity path.
switch_label = "Выбрать сервер Sweden-AnyTLS"
visible_after_scroll(switch_label)
layout_evidence = Path("upgrade-screens")
layout_evidence.mkdir(exist_ok=True)
def visible_server_rows(root):
    rows = {}
    for item in root.iter("node"):
        labels = item.get("content-desc", "").splitlines()
        label = next((value for value in labels if value.startswith("Выбрать сервер ")), None)
        if label is not None and item.get("package") == PACKAGE:
            rows[label] = tile_bounds(item)
    return rows

before_switch_xml = fresh_ui_xml(PACKAGE)
(layout_evidence / "switch-before.xml").write_text(before_switch_xml)
anchored_rows = visible_server_rows(ET.fromstring(before_switch_xml))
assert switch_label in anchored_rows, "Switch target must be visible before the tap"
screenshot("switch-before")
tap(switch_label)
layout_samples = []
for sample in range(5):
    switch_xml = fresh_ui_xml(PACKAGE)
    (layout_evidence / f"switch-sample-{sample}.xml").write_text(switch_xml)
    root = ET.fromstring(switch_xml)
    rows = visible_server_rows(root)
    texts = [item.get("text", "") for item in root.iter("node") if item.get("package") == PACKAGE]
    layout_samples.append({"sample": sample, "before": anchored_rows, "after": rows,
                           "status": [value for value in texts if value in
                                      ("Подключение…", "Проверка связи…", "Подключено")]})
    (layout_evidence / "switch-layout.json").write_text(json.dumps(layout_samples, ensure_ascii=False, indent=2))
    assert "Причина ошибки" not in texts, "Normal country switching displayed an error action"
    assert all(rows.get(label) == bounds for label, bounds in anchored_rows.items()), (
        "Visible server rows moved while switching country: " + repr(layout_samples[-1]))
    time.sleep(.25)
screenshot("switch-after")
print("Signed APK: visible server rows retained their bounds through country switching", flush=True)
tap("Главная")
node("Sweden-AnyTLS", forbidden="Причина ошибки")
node("Подключено", forbidden="Причина ошибки")
assert tcp_probe() and udp_dns_probe(), "Successful server switch did not restore real TUN traffic"
assert_visible_quick_tile("🇸🇪 Швеция", "Sweden-AnyTLS", True, "tile-sweden-after-switch")
assert_vpn_notification("Sweden-AnyTLS", "notification-sweden-after-switch")
tap("Отключить VPN")
node("Отключено")
assert_visible_quick_tile("Phantom", "", False, "tile-disconnected")
show_servers()
tap_in_list("Свернуть подписку Germany-TUIC-v5")
tap("Главная")

# Import the same provider JSON used by the native routing test. The first
# outbound blocks traffic and the observed peer is down, so CONNECTED requires
# the actual Xray balancer and its XHTTP fallback.
balance = Path("app/src/androidTest/assets/provider-balance.json").read_text()
adb("shell", shlex.join(["am", "start", "-W", "-n", ACTIVITY, "-a", "android.intent.action.SEND",
                        "-t", "text/plain", "--es", "android.intent.extra.TEXT", balance]))
show_servers()
tap_in_list("Выбрать сервер Автовыбор")
# This fixture uses a provider-only fallback DNS name. Its routed behavior is verified below.
tap("Главная")
node("Автовыбор")
tap("Подключить VPN")
node("Подключено")
verify_tun_transfer()
verify_tun_transfer("through-tun.phantom.test")
print("Android system DNS resolved the provider-only name and transferred data through TUN", flush=True)
# This profile has multiple outbounds; only the XHTTP fallback carried user traffic.
visible_after_scroll("Выбрать сервер Автовыбор")
node("VLESS · XHTTP · JSON", attempts=10)
show_servers()

# Lose the physical network, regain it, then prove the requested VPN still transports bytes.
adb("shell", "svc", "data", "disable")
adb("shell", "svc", "wifi", "disable")
for _ in range(24):
    physical = adb("shell", "ip", "-4", "route", "show", "table", "all")
    if not re.search(r"^default .*dev (?:wlan|eth|rmnet|radio)\w*", physical, re.M):
        break
    time.sleep(.5)
else:
    raise AssertionError("Android retained a physical default route during the offline check")
adb("shell", "svc", "wifi", "enable")
try:
    deadline = time.monotonic() + 50
    while True:
        try:
            verify_tun_transfer("through-tun.phantom.test")
            break
        except (AssertionError, subprocess.TimeoutExpired):
            if time.monotonic() >= deadline:
                raise
            time.sleep(1)
    node("Подключено")
    assert_visible_quick_tile("Автовыбор", "Автовыбор", True, "tile-provider-after-recovery")
    print("Provider DNS and TUN transfer recovered after loss and return of Wi-Fi", flush=True)
finally:
    adb("shell", "svc", "data", "enable")

print("Signed APK: provider Xray JSON connected through the XHTTP fallback", flush=True)
screenshot("provider-auto-connected")
show_servers()
visible_after_scroll("Выбрать сервер Автовыбор")
tap("Главная")
node("Подключено")
tap("Отключить VPN")
node("Отключено")

# Select an installed system app through the real split-tunneling screen.
tap("Настройки")
tap("Туннелирование")
tap("Через VPN только выбранные")
tap("Показывать системные приложения")
tap("Поиск приложений")
adb("shell", "input", "text", "com.android.settings")
adb("shell", "input", "keyevent", "4")
tap_in_list("com.android.settings · Система")
tap("Применить")
node("Туннелирование")
tap("Главная")
component = TILE_COMPONENT
adb("shell", "cmd", "statusbar", "add-tile", component)
# The reported Huawei regression happens while the app is in the background.
adb("shell", "input", "keyevent", "3")
adb("shell", "cmd", "statusbar", "expand-settings")
time.sleep(1)
adb("shell", "cmd", "statusbar", "click-tile", component)
adb("shell", "cmd", "statusbar", "collapse")
adb("shell", "am", "start", "-W", "-n", ACTIVITY)
node("Подключено", attempts=20)
assert_visible_quick_tile("Автовыбор", "Автовыбор", True, "tile-started-from-shade")
def app_uid(package):
    packages = adb("shell", "pm", "list", "packages", "-U", package)
    return re.search(r"package:" + re.escape(package) + r" uid:(\d+)", packages).group(1)


# Android programs kernel policy routes by UID. Its service dump need not
# include package names. Check the actual selected UID and a control UID.
rules = adb("shell", "ip", "-4", "rule", "show")
vpn_tables = set(re.findall(r"oif tun\d+[^\n]*?lookup (\S+)", rules))
vpn_ranges = [tuple(map(int, m.groups())) for line in rules.splitlines()
              if any(line.rstrip().endswith("lookup " + table) for table in vpn_tables)
              for m in [re.search(r"uidrange (\d+)-(\d+)", line)] if m]
allowed = int(app_uid("com.android.settings"))
excluded = int(app_uid(PACKAGE))
if not any(low <= allowed <= high for low, high in vpn_ranges) or any(
        low <= excluded <= high for low, high in vpn_ranges):
    raise AssertionError(f"Unexpected per-app routes for {allowed}/{excluded}: {rules}")
adb("shell", "input", "keyevent", "3")
adb("shell", "cmd", "statusbar", "expand-settings")
time.sleep(1)
adb("shell", "cmd", "statusbar", "click-tile", component)
adb("shell", "cmd", "statusbar", "collapse")
adb("shell", "am", "start", "-W", "-n", ACTIVITY)
node("Отключено")
assert_visible_quick_tile("Phantom", "", False, "tile-stopped-from-shade")

# Scan the public HTTPS subscription through the actual Android camera.
adb("shell", "pm", "grant", PACKAGE, "android.permission.CAMERA")
tap("Сканировать QR-код подписки")
try:
    # Scanner returns directly to the unified Home, no second servers page.
    node("Главная", attempts=20)
except AssertionError:
    screenshot("qr-failure")
    print(adb("logcat", "-d", "-s", "CameraPreview", "CameraInstance", "CameraManager", "DecoderThread"))
    raise
show_servers()
tap_in_list("Раскрыть подписку OfflineSubscriptionCheck")
node("OfflineSubscriptionCheck", attempts=20)
print("Camera QR imported a subscription without a second confirmation", flush=True)
tap_in_list("Выбрать сервер OfflineSubscriptionCheck")
tap("Главная")
visible_after_scroll("Обновить подписку OfflineSubscriptionCheck", max_swipes=18)
tap("Обновить подписку OfflineSubscriptionCheck")
node("Подписка обновлена")
show_servers()
visible_after_scroll("Управление подпиской OfflineSubscriptionCheck")
tap("Подписка")
node("Купить подписку Phantom")
screenshot("forest-subscriptions")
# The selected remote subscription and its native shop entry stay available on narrow screens.
adb("shell", "wm", "size", "720x1600")
visible_after_scroll("Купить подписку Phantom")
screenshot("subscriptions-narrow")
adb("shell", "wm", "size", "reset")
# Opening the catalogue stays in Phantom; never create an invoice in upgrade QA.
adb("logcat", "-c")
tap("Купить подписку Phantom")
# Wait for the first network-backed card before reading its visible terms.
node("Персональный", attempts=20)
catalogue = ET.fromstring(adb("shell", "cat", "/sdcard/phantom-ui.xml"))
first_term = next((n.get("text") for n in catalogue.iter("node")
                   if re.fullmatch(r"30 дней · [\d,]+ ₽", n.get("text", ""))), None)
assert first_term, "The plan card must expose a term and price without selecting the plan first"
screenshot("purchase-plans")
tap(first_term)
node("Подтверждение")
visible_after_scroll("Оферта")
screenshot("purchase-confirmation")
activity_log = adb("logcat", "-d", "-s", "ActivityTaskManager:I")
assert "android.intent.action.VIEW" not in activity_log, "Purchase unexpectedly left the app"
adb("shell", "input", "keyevent", "4")
node("Персональный")
adb("shell", "input", "keyevent", "4")
node("Купить подписку Phantom")
adb("shell", "svc", "wifi", "disable")
adb("shell", "svc", "data", "disable")
tap("Главная")
visible_after_scroll("Обновить подписку OfflineSubscriptionCheck", max_swipes=18)
tap("Обновить подписку OfflineSubscriptionCheck")
show_servers()
# After failed offline refresh the new card shows an explicit owner-scoped
# error while preserving servers. Check the current UI contract, not text
# removed with the old duplicate subscription summary.
# The failed owner can be far below the viewport in the ONE unified
# scrolling page. Navigate to that owner; never replace the error assertion.
visible_after_scroll("Управление подпиской OfflineSubscriptionCheck", max_swipes=18)
visible_after_scroll("Ошибка обновления · серверы сохранены", max_swipes=18)
node("Управление подпиской OfflineSubscriptionCheck")
show_servers()
visible_after_scroll("OfflineSubscriptionCheck", max_swipes=18)

try:
    adb("shell", "wm", "user-rotation", "lock", "1")
    tap("Подписка")
    visible_after_scroll("Купить подписку Phantom")
    for tab in ("Главная", "Подписка", "Настройки"):
        node(tab)
    screenshot("phone-landscape")
finally:
    adb("shell", "wm", "user-rotation", "free")

# Treat phone-size CI emulation as a second, tablet-sized form factor without
# launching another Go runtime or requiring a physical tablet on GitHub runners.
# Exercise portrait and landscape (>600dp width), navigation and persisted data.
try:
    adb("shell", "wm", "density", "240")
    for size, shot in (("1600x2560", "tablet-portrait"),
                       ("2560x1600", "tablet-landscape")):
        adb("shell", "wm", "size", size)
        adb("shell", "am", "force-stop", PACKAGE)
        adb("shell", "am", "start", "-W", "-n", ACTIVITY)
        node("Главная")
        show_servers()
        visible_after_scroll("OfflineSubscriptionCheck")
        tap("Подписка")
        visible_after_scroll("Купить подписку Phantom")
        tap("Настройки")
        node("Настройки")
        screenshot(shot)
finally:
    adb("shell", "wm", "size", "reset")
    adb("shell", "wm", "density", "reset")
