from pathlib import Path
import shutil
q=Path('fixture/scripts/ci_protocol_peers.py');s=q.read_text();old='    def do_GET(self):\n';assert s.count(old)==1
s=s.replace(old,old+'''        if self.path == "/qa-stream-segment":
            self.protocol_version = "HTTP/1.1"
            self.close_connection = False
            self.send_response(200)
            self.send_header("Content-Length", "1048576")
            self.send_header("X-Test-Peer", "synthetic-076")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Connection", "keep-alive")
            self.end_headers()
            chunk = b"Z" * 65536
            for i in range(16):
                self.wfile.write(chunk)
            return
''')
compile(s,str(q),'exec');q.write_text(s)
shutil.copyfile('qa/steady076/Probe.java','fixture/scripts/qa_android_uid/Probe.java')
shutil.copyfile('tools/mobile-xhttp/app_ab_probe.py','fixture/scripts/app_ab_probe.py')
shutil.copyfile('qa/steady076/run.py','fixture/scripts/steady076.py')
