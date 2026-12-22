from pathlib import Path
import shutil
q=Path('fixture/scripts/ci_protocol_peers.py');s=q.read_text();old='    def do_GET(self):\n';assert s.count(old)==1
s=s.replace(old,old+'''        if self.path == "/qa-tcp-frames":
            import struct, time as frame_clock
            self.protocol_version = "HTTP/1.1"
            self.close_connection = True
            self.send_response(200)
            from pathlib import Path as QPath
            here = QPath.cwd()
            (here / "qa_trace_port").write_text(str(self.client_address[1]))
            self.send_header("Content-Length", str(8192 * 420))
            self.send_header("X-Test-Peer", "numbered-v1")
            self.send_header("Connection", "close")
            self.end_headers()
            for seq in range(420):
                try:
                    self.wfile.write(struct.pack(">I", seq) + b"Z" * 8188)
                    self.wfile.flush()
                except (BrokenPipeError, ConnectionResetError, TimeoutError):
                    break
                frame_clock.sleep(0.20)
            return
        if self.path == "/qa-stream-segment":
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
