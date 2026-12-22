"""Invoke only in an explicitly authorized GitHub-hosted job with a disposable exact Xray checkout.
This script never creates workflows, fetches repos, edits the checkout, or launches on operational hosts.
"""
import json,os,subprocess,sys,tempfile
from pathlib import Path
TESTS={"TestPhantomQAExistingAssociationOnValidatedPath","TestPhantomQADeadAssociationIsNotAReplacement"}
XRAY="676eaf66f8f05d4d558ee7a74b4736623d3feeb9"
QUIC="v0.61.1-0.20260806010916-184d081eef3e"
def proof(events,rc):
    seen={a["Test"] for a in events if a.get("Action")=="run" and a.get("Test") in TESTS}
    passed={a["Test"] for a in events if a.get("Action")=="pass" and a.get("Test") in TESTS}
    bad=[a for a in events if a.get("Test") in TESTS and a.get("Action") in ("skip","fail")]
    return rc==0 and seen==passed==TESTS and not bad
def main():
    if os.environ.get("GITHUB_ACTIONS")!="true" or os.environ.get("QA_RUNNER_ENVIRONMENT")!="github-hosted" or os.environ.get("RUNNER_OS")!="Linux":
        raise SystemExit("HOLD: GitHub-hosted Linux only; explicitly pass QA_RUNNER_ENVIRONMENT from runner.environment")
    tree=Path.cwd(); test=Path(__file__).with_name("qa_phantom_hy_generation_test.go").resolve()
    env=dict(os.environ,GOWORK="off",GOTOOLCHAIN="local",GOFLAGS="")
    def get(a):
        return subprocess.check_output(a,cwd=tree,env=env,text=True,timeout=45).strip()
    if get(["git","rev-parse","HEAD"])!=XRAY or get(["git","status","--porcelain"]):
        raise SystemExit("HOLD: clean pinned upstream checkout required")
    m=json.loads(get(["go","list","-mod=readonly","-m","-json","github.com/apernet/quic-go"]))
    if m.get("Version")!=QUIC or m.get("Replace"):
        raise SystemExit("HOLD: QUIC graph differs from pinned release")
    key=tree/"transport/internet/hysteria"/test.name
    if key.exists():raise SystemExit("HOLD: existing real file must not be masked")
    with tempfile.TemporaryDirectory() as td:
        overlay=Path(td)/"overlay.json";overlay.write_text(json.dumps({"Replace":{str(key):str(test)}}))
        p=subprocess.run(["go","test","-json","-mod=readonly","-p=2","-count=1","-timeout=35s","-overlay",str(overlay),"-run","^TestPhantomQA(ExistingAssociationOnValidatedPath|DeadAssociationIsNotAReplacement)$","./transport/internet/hysteria"],env=env,cwd=tree,capture_output=True,text=True,timeout=420)
        events=[]
        for line in p.stdout.splitlines():
            try:e=json.loads(line)
            except ValueError:continue
            if isinstance(e,dict):events.append(e)
            if isinstance(e,dict) and e.get("Test") in TESTS and e.get("Action") in ("run","fail","pass","skip","output"):
                print(e.get("Test"),e.get("Action"),e.get("Output","").rstrip())
        if not proof(events,p.returncode):
            raise SystemExit("NOT PROVEN: both exact native tests must execute and pass; no fallback or retest on production")
        print("PASS: loopback native evidence only. Not an APK, Android roaming, Hysteria application authentication or WhatsApp.")
if __name__=="__main__":main()
