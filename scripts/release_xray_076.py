#!/usr/bin/env python3
"""Verify the reviewed Phantom 0.3.76 Xray input; never execute selected source in a signer."""
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import shutil
import sys
import zipfile

SOURCE = "7df65131f00b121a306e5e4a5e28dc999207aa32"
BETA_079 = "b6ce5c59c9d8c743cc85eab4effb359bf9d1a79f"
BETA_080 = "b486739fe65b072eff43264fc99c823c12683592"
BETA_081 = "9cd1cdbd082c2bf1e3a371dfe02098e2b9b432d8"
BETA_082 = "4918afe0e7bd1bf9b587f51059eea6b872b71043"
BETA_083 = "a204dc61236eb69ad4865e37d7ba93568623d55f"
BETA_084 = "675e9d8abd252aaa4b2abf6bfd05aa8d7dfea74a"
BETA_078 = "5c6f66e49f6f57270c6541c8f4f8973acf365007"
SOURCE_077 = "1368cbbeb6928dfee23d8a5d30138b1add8d3672"
AAR = "a7e4965a79b65cd4160f822b6cc8d82162a02faba44027b27372d2e44eb9a4d7"
SIZE = 164375146
ELF = {
    "arm64-v8a": "e27d62b85d53292b3ed2128838419e4b3987926b4310801d3e1054506d023ef9",
    "armeabi-v7a": "7068d731cae57c45e30c063da2d7cc71fc602f338f98a00bc7936c59e6bd8d54",
    "x86": "1afc9131d576cb1c33c77d8de3bbfb37aa1a6e782115b909bb601537f92a178d",
    "x86_64": "8f5b1795007c9d419bf9d7e9d45ee2aace4b279420a13b6deba8cf6c60b72d1f",
}
ARTIFACT_ID = 17577821411
ARCHIVE = "8cb51d851068eca08da691dade5e283b5109217e35dfe599c785744dec397795"
RUN = 51129640710
HEAD = "55758af24ab8d5c0b550381c1616b1453ea10d7f"
REPO = "georg1995105-hash/Phantom"
WORKFLOW = ".github/workflows/mobile-xhttp-native-input-076.yml"
NAME = "phantom-native-input-076-a7e4965a"

def require(ok, msg):
    if not ok:
        raise SystemExit(msg)

def digest(stream):
    return hashlib.file_digest(stream, "sha256").hexdigest()

def verify(path, kind):
    if kind == "aar":
        require(path.stat().st_size == SIZE, "Incorrect AAR length")
        with path.open("rb") as f:
            require(digest(f) == AAR, "Incorrect AAR digest")
    prefix = "jni/" if kind == "aar" else "lib/"
    with zipfile.ZipFile(path) as z:
        names = z.namelist()
        require(len(names) == len(set(names)), "Duplicate archive path")
        want = {prefix + abi + "/libgojni.so": value for abi, value in ELF.items()}
        found = {p for p in names if p.startswith(prefix) and p.endswith("/libgojni.so")}
        require(found == set(want), "Incorrect 4-ABI set")
        for p, expected in want.items():
            with z.open(p) as f:
                require(digest(f) == expected, "Incorrect ELF: " + p)
    print("Verified 4 reviewed Xray ELF files in " + kind)

class MissingRecord(Exception):
    """The API returned an explicit HTTP 404, not a local CLI/transport failure."""


def api(path):
    res = subprocess.run(["gh", "api", "--include", "repos/" + REPO + "/" + path],
                         stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    headers, gap, body = res.stdout.partition("\n\n")
    status = re.fullmatch(r"HTTP/\d+(?:\.\d+)?\s+([0-9]{3})(?:\s+[^\r\n]*)?",
                          headers.split("\n", 1)[0].strip())
    require(gap and status, "No authenticated GitHub response status")
    if res.returncode and status[1] == "404" and json.loads(body).get("message") == "Not Found":
        raise MissingRecord(path)
    require(res.returncode == 0 and status[1] == "200", "Unexpected GitHub metadata response")
    return json.loads(body)


def retained(path):
    try:
        return api(path)
    except MissingRecord:
        # GitHub sometimes masks missing permissions as 404. Demonstrate read access
        # to this repository's Actions metadata before taking the reconstruction path.
        listing = api("actions/runs?per_page=1")
        require(isinstance(listing.get("workflow_runs"), list) and
                isinstance(listing.get("total_count"), int), "Cannot verify Actions read access")
        return None

def fetch(path):
    # This function is called only in the unsigned build job; use an Actions-read credential.
    require(os.environ["GITHUB_REPOSITORY"] == REPO, "Unexpected repository")
    run = retained(f"actions/runs/{RUN}")
    if run is None:
        return "rebuild"
    require((run["head_sha"], run["path"], run["event"], run["status"], run["conclusion"],
             run["head_repository"]["full_name"]) ==
            (HEAD, WORKFLOW, "push", "completed", "success", REPO), "Unexpected native build provenance")
    # The reviewed delivery is intentionally short-lived. If it was removed, only
    # a deterministic reconstruction from the approved public source is allowed.
    data = retained(f"actions/runs/{RUN}/artifacts?name={NAME}&per_page=100")
    if data is None:
        return "rebuild"
    require(data["total_count"] == len(data["artifacts"]) <= 1, "Ambiguous delivery")
    if not data["artifacts"]:
        return "rebuild"
    art = data["artifacts"][0]
    require(art["id"] == ARTIFACT_ID and art["name"] == NAME and
            art["workflow_run"]["id"] == RUN and art["workflow_run"]["head_sha"] == HEAD,
            "Unexpected native artifact provenance")
    if art["expired"]:
        return "rebuild"
    require(art["digest"] == "sha256:" + ARCHIVE, "Delivery archive digest changed")
    with path.open("wb") as target:
        subprocess.run(["gh", "api", f"repos/{REPO}/actions/artifacts/{ARTIFACT_ID}/zip"],
                       check=True, stdout=target)
    with path.open("rb") as f:
        require(digest(f) == ARCHIVE, "Incorrect delivery archive")
    with zipfile.ZipFile(path) as z:
        require(z.namelist() == ["libv2ray.aar"] and z.getinfo("libv2ray.aar").file_size == SIZE,
                "Unexpected delivery archive layout")
        with z.open("libv2ray.aar") as src, open("app/libs/libv2ray.aar", "wb") as dst:
            shutil.copyfileobj(src, dst)
    verify(Path("app/libs/libv2ray.aar"), "aar")
    return "pinned"

def require_private_beta():
    inputs = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text())["inputs"]
    require(inputs.get("source_sha") == os.environ["SOURCE_SHA"] in (BETA_078, BETA_079, BETA_080, BETA_081, BETA_082, BETA_083, BETA_084) and
            str(inputs.get("standalone_beta")).lower() == "true" and
            str(inputs.get("private_candidate")).lower() == "true" and
            str(inputs.get("publish_release")).lower() == "false" and
            inputs.get("release_channel") == "stable",
            "Diagnostics source is approved only for standalone private Beta")
    if os.environ["SOURCE_SHA"] == BETA_082:
        require(inputs.get("beta_base_run") == "52536103702" and
                str(inputs.get("promote_private")).lower() == "false" and
                all(inputs.get(key, "") == "" for key in ("private_base_run", "candidate_run_id", "candidate_apk_sha256")),
                "Reviewed .82 requires the exact delivered .81 private upgrade baseline; no reuse or promotion")
    if os.environ["SOURCE_SHA"] == BETA_083:
        require(inputs.get("beta_base_run") == "52592559354" and
                str(inputs.get("promote_private")).lower() == "false" and
                all(inputs.get(key, "") == "" for key in ("private_base_run", "candidate_run_id", "candidate_apk_sha256")),
                "Reviewed .83 requires the exact delivered .82 private upgrade baseline; no reuse or promotion")
    if os.environ["SOURCE_SHA"] == BETA_084:
        require(inputs.get("beta_base_run") == "52635807687" and
                str(inputs.get("promote_private")).lower() == "false" and
                all(inputs.get(key, "") == "" for key in ("private_base_run", "candidate_run_id", "candidate_apk_sha256")),
                "Reviewed .84 requires the exact delivered .83 private upgrade baseline; no reuse or promotion")


def main(argv):
    mode, arg = argv[1:]
    if mode == "verify-apk":
        apk = Path(arg)
        # Reuse must not promote an unrelated pre-existing .76 archive from a different source.
        aapt = Path(os.environ["ANDROID_HOME"]) / "build-tools/35.0.0/aapt"
        line = subprocess.check_output([str(aapt), "dump", "badging", str(apk)], text=True).splitlines()[0]
        if os.environ["SOURCE_SHA"] == BETA_078 or " versionName='0.3.78'" in line:
            require_private_beta()
            require(os.environ["SOURCE_SHA"] == BETA_078 and
                    re.match(r"package: name='xyz\.wraithnet\.phantom\.beta' versionCode='105' versionName='0\.3\.78'(?: |$)", line),
                    "Unexpected diagnostics Beta package, version or source")
            verify(apk, "apk")
        elif os.environ["SOURCE_SHA"] == BETA_079 or " versionName='0.3.79'" in line:
            require_private_beta()
            require(os.environ["SOURCE_SHA"] == BETA_079 and
                    re.match(r"package: name='xyz\.wraithnet\.phantom\.beta' versionCode='106' versionName='0\.3\.79'(?: |$)", line),
                    "Unexpected diagnostics Beta package, version or source")
            verify(apk, "apk")
        elif os.environ["SOURCE_SHA"] == BETA_080 or " versionName='0.3.80'" in line:
            require_private_beta()
            require(os.environ["SOURCE_SHA"] == BETA_080 and
                    re.match(r"package: name='xyz\.wraithnet\.phantom\.beta' versionCode='107' versionName='0\.3\.80'(?: |$)", line),
                    "Unexpected audited private Beta package, version or source")
            verify(apk, "apk")
        elif os.environ["SOURCE_SHA"] == BETA_081 or " versionName='0.3.81'" in line:
            require_private_beta()
            require(os.environ["SOURCE_SHA"] == BETA_081 and
                    re.match(r"package: name='xyz\.wraithnet\.phantom\.beta' versionCode='108' versionName='0\.3\.81'(?: |$)", line),
                    "Unexpected audited private Beta package, version or source")
            verify(apk, "apk")
        elif os.environ["SOURCE_SHA"] == BETA_082 or " versionName='0.3.82'" in line:
            require_private_beta()
            require(os.environ["SOURCE_SHA"] == BETA_082 and
                    re.match(r"package: name='xyz\.wraithnet\.phantom\.beta' versionCode='109' versionName='0\.3\.82'(?: |$)", line),
                    "Unexpected audited private Beta .82 package, version or source")
            verify(apk, "apk")
        elif os.environ["SOURCE_SHA"] == BETA_083 or " versionName='0.3.83'" in line:
            require_private_beta()
            require(os.environ["SOURCE_SHA"] == BETA_083 and
                    re.match(r"package: name='xyz\.wraithnet\.phantom\.beta' versionCode='110' versionName='0\.3\.83'(?: |$)", line),
                    "Unexpected audited private Beta .83 package, version or source")
            verify(apk, "apk")
        elif os.environ["SOURCE_SHA"] == BETA_084 or " versionName='0.3.84'" in line:
            require_private_beta()
            require(os.environ["SOURCE_SHA"] == BETA_084 and
                    re.match(r"package: name='xyz\.wraithnet\.phantom\.beta' versionCode='111' versionName='0\.3\.84'(?: |$)", line),
                    "Unexpected audited private Beta .84 package, version or source")
            verify(apk, "apk")
        elif " versionName='0.3.76'" in line or os.environ["SOURCE_SHA"] == SOURCE:
            require(os.environ["SOURCE_SHA"] == SOURCE and
                    re.match(r"package: name='xyz\.wraithnet\.phantom(?:\.beta)?' versionCode='103' versionName='0\.3\.76'(?: |$)", line),
                    "Release source, package, or version mismatch")
            verify(apk, "apk")
        elif " versionName='0.3.77'" in line or os.environ["SOURCE_SHA"] == SOURCE_077:
            require(os.environ["SOURCE_SHA"] == SOURCE_077 and
                    re.match(r"package: name='xyz\.wraithnet\.phantom(?:\.beta)?' versionCode='104' versionName='0\.3\.77'(?: |$)", line),
                    "Release source, package, or version mismatch")
            verify(apk, "apk")
    elif mode == "select":
        head = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
        require(os.environ["SOURCE_SHA"] == head, "Source checkout mismatch")
        if head in (BETA_078, BETA_079, BETA_080, BETA_081, BETA_082, BETA_083, BETA_084):
            require_private_beta()
        if head in (SOURCE, SOURCE_077, BETA_078, BETA_079, BETA_080, BETA_081, BETA_082, BETA_083, BETA_084):
            Path("app/libs").mkdir(parents=True, exist_ok=True)
            selected = fetch(Path(arg))
        else:
            gradle = Path("app/build.gradle.kts").read_text()
            require(not Path("tools/mobile-xhttp/native/apply.py").exists() and
                    not re.search(r'^\s*versionName\s*=\s*"0\.3\.(?:76|77|78|79|80|81|82|83|84)"\s*$', gradle, re.M),
                    "This source requires an explicit reviewed Xray engine lock")
            selected = "upstream"
        with open(os.environ["GITHUB_OUTPUT"], "a") as out:
            print("mode=" + selected, file=out)
    elif mode == "verify-aar":
        verify(Path(arg), "aar")
    else:
        raise SystemExit("Unexpected mode")

if __name__ == "__main__":
    main(sys.argv)
