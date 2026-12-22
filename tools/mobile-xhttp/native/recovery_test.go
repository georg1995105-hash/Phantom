package tun

import (
 "context"
 "sync"
 "sync/atomic"
 "testing"
 "time"

 "github.com/xtls/xray-core/common/buf"
 "github.com/xtls/xray-core/common/net"
 "github.com/xtls/xray-core/common/session"
)

func TestPhantomPhysicalOnlyAndScope(t *testing.T){
 start:=time.Now(); ep:=&physicalEpoch{start}
 var c udpConn
 session.MarkMobileXHTTPUDP(context.Background()) // direct, H3, TCP aren't opted in
 c.afterRx()
 for i:=0;i<30;i++{if c.mobile.claim(ep,start.Add(time.Duration(i)*100*time.Millisecond)){t.Fatal("unmarked flow")}}
 ctx:=session.ContextWithMobileXHTTPUDP(context.Background(),&c);session.MarkMobileXHTTPUDP(ctx)
 first:=start.Add(-time.Second);c.mobile.firstReply.Store(&first)
 for i:=0;i<10;i++{if c.mobile.claim(ep,start.Add(time.Duration(i)*50*time.Millisecond)){t.Fatal("early")}}
 if !c.mobile.claim(ep,start.Add(1500*time.Millisecond)){t.Fatal("formerly responsive old flow not eligible")}
 c.mobile.born=ep
 if c.mobile.claim(ep,start.Add(3*time.Second)){t.Fatal("new flow claimed")}
 c.mobile.born=nil
 if c.mobile.claim(ep,start.Add(watchWindow+time.Second)){t.Fatal("late claim")}
 var oneway udpConn;oneway.MarkPhysicalXHTTPUDP()
 for i:=0;i<40;i++{if oneway.mobile.claim(ep,start.Add(time.Duration(i)*70*time.Millisecond)){t.Fatal("one way flow reset")}}
}
func TestPhantomPhysicalHealthyRxNeverRotates(t *testing.T){
 start:=time.Now();first:=start.Add(-time.Second);ep:=&physicalEpoch{start};var c udpConn;c.MarkPhysicalXHTTPUDP();c.mobile.firstReply.Store(&first);c.afterRx()
 for i:=0;i<120;i++{if i%3==0{c.afterRx()};if c.mobile.claim(ep,start.Add(time.Duration(i)*40*time.Millisecond)){t.Fatal("healthy flow reclaimed")}}
}
func TestPhantomPhysicalSameSourceNoReplay(t *testing.T){
 currentPhysicalEpoch.Store(nil);t.Cleanup(func(){currentPhysicalEpoch.Store(nil)})
 src:=net.UDPDestination(net.IPAddress([]byte{10,111,0,2}),19835);dst:=net.UDPDestination(net.IPAddress([]byte{198,18,0,1}),34306)
 var mu sync.Mutex;seen:=map[byte]int{};var count atomic.Int32;var old atomic.Pointer[udpConn];ack:=make(chan byte,100);quit:=make(chan bool);defer close(quit)
 u:=newUdpConnectionHandler(func(conn net.Conn, dest net.Destination){
  c:=conn.(*udpConn);gen:=count.Add(1);c.MarkPhysicalXHTTPUDP();if gen==1{old.Store(c)}
  for{b,ok:=c.queue.pop();if !ok{c.Close();return};v:=b.Bytes()[0];b.Release();mu.Lock();seen[v]++;mu.Unlock()
   if gen>1 || v==1 {if _,err:=c.Write([]byte{v});err!=nil{return}}
   select{case <-quit:return;default:}
  }
 },func(b []byte,_,_ net.Destination)error{ack<-b[0];return nil})
 emit:=func(v byte){b:=buf.New();_,_=b.Write([]byte{v});u.HandlePacket(src,dst,b)}
 emit(1);select{case v:=<-ack:if v!=1 {t.Fatal(v)};case <-time.After(time.Second):t.Fatal("precondition")}
 NotifyPhysicalXHTTPHandover();ep:=currentPhysicalEpoch.Load()
 for i:=2;i<=30;i++{emit(byte(i));time.Sleep(70*time.Millisecond)}
 select{case v:=<-ack:if v<3 {t.Fatal("replayed datagram")};case <-time.After(time.Second):t.Fatal("same source not recovered")}
 if count.Load()!=2{t.Fatalf("dispatch count %d",count.Load())}
 oc:=old.Load();u.RLock();newc:=u.udpConns[src];u.RUnlock()
 if newc==nil || newc==oc || newc.mobile.born!=ep{t.Fatal("wrong replacement")}
 oc.Close(); if _,err:=oc.Write([]byte{200});err==nil{t.Fatal("late old response injected")}
 u.RLock();survived:=u.udpConns[src]==newc;u.RUnlock();if !survived{t.Fatal("old callback deleted replacement")}
 newc.Close();mu.Lock();defer mu.Unlock();for k,n:=range seen{if n!=1{t.Fatalf("replayed %d n=%d",k,n)}}
}
func TestPhantomPhysicalLateAckAndEpochRace(t *testing.T){
 currentPhysicalEpoch.Store(nil);t.Cleanup(func(){currentPhysicalEpoch.Store(nil)})
 src:=net.UDPDestination(net.IPAddress([]byte{10,0,0,1}),3478)
 u:=newUdpConnectionHandler(nil,nil);ep:=&physicalEpoch{time.Now().Add(-2*time.Second)};currentPhysicalEpoch.Store(ep)
 c:=&udpConn{src:src,handler:u,queue:newPacketQueue(8)};u.udpConns[src]=c
 c.mobile.watching=ep;c.mobile.lastReplyCount=2;c.mobile.replies.Store(3)
 if u.retireStale(src,c,ep){t.Fatal("lost late incoming reply")}
 c.mobile.lastReplyCount=3;NotifyPhysicalXHTTPHandover();if u.retireStale(src,c,ep){t.Fatal("superseded generation")}
 u.connectionFinished(c)
}

// A source port can be full-cone and address multiple outcomes, including the
// user's split routes. Never reclassify that mapping using whichever packet
// happened to trigger recovery; the existing native route remains authoritative.
func TestPhantomPhysicalMixedDestinationRetainsOriginalRoute(t *testing.T){
 currentPhysicalEpoch.Store(nil);t.Cleanup(func(){currentPhysicalEpoch.Store(nil)})
 src:=net.UDPDestination(net.IPAddress([]byte{10,0,0,9}),3348)
 dst:=net.UDPDestination(net.IPAddress([]byte{198,18,0,1}),9000)
 other:=net.UDPDestination(net.IPAddress([]byte{192,0,2,1}),10000)
 u:=newUdpConnectionHandler(nil,nil);ep:=&physicalEpoch{time.Now().Add(-3*time.Second)};currentPhysicalEpoch.Store(ep)
 c:=&udpConn{src:src,dst:dst,handler:u,queue:newPacketQueue(8)};u.udpConns[src]=c
 c.MarkPhysicalXHTTPUDP();first:=ep.when.Add(-time.Second);c.mobile.firstReply.Store(&first);c.mobile.replies.Store(2)
 c.mobile.watching=ep;c.mobile.first=ep.when;c.mobile.lastReplyCount=2;c.mobile.sends=20
 d:=buf.New();_,_=d.Write([]byte{7});u.HandlePacket(src,other,d)
 if !c.mobile.multi.Load() || c.mobile.claim(ep,time.Now()) || u.retireStale(src,c,ep) || u.udpConns[src]!=c{t.Fatal("mixed destinations must keep original routing")}
 c.queue.abortMobileQueue();u.connectionFinished(c)
}
