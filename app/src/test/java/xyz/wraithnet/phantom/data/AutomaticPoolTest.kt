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
}
