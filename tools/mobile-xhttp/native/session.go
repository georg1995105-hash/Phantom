package session

import "context"

// Narrow annotation: only the local TUN flow which actually dialled TCP XHTTP
// is eligible. A different flow, native H3, and direct routing never opt in.
type mobileXHTTPUDPKey struct{}
type MobileXHTTPUDPMarker interface{ MarkPhysicalXHTTPUDP() }
func ContextWithMobileXHTTPUDP(c context.Context, flow MobileXHTTPUDPMarker) context.Context {
 return context.WithValue(c, mobileXHTTPUDPKey{}, flow)
}
func MarkMobileXHTTPUDP(c context.Context) {
 if f,ok:=c.Value(mobileXHTTPUDPKey{}).(MobileXHTTPUDPMarker);ok { f.MarkPhysicalXHTTPUDP() }
}
