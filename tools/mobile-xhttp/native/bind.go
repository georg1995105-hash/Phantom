package libv2ray

import "github.com/xtls/xray-core/proxy/tun"

// No endpoint, credentials, netId or user data crosses the binding.
func (x *CoreController) PhysicalXHTTPHandover() {
 x.coreMutex.Lock(); defer x.coreMutex.Unlock()
 if x.IsRunning && x.coreInstance!=nil {tun.NotifyPhysicalXHTTPHandover()}
}
