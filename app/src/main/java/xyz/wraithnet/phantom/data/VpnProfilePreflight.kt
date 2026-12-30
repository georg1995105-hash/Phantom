package xyz.wraithnet.phantom.data

import org.json.JSONObject

/**
 * Rejects unsupported/malformed replacement profiles before stopping the
 * currently working native cores. This check is pure JVM/JSON: no network,
 * VPN interface, Android service, or Go runtime is touched.
 */
internal object VpnProfilePreflight {
    data class Prepared(
        val scheme: String,
        val usesSingBox: Boolean,
        // Reuse the fully validated adapter; do not parse/apply DNS and
        // fragmentation a second time after the healthy tunnel is stopped.
        val xrayConfig: String?,
        val systemDns: List<String>,
        val autoTags: Set<String> = emptySet(),
    )

    private const val VALIDATION_PORT = 10800

    // Validate before replacing the saved working copy. A provider can legitimately
    // reorder thousands of entries, so compare raw payloads rather than IDs or labels.
    fun validateSubscription(servers: List<ServerProfile>, previous: Subscription? = null) {
        require(servers.isNotEmpty()) { "В подписке нет серверов" }
        val checked = previous?.servers?.mapTo(HashSet()) { it.raw } ?: hashSetOf()
        for (profile in servers) {
            if (!checked.add(profile.raw)) continue
            try {
                when (profile.scheme) {
                    "xray", "json" -> {
                        validateEndpoints(JSONObject(profile.raw))
                        prepare(profile.raw, VpnDnsSettings(), FragmentationOptions())
                    }
                    // These links have already gone through their protocol-specific
                    // adapters in SubscriptionParser. Avoid constructing a TUN per link.
                    "ss", "vmess", "tuic", "anytls" -> Unit
                    else -> XrayConfigBuilder.shareOutbound(profile)
                }
            } catch (error: Exception) {
                if (error is java.util.concurrent.CancellationException) throw error
                // Some JSON/URI exceptions contain the entire provider payload.
                throw IllegalArgumentException("Профиль сервера несовместим с Phantom. Проверьте конфигурацию провайдера.")
            }
        }
    }

    private val protocols = setOf(
        "block", "blackhole", "loopback", "direct", "freedom", "http", "shadowsocks", "socks",
        "vless", "vmess", "trojan", "hysteria", "masque", "dns", "wireguard",
    )

    // Check endpoint shapes accepted by the pinned Xray, including compact settings.
    // The remaining protocols have different endpoint semantics, e.g. loopback and DNS.
    private fun JSONObject.integer(key: String) = (opt(key) as? Number)?.toString()?.toIntOrNull()
    private fun validateEndpoints(root: JSONObject) {
        val outbounds = root.optJSONArray("outbounds")
        for (i in 0 until (outbounds?.length() ?: 1)) {
            val item = outbounds?.getJSONObject(i) ?: root
            val protocol = item.getString("protocol").lowercase()
            require(protocol in protocols)
            if (protocol !in setOf("vless", "vmess", "hysteria", "trojan", "shadowsocks")) continue
            val settings = item.getJSONObject("settings")
            val vnext = protocol == "vless" || protocol == "vmess"
            val compact = !settings.isNull("address")
            if (protocol == "hysteria") require(compact && settings.integer("version") == 2)
            val peer = if (compact) settings else {
                val peers = settings.getJSONArray(if (vnext) "vnext" else "servers")
                require(peers.length() == 1)
                peers.getJSONObject(0)
            }
            require(!(peer.opt("address") as? String).isNullOrBlank() && peer.integer("port") in 1..65535)
            if (vnext) {
                val user = if (compact) peer else peer.getJSONArray("users").let {
                    require(it.length() == 1)
                    it.getJSONObject(0)
                }
                require(!(user.opt("id") as? String).isNullOrBlank())
            }
            if (protocol == "trojan" || protocol == "shadowsocks") {
                require(!(peer.opt("password") as? String).isNullOrEmpty())
                if (protocol == "trojan") require(peer.isNull("flow") || peer.opt("flow") == "")
                else require(ShareLinkCodec.supportsShadowsocksMethod(peer.getString("method")))
            }
        }
    }

    fun prepare(
        raw: String,
        dns: VpnDnsSettings,
        fragmentation: FragmentationOptions,
        smoothAuto: Boolean = false,
        autoRates: Map<String, Long> = emptyMap(),
    ): Prepared {
        val value = raw.trim()
        require(value.isNotEmpty()) { "Профиль сервера пуст" }
        check(dns.validate() == null) { dns.validate() ?: "Неверные DNS" }
        val scheme = if (value.startsWith("{")) "xray"
            else value.substringBefore(':').lowercase()
        val profile = ServerProfile("preflight", "preflight", scheme, raw = raw)
        val usesSingBox = SingBoxBridgeConfig.requiresSingBox(profile)
        var autoTags = emptySet<String>()
        val base = if (usesSingBox) {
            // Check credentials, UDP/TLS options and scheme without starting
            // a native worker or resolving a remote server address.
            SingBoxBridgeConfig.fromShareLink(raw, VALIDATION_PORT, bridgePassword = "preflight-only")
            XrayConfigBuilder.buildEncryptedBridge(VALIDATION_PORT, "preflight-only")
        } else if (smoothAuto && scheme == "xray") {
            XrayConfigBuilder.buildJson(value, smoothAuto = true, autoRates = autoRates) { autoTags = it }
        } else {
            XrayConfigBuilder.build(profile)
        }
        val adapted = dns.applyToXray(fragmentation.apply(base))
        val providerDns = if (scheme == "xray" && dns.mode == VpnDnsSettings.Mode.DEFAULT)
            XrayConfigBuilder.withProviderTunDns(adapted) else null
        val withDns = providerDns ?: adapted
        // Catch malformed inbound/routing adapters before TUN teardown as well.
        XrayConfigBuilder.withProxyEgressCheck(
            XrayConfigBuilder.withConnectivityCheck(withDns, 18123, "preflight"), 18124, "preflight")
        return Prepared(scheme, usesSingBox, if (usesSingBox) null else withDns,
            if (providerDns == null) dns.addresses() else listOf(XrayConfigBuilder.TUN_RESOLVER), autoTags)
    }
}
