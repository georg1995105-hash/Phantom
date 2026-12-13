package xyz.wraithnet.phantom.data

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
