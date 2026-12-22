package tun

import (
 "context"
 "io"
 "sync"
 "sync/atomic"
 "time"

 "github.com/xtls/xray-core/common/net"
 "github.com/xtls/xray-core/common/buf"
)

// The Android wrapper is the only publisher, once the old physical Network is
// actually gone. A process hosts one active core. Ordinary DNS updates aren't
// epochs; neither a poor ping nor a change of SSID text is sufficient.
type physicalEpoch struct { when time.Time }
var currentPhysicalEpoch atomic.Pointer[physicalEpoch]
var physicalEpochGate sync.RWMutex // only on publication and rare replacement, never on packet fast path
func NotifyPhysicalXHTTPHandover() { physicalEpochGate.Lock();currentPhysicalEpoch.Store(&physicalEpoch{time.Now()});physicalEpochGate.Unlock() }

const replyGrace = 1300 * time.Millisecond
const watchWindow = 20 * time.Second
const outstandingFloor = 8

type mobileFlow struct {
 born *physicalEpoch
 passed atomic.Pointer[physicalEpoch]
 firstReply atomic.Pointer[time.Time]
 multi atomic.Bool
 eligible atomic.Bool
 replies atomic.Uint64
 retired atomic.Bool
 mu sync.Mutex
 watching *physicalEpoch
 baseReplyCount,lastReplyCount uint64
 first time.Time
 sends int
 cancel context.CancelFunc
}
func (c *udpConn) MarkPhysicalXHTTPUDP(){c.mobile.eligible.Store(true)}
func (c *udpConn) setMobileCancel(f context.CancelFunc){
 c.mobile.mu.Lock(); bad:=c.mobile.retired.Load(); if !bad { c.mobile.cancel=f }; c.mobile.mu.Unlock(); if bad {f()}
}
func (c *udpConn) afterRx(){ if c.mobile.firstReply.Load()==nil {t:=time.Now();c.mobile.firstReply.CompareAndSwap(nil,&t)}; c.mobile.replies.Add(1) }

// Called while holding the handler's read lock; mutex is used only for a
// previously proven bidirectional flow during the bounded transition window.
func (m *mobileFlow) claim(ep *physicalEpoch, now time.Time) bool {
 if ep==nil || ep==m.born || ep==m.passed.Load() || m.multi.Load() || !m.eligible.Load() || m.retired.Load(){return false}
 n:=m.replies.Load()
 first:=m.firstReply.Load();if n==0 || first==nil || !first.Before(ep.when) {return false}; if now.Sub(ep.when)>watchWindow {m.passed.Store(ep);return false}
 m.mu.Lock();defer m.mu.Unlock()
 if m.watching!=ep {m.baseReplyCount=n}
 if m.watching==ep && n!=m.lastReplyCount && n-m.baseReplyCount>=3 && now.Sub(ep.when)>=replyGrace {m.passed.Store(ep);return false}
 if m.watching!=ep || m.lastReplyCount!=n {
  m.watching=ep;m.first=now;m.lastReplyCount=n;m.sends=1;return false
 }
 m.sends++
 return m.sends>=outstandingFloor && now.Sub(m.first)>=replyGrace
}

// Recheck under the write lock. Late old callbacks cannot touch a successor.
// Only unconsumed OLD packets are freed; no payload is retransmitted.
// A NEW triggering packet is atomically accepted exactly once on success.
func (u *udpConnectionHandler) retireStale(src net.Destination, c *udpConn, ep *physicalEpoch, first *buf.Buffer) bool {
 if first==nil || first.UDP==nil || *first.UDP!=c.dst {return false}
 physicalEpochGate.RLock();defer physicalEpochGate.RUnlock()
 u.Lock()
 if u.udpConns[src]!=c || currentPhysicalEpoch.Load()!=ep || c.mobile.multi.Load() || c.mobile.retired.Load(){u.Unlock();return false}
 c.mobile.mu.Lock()
 if c.mobile.watching!=ep || c.mobile.multi.Load() || c.mobile.passed.Load()==ep || c.mobile.sends<outstandingFloor || time.Since(c.mobile.first)<replyGrace || c.mobile.replies.Load()!=c.mobile.lastReplyCount || time.Since(ep.when)>watchWindow{
  c.mobile.mu.Unlock();u.Unlock();return false
 }
 c.mobile.retired.Store(true);cancel:=c.mobile.cancel;c.mobile.cancel=nil
 c.mobile.mu.Unlock()
 // Atomically seed the successor from the ORIGINAL route with this NEW datagram.
 // No other destination on this full-cone source port can win reclassification
 // between deletion and a second lookup. Old data is never replayed.
 next:=&udpConn{mobile:mobileFlow{born:ep},handler:u,src:src,dst:c.dst,queue:newPacketQueue(udpQueueLimit)}
 next.queue.push(first)  // empty, not closed and capacity >= 1
 u.udpConns[src]=next
 c.queue.abortMobileQueue();u.Unlock()
 if cancel!=nil{cancel()};go u.handleConnection(next,next.dst);return true
}

func (q *packetQueue) abortMobileQueue(){
 q.mu.Lock();defer q.mu.Unlock()
 for _,b:=range q.items{b.Release()}
 q.items=nil
 if !q.closed{q.closed=true;close(q.notify)}
}
func (c *udpConn) mobileWrite(data []byte, src, dst net.Destination) error {
 // Serialize the validity check + local TUN injection with replacement. Never
 // inject a late reply from an old association into a new source-port owner.
 u:=c.handler
 if !c.mobile.eligible.Load(){if src!=c.dst{c.mobile.multi.Store(true)};return u.writePacket(data,src,dst)}
 c.mobile.mu.Lock();defer c.mobile.mu.Unlock()
 if c.mobile.retired.Load(){return io.ErrClosedPipe}
 if src!=c.dst {c.mobile.multi.Store(true)}
 err:=u.writePacket(data,src,dst)
 if err==nil{c.afterRx()};return err
}
