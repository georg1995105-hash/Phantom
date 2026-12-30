"""Strict observations for the disposable Android upgrade test (no app hooks)."""
import shlex
import subprocess
import time


GONE = "PHANTOM_PROCESS_GONE"
UI_PATH = "/sdcard/phantom-ui.xml"


def process_stat_command(pid):
    assert type(pid) is int and pid > 1
    path = f"/proc/{pid}"
    # Read first, then distinguish disappearance from an actual read error.
    # A failed ADB/root command or unreadable live PID must never imply death.
    return (
        'test "$(getprop ro.kernel.qemu)" = 1 && test "$(id -u)" = 0 && '
        'test -r /proc/self/stat || exit 97; '
        f'if record=$(cat {path}/stat 2>/dev/null); then printf "%s\\n" "$record"; '
        f'elif [ ! -d {path} ]; then printf "%s\\n" {GONE}; '
        'else echo "Cannot read an existing process stat" >&2; exit 98; fi'
    )


def old_process_terminated(stat, pid, started):
    value = stat.strip()
    if value == GONE:
        return True
    head, separator, tail = value.rpartition(") ")
    fields = tail.split()
    assert separator and head.startswith(f"{pid} (") and len(fields) >= 20, (
        "Malformed process observation")
    assert fields[19].isdigit() and int(fields[19]) > 0, "Invalid process start time"
    assert int(fields[19]) == started, "The old PID was unexpectedly reused"
    assert len(fields[0]) == 1 and fields[0] in "RSDZTWtXxKPI", "Invalid process state"
    return fields[0] == "Z"


def wait_for_verified_main_exit(pid, started, check_output=subprocess.check_output, sleep=time.sleep):
    command = ["adb", "shell", shlex.join(["su", "0", "sh", "-c", process_stat_command(pid)])]
    # Keep the existing observation budget and strict timeout.
    for _ in range(25):
        stat = check_output(command, text=True, stderr=subprocess.STDOUT, timeout=8)
        if old_process_terminated(stat, pid, started):
            return
        sleep(.1)
    raise AssertionError("The verified main process did not terminate")


def fresh_ui_xml(package, allow_missing=False, check_output=subprocess.check_output):
    def shell(*args, timeout):
        return check_output(["adb", "shell", *args], text=True,
                            stderr=subprocess.STDOUT, timeout=timeout)

    # UIAutomator can report a missing root without overwriting an existing XML.
    # Never parse old XML as proof of a successful navigation or screenshot.
    shell("rm", "-f", UI_PATH, timeout=5)
    dump = shell("uiautomator", "dump", UI_PATH, timeout=35)
    try:
        xml = shell("cat", UI_PATH, timeout=8)
    except subprocess.CalledProcessError as error:
        if not (allow_missing and error.returncode == 1 and
                "No such file or directory" in (error.output or "")):
            raise
        crash = check_output(["adb", "logcat", "-b", "crash", "-d", "-t", "100"],
                             text=True, stderr=subprocess.STDOUT, timeout=8)
        assert package not in crash, "Phantom crashed during the missing UI dump"
        assert package not in shell("dumpsys", "activity", "lastanr", timeout=8), (
            "Phantom ANR during the missing UI dump")
        print(f"Fresh UI unavailable; dump output: {dump!r}", flush=True)
        return None
    assert xml.strip(), "Empty UI hierarchy"
    return xml


def compact_server_rtts(root):
    """Match only the same server row, including API 37's sibling semantics."""
    import re
    parents = {child: parent for parent in root.iter() for child in parent}
    prefix = "Выбрать сервер "
    measured = {}
    for row in root.iter("node"):
        label = row.get("content-desc", "")
        if not label.startswith(prefix):
            continue
        container = parents.get(row)
        if container is None or not row.get("bounds") or container.get("bounds") != row.get("bounds"):
            container = row
        nodes = list(container.iter("node"))
        if sum(n.get("content-desc", "").startswith(prefix) for n in nodes) != 1:
            continue
        values = [n.get("text", "") for n in nodes if re.fullmatch(r"[1-9][0-9]* мс", n.get("text", ""))]
        if len(values) == 1:
            measured[label[len(prefix):]] = values[0]
    return measured
