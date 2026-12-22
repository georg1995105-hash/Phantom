// Standalone QA overlay ONLY for XTLS/Xray-core 676eaf66f8f0, transport/internet/hysteria.
// Exercises real InterConn/udpSessionManager and the pinned QUIC API, not Phantom/Android/WhatsApp.
package hysteria

import (
 "bytes"
 "context"
 "crypto/tls"
 "crypto/x509"
 "encoding/binary"
 "fmt"
 "io"
 "net"
 "net/http"
 "net/http/httptest"
 "testing"
 "time"

 quic "github.com/apernet/quic-go"
)

type phQAPeer struct {
 ctx context.Context
 listener *quic.Listener
 tls *tls.Config
 config *quic.Config
}
func phQATransport(t *testing.T) *quic.Transport {
 t.Helper()
 pc, err := net.ListenPacket("udp4", "127.0.0.1:0")
 if err != nil { t.Fatal(err) }
 tr := &quic.Transport{Conn:pc}
 t.Cleanup(func(){ _ = tr.Close(); _ = pc.Close() })
 return tr
}
func phQAFixture(t *testing.T) *phQAPeer {
 t.Helper()
 ctx,cancel:=context.WithTimeout(context.Background(),12*time.Second);t.Cleanup(cancel)
 // httptest's disposable certificate is trusted only by this private root pool; no InsecureSkipVerify.
 fixture:=httptest.NewTLSServer(http.NotFoundHandler())
 cert:=fixture.Certificate(); srv:=fixture.TLS.Clone(); fixture.Close()
 if err:=cert.VerifyHostname("127.0.0.1");err!=nil {t.Fatal(err)}
 roots:=x509.NewCertPool(); roots.AddCert(cert)
 srv.MinVersion=tls.VersionTLS13;srv.NextProtos=[]string{"phantom-loopback-qa"}
 cli:=&tls.Config{RootCAs:roots,ServerName:"127.0.0.1",MinVersion:tls.VersionTLS13,NextProtos:srv.NextProtos}
 // Match the exact pinned Xray HY path flags; do not change the peer to make a probe pass.
 cfg:=&quic.Config{EnableDatagrams:true,DisablePathManager:true}
 ln,err:=phQATransport(t).Listen(srv,cfg);if err!=nil{t.Fatal(err)}
 t.Cleanup(func(){_ = ln.Close()})
 return &phQAPeer{ctx:ctx,listener:ln,tls:cli,config:cfg}
}
type phQAPair struct {client,server *quic.Conn; tr *quic.Transport; mgr *udpSessionManager; udp *InterConn}
func(f *phQAPeer) pair(t *testing.T) phQAPair {
 t.Helper();tr:=phQATransport(t)
 ch:=make(chan *quic.Conn,1);go func(){ c,_:=f.listener.Accept(f.ctx);ch<-c }()
 cc,err:=tr.Dial(f.ctx,f.listener.Addr(),f.tls,f.config);if err!=nil{t.Fatal(err)}
 t.Cleanup(func(){_ = cc.CloseWithError(0,"qa complete")})
 var sc *quic.Conn
 select{case sc=<-ch:case <-f.ctx.Done():t.Fatal(f.ctx.Err())};if sc==nil{t.Fatal("failed to accept disposable peer")}
 t.Cleanup(func(){_ = sc.CloseWithError(0,"qa complete")})
 // Echo bytes only at the already-authenticated local QUIC peer. No Hysteria proxy authentication is simulated.
 go func(){for {d,e:=sc.ReceiveDatagram(f.ctx);if e!=nil{return};if e=sc.SendDatagram(d);e!=nil{return}}}()
 go func(){for {s,e:=sc.AcceptStream(f.ctx);if e!=nil{return};go func(){_,_=io.Copy(s,s)}()}}()
 m:=&udpSessionManager{conn:cc,m:map[uint32]*InterConn{}}
 go m.run()
 u,e:=m.udp();if e!=nil{t.Fatal(e)}
 return phQAPair{client:cc,server:sc,tr:tr,mgr:m,udp:u}
}
// A response counts only if it matches payload generated *after* the relevant barrier.
// Compare a stable per-open handle, not the UDP number or a wire Connection ID alone.
func phQAUDP(t *testing.T,u *InterConn,phase string) {
 t.Helper(); want:=append([]byte{0,0,0,0},[]byte(phase)...)
 if _,err:=u.Write(want);err!=nil {t.Fatal(err)}
 type result struct {n int;e error;b []byte};done:=make(chan result,1)
 go func(){b:=make([]byte,128);n,e:=u.Read(b);done<-result{n,e,b}}()
 select {case r:=<-done: if r.e!=nil || !bytes.Equal(r.b[:r.n],want) {t.Fatalf("wrong fresh UDP echo: %d bytes, %v",r.n,r.e)}
 case <-time.After(2*time.Second):t.Fatal("existing native UDP association did not return fresh payload")}
}
func phQAStream(t *testing.T,s *quic.Stream,phase string) {
 t.Helper();if err:=s.SetDeadline(time.Now().Add(2*time.Second));err!=nil{t.Fatal(err)}
 msg:=[]byte("existing-stream/"+phase);if _,err:=s.Write(msg);err!=nil{t.Fatal(err)}
 out:=make([]byte,len(msg));if _,err:=io.ReadFull(s,out);err!=nil||!bytes.Equal(msg,out){t.Fatalf("original QUIC stream failed: %v",err)}
}
func TestPhantomQAExistingAssociationOnValidatedPath(t *testing.T){
 f:=phQAFixture(t);p:=f.pair(t);s,err:=p.client.OpenStream();if err!=nil{t.Fatal(err)}
 phQAStream(t,s,"before");phQAUDP(t,p.udp,"before")
 original:=p.server.RemoteAddr().String()
 candidate:=phQATransport(t);nextAddr:=candidate.Conn.LocalAddr().String()
 if original==nextAddr{t.Fatal("two independent local UDP sockets required")}
 path,err:=p.client.AddPath(candidate);if err!=nil{t.Fatalf("native path creation rejected; no peer change or fallback: %v",err)}
 ctx,cancel:=context.WithTimeout(f.ctx,3*time.Second);defer cancel()
 if err=path.Probe(ctx);err!=nil{t.Fatalf("native peer/path did not validate; hold, no Switch: %v",err)}
 if err=path.Switch();err!=nil{t.Fatalf("native Switch failed: %v",err)}
 phQAStream(t,s,"after");phQAUDP(t,p.udp,"after")
 if got:=p.server.RemoteAddr().String();got!=nextAddr{t.Fatalf("fresh data alone is insufficient: same server Conn saw %q, wanted new physical tuple %q",got,nextAddr)}
 t.Log("same client+server QUIC Conn, same pre-opened stream, same native InterConn, new loopback source; no replacement dial")
}
func TestPhantomQADeadAssociationIsNotAReplacement(t *testing.T){
 f:=phQAFixture(t);old:=f.pair(t);phQAUDP(t,old.udp,"original")
 if err:=old.client.CloseWithError(0,"negative case: disposable peer");err!=nil{t.Fatal(err)}
 done:=false
 for until:=time.Now().Add(time.Second);time.Now().Before(until);{
  old.mgr.RLock();done=old.mgr.closed;old.mgr.RUnlock();if done{break};time.Sleep(time.Millisecond)
 }
 if !done{t.Fatal("old manager did not terminate")}
 fresh:=f.pair(t);if old.client==fresh.client||old.mgr==fresh.mgr||old.udp==fresh.udp{t.Fatal("independent connection lifetimes required")}
 if old.udp.id!=fresh.udp.id{t.Fatalf("fixture expects new manager to reuse its initial numeric id; %d != %d",old.udp.id,fresh.udp.id)}
 b:=make([]byte,16);binary.BigEndian.PutUint32(b,old.udp.id)
 if _,err:=old.udp.Write(b);err==nil{t.Fatal("old handle unexpectedly remained writable")}
 phQAUDP(t,fresh.udp,fmt.Sprintf("fresh-manager/%d",fresh.udp.id))
 t.Log("new manager reuses numeric session id, but old association is closed; no old data replay")
}
