"""Disposable emulator proof. No access credential or owner data on the runner."""
from pathlib import Path
import re
import subprocess
import time
from xml.etree import ElementTree

PKG = "xyz.wraithnet.phantom"


def adb(*args):
    return subprocess.check_output(["adb", *args], timeout=100, text=True)


def ui(label, *, scroll=False, click=False):
    for attempt in range(14):
        path = f"/sdcard/private-proof-{time.monotonic_ns()}.xml"
        adb("shell", "uiautomator", "dump", path)
        try:
            result = adb("shell", "cat", path)
        except subprocess.CalledProcessError:
            continue
        if "</hierarchy>" in result:
            tree = ElementTree.fromstring(result[:result.index("</hierarchy>") + 12])
            for node in tree.iter("node"):
                if label in (node.get("text"), node.get("content-desc")):
                    if click:
                        x, y, x1, y1 = map(int, re.findall(r"\d+", node.get("bounds")))
                        adb("shell", "input", "tap", str((x+x1)//2), str((y+y1)//2))
                    return
            if scroll and attempt:
                adb("shell", "input", "swipe", "540", "1620", "540", "640", "420")
        time.sleep(0.6)
    raise RuntimeError(f"Missing control: {label}")


def install(path, *args):
    print(adb("install", "--no-incremental", *args, path), flush=True)


def installed():
    info = adb("shell", "dumpsys", "package", PKG)
    return int(re.search(r"versionCode=(\d+)", info)[1]), re.search(r"versionName=(\S+)", info)[1]


install("previous.apk", "-g")
old, previous = installed()
adb("shell", "svc", "wifi", "disable")
adb("shell", "svc", "data", "disable")
activity = PKG + "/.MainActivity"
adb("shell", "am", "start", "-W", "-n", activity, "-a", "android.intent.action.VIEW",
    "-d", "vless://00000000-0000-4000-8000-000000000001@192.0.2.1:443#PersonalUpgrade")
ui("PersonalUpgrade")
adb("shell", "am", "force-stop", PKG)
install("signed/Phantom.apk", "-r")
code, version = installed()
gradle = Path("selected.gradle").read_text()
assert code > old and code == int(re.search(r"versionCode = (\d+)", gradle)[1])
assert version == re.search(r'versionName = "([^"]+)"', gradle)[1]
print("Upgrade", previous, old, "to", version, code, flush=True)
adb("shell", "am", "start", "-W", "-n", activity)
ui("PersonalUpgrade")
ui("Настройки", click=True)
ui("О приложении", scroll=True, click=True)
ui("Версия " + version, click=True)
ui("Личная бета")
ui("Отмена", click=True)
ui("Получать бета-обновления")
print("Signed upgrade, profile retention and owner activation dialog verified", version, flush=True)
