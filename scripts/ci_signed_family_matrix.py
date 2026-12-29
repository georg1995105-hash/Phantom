"""Exact signed .83 family matrix; disposable GitHub-hosted AVD only."""
import ast
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shlex
import subprocess
import time
from urllib.parse import parse_qs, unquote, urlsplit
import urllib.request
from xml.etree import ElementTree

MAIN = "xyz.wraithnet.phantom"
PKG = MAIN + ".beta"
ACTIVITY = PKG + "/" + MAIN + ".MainActivity"
STANDALONE = True
SOURCE = "a204dc61236eb69ad4865e37d7ba93568623d55f"
APK_SHA = "604ad531205eacffb6153d14a585a2c93c87048b40a69fcdc491ab720c1b4727"
FIXTURE_SHA = "f1b02e57a85797b0096c87e24a0c480b6c174333"
RAW_ROOT = "https://raw.githubusercontent.com/georg1995105-hash/Phantom/" + FIXTURE_SHA + "/scripts/fixtures/"
FEEDS = [
    ("NeutralJsonFixture", "neutral-third-party-json.txt",
     "dce15c8f01b39683c3f621787ce3ea25177967b92c11f92c27f7655a0584bd80",
     ["NeutralJsonFixture"]),
    ("NeutralBase64Vless", "neutral-third-party-base64.txt",
     "e32f9e760340bb01380b0dace8650b95c3f410e3a3beec4d92826f97b3046793",
     ["NeutralBase64Vless", "NeutralBase64Trojan", "NeutralBase64Shadowsocks",
      "NeutralBase64Hy2", "NeutralBase64Tuic", "NeutralBase64AnyTls"]),
]
# Reuse only specifically named, reviewed helpers from the trusted signed
# harness. Do not execute its top-level install, upgrade or acceptance script.
helper_names = {"adb", "ui", "install", "installed", "same_install_identity",
    "snapshot", "synthetic_store_marker", "stopped", "public_fixture_ui_labels",
    "require_no_direct_fixture_response"}
tree = ast.parse(Path("scripts/private_upgrade.py").read_text())
defs = [n for n in tree.body if isinstance(n, ast.FunctionDef) and n.name in helper_names]
assert {n.name for n in defs} == helper_names
exec(compile(ast.Module(body=defs,type_ignores=[]),"trusted signed QA helpers","exec"), globals())

def top():
    for _ in range(3):
        adb("shell", "input", "swipe", "540", "600", "540", "1680", "350")

def exact_header(title, remote=False):
    top()
    ui("Обновить подписку " + title if remote else title, scroll=True)
    labels = public_fixture_ui_labels()
    if "Раскрыть подписку " + title in labels:
        ui("Раскрыть подписку " + title, click=True)
        ui("Свернуть подписку " + title, scroll=True)
    else:
        assert "Свернуть подписку " + title in labels, "Expected exact group semantics"

def import_text(value):
    adb("shell", shlex.join(["am","start","-W","-n",ACTIVITY,"-a","android.intent.action.SEND",
                             "-t","text/plain","--es","android.intent.extra.TEXT",value]))

def read_counts():
    with urllib.request.urlopen("http://127.0.0.1:34301/FamilyMatrixCounts", timeout=5) as r:
        return json.load(r)

def read_proof(proof):
    with urllib.request.urlopen("http://127.0.0.1:34301/VpnTransferProof/"+proof,timeout=5) as r:
        return json.load(r)["request"]

def wait_until(predicate, seconds, failure):
    until=time.monotonic()+seconds
    while time.monotonic()<until:
        v=predicate()
        if v:
            return v
        time.sleep(.4)
    raise AssertionError(failure)

def current_session():
    state,tun=snapshot()
    if tun and state.get("vpn_status")=="connected":
        ref=state.get("vpn_last_profile_ref")
        since=int(state.get("vpn_connected_since_elapsed") or 0)
        if ref and since>0:return since,ref
    return None

def exact_profile_digests(raw):
    return {hashlib.sha256(v.encode()).hexdigest() for v in (raw,raw.replace("/",r"\/"))}

def select_connected(group,name,raw,previous):
    exact_header(group)
    top()
    ui("Выбрать сервер "+name,scroll=True,click=True)
    if previous is None:
        top()
        ui("Подключить VPN",click=True)
    expected=exact_profile_digests(raw)
    def good():
        state=current_session()
        return state if state and state[1] in expected and (previous is None or state[0]>previous[0]) else None
    state=wait_until(good,65,"Exact selected synthetic profile did not become connected")
    top()
    ui("Подключено")
    return state

def prove_transfer(tag,session):
    assert current_session()==session and adb("shell","id","-u").strip()=="2000"
    before=read_counts()[tag]["transfer"]
    proof=secrets.token_hex(8)
    payload=secrets.token_bytes(1048576)
    request=(f"POST /VpnTransfer HTTP/1.1\r\nHost: 198.18.0.1:34301\r\n"
             f"Content-Length: {len(payload)}\r\nX-Phantom-Proof-Id: {proof}\r\nConnection: close\r\n\r\n").encode()+payload
    response=subprocess.run(["adb","shell","-T","toybox","nc","-w","5","-W","12","198.18.0.1","34301"],
                            input=request,capture_output=True,timeout=25)
    headers,_,body=response.stdout.partition(b"\r\n\r\n")
    origin=read_proof(proof)
    after=read_counts()[tag]["transfer"]
    good=(response.returncode==0 and bool(re.match(rb"HTTP/1\.[01] 200\b",headers)) and
          body==hashlib.sha256(payload).digest()*32768 and
          origin.get("uploadBytes")==1048576 and origin.get("responseBytes")==1048576 and after>before)
    print("QA_MATRIX_TRANSFER",tag,json.dumps({"ok":good,"exit":response.returncode,
        "bodyBytes":len(body),"origin":origin,"peerDelta":after-before}),flush=True)
    assert good,"Exact peer/Android TUN transfer was not proved"

def prove_feed_rows(feed):
    title,_,_,names=feed
    exact_header(title,remote=True)
    for name in names:
        top()
        ui("Выбрать сервер "+name,scroll=True)

def refresh(feed,tag,session,expect_success=True):
    title,_,_,_=feed
    top()
    label="Обновить подписку "+title
    ui(label,scroll=True)
    original=synthetic_store_marker()
    before=read_counts()
    ui(label,click=True)
    if not expect_success:
        ui("Ошибка обновления · серверы сохранены",scroll=True)
        assert current_session()==session and synthetic_store_marker()==original
        after=read_counts()
        assert all(after[k]["refresh"]==before[k]["refresh"] for k in before)
        print("QA_MATRIX_REFRESH_EXPLICIT_BLOCK noPeer=true storeRetained=true sameSession=true",flush=True)
        return
    def good():
        now=read_counts()
        return now if now[tag]["refresh"]>before[tag]["refresh"] and synthetic_store_marker()!=original else None
    after=wait_until(good,35,"Ordinary signed refresh did not both reach the exact peer and persist the feed")
    assert all(after[k]["refresh"]==before[k]["refresh"] for k in before if k!=tag)
    assert current_session()==session
    top();ui(label,scroll=True,absent=("Ошибка обновления · серверы сохранены",))
    prove_feed_rows(feed)
    print("QA_MATRIX_REFRESH_PASS",tag,title,json.dumps({"normalTLS":True,"peerDelta":after[tag]["refresh"]-before[tag]["refresh"],
         "storeChanged":True,"allRowsVisible":True,"sameSession":True}),flush=True)

def stop_current():
    state,tun=snapshot()
    if tun or state.get("vpn_requested")=="true":
        top()
        labels=public_fixture_ui_labels()
        label="Отключить VPN" if "Отключить VPN" in labels else "Отменить подключение"
        ui(label,click=True)
    wait_until(stopped,25,"Ordinary UI stop did not persist")
    top()
    ui("Отключено")

def hy2_json(link,blocked=False):
    peer=urlsplit(link)
    q=parse_qs(peer.query)
    assert peer.scheme=="hysteria2" and peer.hostname and peer.port and peer.username and q.get("pcs")
    outbound={"tag":"proxy","protocol":"hysteria","settings":{"version":2,
        "address":peer.hostname,"port":peer.port},
        "streamSettings":{"network":"hysteria","security":"tls","hysteriaSettings":{"version":2,
          "auth":unquote(peer.username),"udpIdleTimeout":60},
          "tlsSettings":{"serverName":q["sni"][0],"alpn":["h3"],"fingerprint":"chrome",
                         "pinnedPeerCertSha256":q["pcs"][0]},
          "finalmask":{"quicParams":{"disableChromeParrot":True,"keepAlivePeriod":15}}}}
    return {"remarks":"QaHy2Blocked" if blocked else "QaHy2Json",
        "inbounds":[{"tag":"client","protocol":"socks"}],
        "outbounds":[outbound,{"tag":"direct","protocol":"freedom","settings":{"domainStrategy":"UseIPv4"}},
                     {"tag":"block","protocol":"blackhole"}],
        "routing":{"rules":[{"type":"field","domain":["full:raw.githubusercontent.com"],
                   "outboundTag":"block" if blocked else "direct"},
                  {"type":"field","inboundTag":["client"],"outboundTag":"proxy"}]}}

def run():
    assert os.environ.get("RUNNER_ENVIRONMENT")=="github-hosted"
    assert os.environ.get("GITHUB_WORKFLOW_REF")=="georg1995105-hash/Phantom/.github/workflows/qa-signed-083-family-matrix.yml@refs/heads/main"
    assert os.environ.get("GITHUB_EVENT_NAME")=="workflow_dispatch" and os.environ.get("GITHUB_ACTOR")=="georg1995105-hash"
    assert os.environ.get("GITHUB_TRIGGERING_ACTOR")=="georg1995105-hash"
    assert os.environ.get("PHANTOM_QA_FAMILY_MATRIX")=="1"
    assert adb("shell","getprop","ro.kernel.qemu").strip()=="1"
    assert Path("signed/source-commit.txt").read_text().strip()==SOURCE
    with Path("signed/Phantom.apk").open("rb") as f:assert hashlib.file_digest(f,"sha256").hexdigest()==APK_SHA
    fixture=Path("app/src/androidTest/assets/peers.json")
    peers=json.loads(fixture.read_text())
    required={"vmess","trojan","shadowsocks","hysteria2","tuic","anytls","tuic-fallback-v4","tuic-fallback-v6"}
    assert required<=set(peers),"Existing peer fixture not complete"
    for title,path,digest,_ in FEEDS:
        url=RAW_ROOT+path
        with urllib.request.urlopen(url,timeout=20) as r:
            assert r.status==200 and r.geturl()==url
            assert hashlib.sha256(r.read(4096)).hexdigest()==digest
    assert all(c["refresh"]==0 and c["transfer"]==0 for c in read_counts().values())
    install("signed/Phantom.apk","-g")
    assert installed()==(110,"0.3.83")
    identity=same_install_identity(PKG)
    adb("shell","am","start","-W","-n",ACTIVITY)
    ui("Скопируйте ссылку подписки, затем нажмите «Добавить подписку или ключ».")
    require_no_direct_fixture_response()
    for feed in FEEDS:
        import_text(RAW_ROOT+feed[1]);prove_feed_rows(feed)
        assert all(x["refresh"]==0 for x in read_counts().values()),"Disconnected import reached remote VPN peer"
    print("QA_MATRIX_NEUTRAL_JSON_AND_BASE64_DISCONNECTED_IMPORT_PASS normalTLS=true",flush=True)
    adb("shell","appops","set",PKG,"ACTIVATE_VPN","allow")
    live=[("qa-vmess","VMess",peers["vmess"])]
    for key,name,tag in [("trojan","QaLiveTrojan","qa-trojan"),("shadowsocks","QaLiveShadowsocks","qa-shadowsocks"),
                ("tuic","QaLiveTuic","qa-tuic"),("anytls","QaLiveAnyTls","qa-anytls"),
                ("tuic-fallback-v4","QaLiveTuicV4","endpoint-fallback"),
                ("tuic-fallback-v6","QaLiveTuicV6","endpoint-fallback-v6")]:
        live.append((tag,name,peers[key]+"#"+name))
    local_b64=base64.b64encode(("\n".join(raw for _,_,raw in live)+"\n").encode()).decode()
    import_text(local_b64)
    exact_header("VMess")
    for _,name,_ in live:
        top();ui("Выбрать сервер "+name,scroll=True)
    hy=[hy2_json(peers["hysteria2"],False),hy2_json(peers["hysteria2"],True)]
    compact=lambda x:json.dumps(x,separators=(",",":"),ensure_ascii=False)
    import_text(compact(hy))
    exact_header("QaHy2Json")
    print("QA_MATRIX_SYNTHETIC_LIVE_MIXED_BASE64_AND_JSON_IMPORTED",flush=True)
    cases=[(tag,"VMess",name,raw) for tag,name,raw in live]
    cases.insert(3,("qa-hysteria2","QaHy2Json","QaHy2Json",compact(hy[0])))
    failures=[]
    current=None
    for tag,group,name,raw in cases:
        try:
            current=select_connected(group,name,raw,current)
            prove_transfer(tag,current)
            for feed in FEEDS:
                refresh(feed,tag,current)
            prove_transfer(tag,current)
            assert same_install_identity(PKG)==identity
            print("QA_MATRIX_FAMILY_PASS",tag,"twoNeutralFeeds=true noDirectProof=true sameSession=true",flush=True)
        except Exception as error:
            # Do not log synthetic credentials from raw links, urllib/ADB messages.
            failures.append(tag)
            print("QA_MATRIX_FAMILY_FAILED",tag,type(error).__name__,flush=True)
            stop_current();current=None
    try:
        current=select_connected("QaHy2Json","QaHy2Blocked",compact(hy[1]),current)
        prove_transfer("qa-hysteria2",current)
        refresh(FEEDS[0],"qa-hysteria2",current,False)
        prove_transfer("qa-hysteria2",current)
    except Exception as error:
        print("QA_MATRIX_NEGATIVE_FAILED",type(error).__name__,flush=True)
        failures.append("explicit-blackhole")
    finally:
        stop_current()
        require_no_direct_fixture_response()
    assert same_install_identity(PKG)==identity and installed()==(110,"0.3.83")
    print("QA_MATRIX_RESULTS",json.dumps({"failed":failures,"attempted":[tag for tag,_,_,_ in cases],
        "periodicWorker":"not run in this signed ordinary manual phase; real 1h interval remains"}),flush=True)
    assert not failures,"One or more exact family refresh/negative scenarios remain unproved"

if __name__=="__main__":
    run()
