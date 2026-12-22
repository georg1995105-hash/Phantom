#!/usr/bin/env python3
"""Overlay to two EXACT upstream checkouts, for an isolated build only."""
import os,subprocess,sys
from pathlib import Path
src=Path(__file__).resolve().parent
x=Path(sys.argv[1]).resolve(); l=Path(sys.argv[2]).resolve() if len(sys.argv)>2 else None
def check(root,sha):
 assert subprocess.check_output(['git','-C',str(root),'rev-parse','HEAD'],text=True).strip()==sha
 assert not subprocess.check_output(['git','-C',str(root),'status','--porcelain'])
check(x,'676eaf66f8f05d4d558ee7a74b4736623d3feeb9')
if l:check(l,'b5a377087e74eaa34e86718710b04c50f4b767f5')
def add(dst,name):
 assert not dst.exists();dst.write_text((src/name).read_text())
def rep(f,old,new):
 p=x/f;s=p.read_text();assert s.count(old)==1,(f,old[:46],s.count(old));p.write_text(s.replace(old,new))
add(x/'common/session/mobile_xhttp_udp.go','session.go')
add(x/'proxy/tun/mobile_xhttp_udp.go','recovery.go')
add(x/'proxy/tun/mobile_xhttp_udp_test.go','recovery_test.go')
if l:add(l/'libv2ray_mobility.go','bind.go')
p='proxy/tun/udp_fullcone.go'
rep(p,'type udpConn struct {','type udpConn struct {\n mobile mobileFlow')
rep(p,'conn = &udpConn{handler: u,','conn = &udpConn{mobile: mobileFlow{born:currentPhysicalEpoch.Load()}, handler: u,')
rep(p,'conn, found := u.udpConns[src]\n\tif found {','''conn, found := u.udpConns[src]
 if found {
  if dst!=conn.dst {conn.mobile.multi.Store(true)}
  ep:=currentPhysicalEpoch.Load()
  if ep!=nil && ep!=conn.mobile.born && ep!=conn.mobile.passed.Load() && conn.mobile.eligible.Load() && conn.mobile.claim(ep,time.Now()){
   u.RUnlock()
   if u.retireStale(src,conn,ep,data) { return }
   u.RLock();conn,found=u.udpConns[src]
  }
 }
 if found {''')
rep(p,'conn, found = u.udpConns[src]\n\tif !found {','conn, found = u.udpConns[src]\n if found && dst!=conn.dst {conn.mobile.multi.Store(true)}\n if !found {')
rep(p,'c.handler.writePacket(b.Bytes(), dst, c.src)','c.mobileWrite(b.Bytes(),dst,c.src)')
rep(p,'c.handler.writePacket(p, c.dst, c.src)','c.mobileWrite(p,c.dst,c.src)')
rep(p,'if u.udpConns[conn.src] == conn {\n\t\tdelete(u.udpConns, conn.src)','''conn.mobile.mu.Lock()
 conn.mobile.retired.Store(true);conn.mobile.cancel=nil
 conn.mobile.mu.Unlock()
 if u.udpConns[conn.src] == conn {
  delete(u.udpConns, conn.src)''')
p='proxy/tun/handler.go'
rep(p,'ctx, cancel := context.WithCancel(t.ctx)\n\tdefer cancel()','''ctx,cancel:=context.WithCancel(t.ctx)
 defer cancel()
 if udp,ok:=conn.(*udpConn);ok { udp.setMobileCancel(cancel);ctx=session.ContextWithMobileXHTTPUDP(ctx,udp) }''')
p='transport/internet/splithttp/dialer.go'
rep(p,'"github.com/xtls/xray-core/common/signal/done"','"github.com/xtls/xray-core/common/signal/done"\n "github.com/xtls/xray-core/common/session"')
rep(p,'transportConfiguration := streamSettings.ProtocolSettings.(*Config)\n\tvar requestURL url.URL','''transportConfiguration := streamSettings.ProtocolSettings.(*Config)
 // A dual-downlink or browser profile may use a different underlying path.
 // Keep it unchanged unless it has its own separately verified recovery.
 if httpVersion!="3" && transportConfiguration.DownloadSettings==nil && (!browser_dialer.HasBrowserDialer()||realityConfig!=nil) {session.MarkMobileXHTTPUDP(ctx)}
 var requestURL url.URL''')
