package xyz.wraithnet.phantom.data

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AutomaticPoolTest {
    private val pool = """{"remarks":"Автовыбор",
        "outbounds":[${(1..4).joinToString(",") { """{"tag":"x$it","protocol":"vless","streamSettings":{"network":"xhttp"}}""" }},
            {"tag":"block","protocol":"blackhole"}],
        "routing":{"balancers":[{"selector":["x"],"fallbackTag":"block",
            "strategy":{"type":"leastLoad","settings":{"expected":1}}}]},
        "burstObservatory":{"subjectSelector":["x"],"pingConfig":{
            "interval":"10s","timeout":"3s","sampling":1,"httpMethod":"HEAD"}}}"""

    @Test fun automaticPoolMeasuresJitterWithoutChangingRoutes() {
        val original = JSONObject(XrayConfigBuilder.buildJson(pool))
        assertEquals(1, original.getJSONObject("burstObservatory").getJSONObject("pingConfig").getInt("sampling"))
        val config = JSONObject(XrayConfigBuilder.buildJson(pool, smoothAuto = true))
        assertEquals(3, config.getJSONObject("burstObservatory").getJSONObject("pingConfig").getInt("sampling"))
        val balancer = config.getJSONObject("routing").getJSONArray("balancers").getJSONObject(0)
        assertEquals(0.34, balancer.getJSONObject("strategy").getJSONObject("settings").getDouble("tolerance"), 0.001)
        assertEquals("block", balancer.getString("fallbackTag"))
        assertEquals(JSONObject(pool).getJSONArray("outbounds").toString(), config.getJSONArray("outbounds").toString())
    }

    @Test fun keepsManualMixedAndCustomPolicies() {
        for (raw in listOf(pool.replace("Автовыбор", "Страна"), pool.replaceFirst("xhttp", "tcp"),
            pool.replace("leastLoad", "leastPing"), pool.replace("blackhole", "loopback"),
            pool.replace("10s", "30s"), pool.replace("subjectSelector", "other"))) {
            val root = JSONObject(raw)
            val before = root.toString()
            XrayConfigBuilder.tuneAutomaticPool(root)
            assertEquals(before, root.toString())
        }
    }

    private val exactPool = pool.replace("""["x"]""", """["x1","x2","x3","x4"]""")

    @Test fun variableReserveIsFirstPartyOnlyAndCannotDropRoutingConditions() {
        val template = JSONObject(exactPool)
        val routing = template.getJSONObject("routing")
        routing.getJSONArray("balancers").getJSONObject(0).put("tag", "auto")
        routing.put("rules", org.json.JSONArray("""[{"type":"field","network":"tcp,udp","balancerTag":"auto"}]"""))
        template.getJSONArray("outbounds").remove(3)
        routing.getJSONArray("balancers").getJSONObject(0).getJSONArray("selector").remove(3)
        template.getJSONObject("burstObservatory").getJSONArray("subjectSelector").remove(3)
        val reserve = ServerProfile("b", "Automatic", "xray", raw = template.toString())
        fun backup(config: JSONObject, source: String = "https://sub2.wraithnet.xyz/testOnlyId016ABC"): ServerProfile? {
            val manual = ServerProfile("a", "Manual", "xray", raw = config.put("remarks", "Manual").toString())
            val sub = Subscription("owner", "Example", source, listOf(manual, reserve))
            return VpnResumeProfile.stallBackup(listOf(sub), manual.raw, sub.id, VpnResumeProfile.key(sub, manual))
        }
        assertEquals(reserve, backup(JSONObject(reserve.raw)))
        assertNull(backup(JSONObject(reserve.raw), "https://example.org/list"))
        assertNull(backup(JSONObject(reserve.raw).put("dns", JSONObject())))
        val conditional = JSONObject(reserve.raw)
        conditional.getJSONObject("routing").getJSONArray("rules").getJSONObject(0).put("port", "443")
        assertNull(backup(conditional))
        val different = JSONObject(reserve.raw)
        different.getJSONObject("routing").put("domainStrategy", "IPIfNonMatch")
        assertNull(backup(different))
    }

    @Test fun reserveRequiresTheExactCommittedOwnerAndOneDistinctAutomaticProfile() {
        val routed = exactPool.replace(""""balancers":[{""",
            """"rules":[{"type":"field","network":"tcp,udp","balancerTag":"auto"}],"balancers":[{"tag":"auto",""")
        val active = ServerProfile("a", "Manual", "xray", raw = routed.replace("Автовыбор", "Manual"))
        val auto = ServerProfile("b", "Automatic", "xray", raw = routed)
        val owner = Subscription("sub", "Example", "source", listOf(active, auto))
        fun backup(item: Subscription = owner, others: List<Subscription> = emptyList(),
                   raw: String = active.raw, key: String? = VpnResumeProfile.key(owner, active)) =
            VpnResumeProfile.stallBackup(listOf(item) + others, raw, owner.id, key)
        assertEquals(auto, backup())
        val direct = routed.replace(""""rules":[""", """"rules":[{"type":"field","network":"tcp,udp","outboundTag":"direct"},""")
        val wrongBlock = routed.replace(""""tag":"block"""",
            """"tag":"block","protocol":"freedom"},{"tag":"other"""")
            .replace(""""fallbackTag":"block"""", """"fallbackTag":"other"""")
        val duplicate = routed.replace(""""tag":"block"""",
            """"tag":"block","protocol":"freedom"},{"tag":"block"""")
        for (invalid in listOf(exactPool, direct, wrongBlock, duplicate, routed.replace("tcp,udp", "udp"),
            routed.replace(""""balancerTag":"auto"""", """"balancerTag":"foreign""""))) {
            assertNull(backup(owner.copy(servers = listOf(active, auto.copy(raw = invalid)))))
        }
        assertNull(backup(key = null))
        assertNull(backup(owner.copy(source = "changed")))
        assertNull(backup(owner.copy(servers = listOf(auto))))
        assertNull(backup(owner.copy(servers = listOf(active, auto.copy(raw = pool)))))
        assertNull(backup(owner.copy(servers = listOf(active, auto, auto.copy(id = "c")))))
        assertNull(backup(others = listOf(owner.copy(id = "other"))))
        assertNull(backup(raw = auto.raw, key = VpnResumeProfile.key(owner, auto)))
        assertNull(backup(raw = "stale"))
    }

    @Test fun onlyComparableDownloadsCanNudgeTheExistingAutoBalancer() {
        fun prepare(enabled: Boolean, rates: Map<String, Long>) =
            VpnProfilePreflight.prepare(exactPool, VpnDnsSettings(), FragmentationOptions(), enabled, rates)
        val speeds = mapOf("x1" to 500_000L, "x2" to 1_000_000L, "direct" to 3_000_000L)
        val off = prepare(false, speeds)
        assertTrue(off.autoTags.isEmpty())
        assertFalse(requireNotNull(off.xrayConfig).contains("costs"))
        val selected = prepare(true, speeds)
        assertEquals(setOf("x1", "x2", "x3", "x4"), selected.autoTags)
        val root = JSONObject(requireNotNull(selected.xrayConfig))
        val balancer = root.getJSONObject("routing").getJSONArray("balancers").getJSONObject(0)
        val settings = balancer.getJSONObject("strategy").getJSONObject("settings")
        val cost = settings.getJSONArray("costs").getJSONObject(0)
        assertTrue(cost.getBoolean("regexp"))
        assertTrue(Regex(cost.getString("match")).matches("x2"))
        assertFalse(Regex(cost.getString("match")).containsMatchIn("x2-1"))
        assertEquals(0.81, cost.getDouble("value"), 0.0001)
        assertEquals(0.34, settings.getDouble("tolerance"), 0.0001)
        assertEquals("block", balancer.getString("fallbackTag"))
        assertEquals(1, settings.getInt("expected"))
        for (weak in listOf(mapOf("x1" to 500_000L), mapOf("x1" to 500_000L, "x2" to 525_000L),
            mapOf("x1" to 500_000L, "foreign" to 2_000_000L))) {
            assertFalse(requireNotNull(prepare(true, weak).xrayConfig).contains("costs"))
        }
    }

    @Test fun doesNotUseForeignCustomOrAmbiguousPoolNames() {
        for (custom in listOf(pool, exactPool.replace("Автовыбор", "Страна"), exactPool.replace("x1", "x2"),
            exactPool.replace("x1", "x1.*"), exactPool.replace("x1", "x1,broken"),
            exactPool.replace("10s", "30s"), exactPool.replace("blackhole", "freedom"))) {
            val result = XrayConfigBuilder.buildJson(custom, true, mapOf("x2" to 3L, "x3" to 1L)) {
                fail("Should not send tags to the worker")
            }
            assertFalse(result.contains("costs"))
        }
    }

    @Test fun measuredRatesApplyOnlyOnSamePoolReconfigurationAndClearOnHandover() {
        val rates = xyz.wraithnet.phantom.service.AutomaticRates()
        fun sample(tag: String, speed: Long, time: Long) =
            rates.record(xyz.wraithnet.phantom.service.AutomaticRates.Sample(tag, speed), time)
        fun reload() = requireNotNull(VpnProfilePreflight.prepare(exactPool,
            VpnDnsSettings(), FragmentationOptions(), true, rates.estimates(15_000L)).xrayConfig)
        sample("x1", 500_000L, 0)
        repeat(3) { sample("x1", 500_000L, 1500L * (it + 1)) }
        assertFalse(reload().contains("costs"))
        repeat(3) { sample("x2", 900_000L, 1500L * (it + 4)) }
        assertTrue(reload().contains("costs"))
        rates.clear()
        assertFalse(reload().contains("costs"))
    }
}
