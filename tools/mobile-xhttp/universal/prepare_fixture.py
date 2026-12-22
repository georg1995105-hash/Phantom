#!/usr/bin/env python3
"""Strengthen the same ordinary UID fixture; never change product source."""
import subprocess as sp
from pathlib import Path
assert sp.check_output(['git','-C','fixture','rev-parse','HEAD'],text=True).strip()=='05dc60d5cde74f7945cfd9a4b6c10fc7f0e10cff'
p=Path('fixture/scripts/qa_android_uid/Probe.java');s=p.read_text()
def repl(s,a,b):assert s.count(a)==1,a;return s.replace(a,b)
s=repl(s,'final AtomicBoolean stop=', 'final AtomicIntegerArray freshBins=new AtomicIntegerArray(8); final AtomicBoolean stop=')
s=repl(s,'if(go>=0&&k>atGate){post++;if(firstAfter<0)firstAfter=n-go;}', 'if(go>=0&&k>atGate){post++;long dt=n-go;if(dt>=0&&dt<8000)freshBins.incrementAndGet((int)(dt/1000));if(firstAfter<0)firstAfter=dt;}')
s=repl(s,'for(int i=0;i<80&&post<5;i++)Thread.sleep(100);','while(SystemClock.elapsedRealtime()-go<8200)Thread.sleep(50);')
s=repl(s,'+" first_after_gate_ms="+firstAfter);','+" first_after_gate_ms="+firstAfter+" bins8="+freshBins.toString());')
p.write_text(s)
p=Path('fixture/scripts/app_ab_probe.py');s=Path('tools/mobile-xhttp/app_ab_probe.py').read_text();s=repl(s,"assert improved['fresh'].startswith", """bins=re.search(r'bins8=\\[([0-9, ]+)\\]',improved['udp']);assert bins,'No same-socket interval measurement'
 values=list(map(int,bins[1].split(',')));assert len(values)==8 and min(values[2:])>=8,'Inadequate durable UDP on the same socket across seconds 2-8'
 assert improved['fresh'].startswith""")
p.write_text(s);compile(s,str(p),'exec')
