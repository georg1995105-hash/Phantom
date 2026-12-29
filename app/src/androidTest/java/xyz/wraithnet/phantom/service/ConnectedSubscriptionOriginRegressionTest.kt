package xyz.wraithnet.phantom.service

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.wraithnet.phantom.MainActivity
import xyz.wraithnet.phantom.data.ActiveVpnSubscriptionProxy
import xyz.wraithnet.phantom.data.PhantomHttp
import xyz.wraithnet.phantom.data.SubscriptionFetcher
import xyz.wraithnet.phantom.data.SubscriptionParser
import xyz.wraithnet.phantom.data.SubscriptionStore
import xyz.wraithnet.phantom.data.Subscription
import xyz.wraithnet.phantom.data.XrayConfigBuilder
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest

/** The normal APK TLS trust store, existing pinned public SYNTHETIC flat
 * subscription (no account/owner data), native REALITY XHTTP, two real UI
 * refresh actions and actual Worker. The hosting peer records only connection
 * domains, not private URLs or response contents. */
@RunWith(AndroidJUnit4::class)
class ConnectedSubscriptionOriginRegressionTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val phase get() = requireNotNull(InstrumentationRegistry.getArguments().getString("phase"))
    private val sourceSha = "4918afe0e7bd1bf9b587f51059eea6b872b71043"
    private val urls = listOf(
        "https://raw.githubusercontent.com/georg1995105-hash/Phantom/$sourceSha/scripts/fixtures/import-subscription.txt",
        "https://github.com/georg1995105-hash/Phantom/raw/$sourceSha/scripts/fixtures/import-subscription.txt"
    )
    private val remoteIds = listOf("qa-public-origin-one", "qa-public-origin-two")
    private val titles = listOf("QA public origin one", "QA public origin two")
    private val store get() = SubscriptionStore(context)
    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        instrumentation.uiAutomation.executeShellCommand(command)).bufferedReader().use { it.readText() }
    private fun await(ms: Long, reason: String, pred: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + ms
        while (SystemClock.elapsedRealtime() < deadline) {
            if (pred()) return
            Thread.sleep(100)
        }
        assertTrue(reason, pred())
    }
    private fun stop() {
        context.startService(Intent(context, PhantomVpnService::class.java).setAction(PhantomVpnService.ACTION_STOP))
        await(12_000, "STOP must disconnect") {
            VpnRuntimeBridge.snapshot(context).status == PhantomVpnService.STATUS_DISCONNECTED
        }
    }
    private fun txProof(label: String) {
        val payload = ByteArray(1_048_576) { (it * 31 + 19).toByte() }
        val header = "POST /VpnTransfer HTTP/1.1\r\nHost: 198.18.0.1:34301\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n".toByteArray()
        val response = ShellSocketProbe.exchange("198.18.0.1",34301,header+payload,
            timeoutSeconds=8,maxResponseBytes=2*1024*1024)
        val head=response.toString(Charsets.ISO_8859_1)
        assertTrue("Real independent-shell XHTTP TUN must work ($label)",head.startsWith("HTTP/1.0 200")||head.startsWith("HTTP/1.1 200"))
        val split=head.indexOf("\r\n\r\n");assertTrue(split>=0)
        val body=response.copyOfRange(split+4,response.size)
        val digest=MessageDigest.getInstance("SHA-256").digest(payload)
        assertEquals(1_048_576,body.size);assertTrue(body.indices.all{body[it]==digest[it%digest.size]})
        println("PH_SUB_REAL_TUN phase=$phase case=$label tx=1048576 rx=1048576")
    }
    private fun counts(): Int = Socket().use { socket ->
        socket.connect(InetSocketAddress("10.0.2.2",34301),2000)
        socket.soTimeout=2000
        socket.getOutputStream().write("GET /SubscriptionRouteCounts HTTP/1.1\r\nHost: fixture\r\nConnection: close\r\n\r\n".toByteArray())
        val response=socket.getInputStream().bufferedReader().readText()
        assertTrue(response.startsWith("HTTP/1.0 200")||response.startsWith("HTTP/1.1 200"))
        JSONObject(response.substringAfter("\r\n\r\n")).getInt("count")
    }
    private fun provider(mode:String): String {
        val peers=JSONObject(instrumentation.context.assets.open("peers.json").bufferedReader().use{it.readText()})
        val server=SubscriptionParser.parse(peers.getString("VLESS-XHTTP-REALITY")).servers.single()
        val proxy=XrayConfigBuilder.shareOutbound(server).put("tag","proxy")
        val direct=JSONObject().put("tag","direct").put("protocol","freedom")
            .put("settings",JSONObject().put("domainStrategy","UseIPv4"))
        val block=JSONObject().put("tag","block").put("protocol","blackhole")
        val out=JSONArray().put(proxy).put(direct).put(block)
        val rules=JSONArray()
        if(mode=="ip") {
            val ips=JSONArray(instrumentation.context.assets.open("subscription-public-ips.json").bufferedReader().use{it.readText()})
            rules.put(JSONObject().put("type","field").put("ip",ips).put("outboundTag","direct"))
        } else {
            rules.put(JSONObject().put("type","field")
                .put("domain",JSONArray().put("full:raw.githubusercontent.com").put("full:github.com"))
                .put("outboundTag",if(mode=="blocked")"block" else "direct"))
        }
        val routing=JSONObject().put("domainStrategy",if(mode=="ip")"IPOnDemand" else "AsIs")
        val result=JSONObject().put("remarks","QA REALITY $mode")
            .put("inbounds",JSONArray().put(JSONObject().put("tag","client").put("protocol","socks")))
            .put("outbounds",out)
        if(mode=="reserve") {
            val reserve=JSONObject(proxy.toString()).put("tag","reserve")
            val primary=proxy.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0)
            primary.put("address","127.0.0.1").put("port",34999)
            out.put(reserve).put(JSONObject().put("tag","loop-reserve").put("protocol","loopback")
                .put("settings",JSONObject().put("inboundTag","failover-reserve")))
            rules.put(JSONObject().put("type","field").put("inboundTag",JSONArray().put("failover-reserve"))
                .put("network","tcp,udp").put("balancerTag","balancer-reserve"))
            rules.put(JSONObject().put("type","field").put("network","tcp,udp").put("balancerTag","balancer-primary"))
            routing.put("balancers",JSONArray("""
                [{"tag":"balancer-primary","selector":["proxy"],"fallbackTag":"loop-reserve","strategy":{"type":"roundRobin"}},
                 {"tag":"balancer-reserve","selector":["reserve"],"fallbackTag":"block","strategy":{"type":"roundRobin"}}]
            """.trimIndent()))
            result.put("burstObservatory",JSONObject().put("subjectSelector",JSONArray().put("proxy").put("reserve"))
                .put("pingConfig",JSONObject().put("destination","http://198.18.0.1:34301/Observe")
                    .put("interval","5s").put("timeout","2s").put("sampling",1).put("httpMethod","GET")))
        } else rules.put(JSONObject().put("type","field").put("network","tcp,udp").put("outboundTag","proxy"))
        return result.put("routing",routing.put("rules",rules)).toString()
    }
    private fun saved(id:String):Subscription = store.read().single{it.id==id}
    private fun seed(): List<Subscription> = remoteIds.mapIndexed{i,id ->
        SubscriptionParser.parse("vless://00000000-0000-4000-8000-000000000001@192.0.2.10:443#PriorSavedServer")
            .copy(id=id,source=urls[i],title=titles[i],customTitle=titles[i],updatedAt=System.currentTimeMillis(),
                updateIntervalSeconds=3600L)
    }
    private fun start(mode:String):String {
        stop()
        val raw=provider(mode)
        val active=SubscriptionParser.parse(raw).copy(id="qa-connected-provider",source="",title="QA REALITY provider")
        store.update{ current -> listOf(active)+current.filter{it.id!="qa-connected-provider"} }
        val prefs=context.getSharedPreferences("phantom_preferences",Context.MODE_PRIVATE)
        assertTrue(prefs.edit().putString("app_route_mode","all").remove("app_route_packages")
            .putString("selected_server_id",active.servers.single().id).remove("pinned_sub_id").commit())
        assertNull(VpnService.prepare(context))
        context.startForegroundService(VpnProfileSnapshotStore.startIntent(context,raw))
        await(70_000,"VPN must be green with real HTTPS for $mode, phase $phase"){
            val state=VpnRuntimeBridge.snapshot(context)
            state.running && state.status==PhantomVpnService.STATUS_CONNECTED &&
                state.connectedSince>0L && !state.blocking
        }
        txProof(mode)
        return raw
    }
    private fun successful(old:Subscription,new:Subscription){
        assertEquals(old.source,new.source);assertEquals(old.customTitle,new.customTitle)
        assertTrue("Successful refresh must actually persist newer timestamp",new.updatedAt>old.updatedAt)
        assertEquals("OfflineSubscriptionCheck",new.servers.single().name)
    }
    private fun unchanged(old:Subscription,new:Subscription){
        assertEquals(old.updatedAt,new.updatedAt);assertEquals(old.source,new.source)
        assertEquals(old.customTitle,new.customTitle);assertEquals(old.servers.map{it.raw},new.servers.map{it.raw})
    }
    private fun clickRefresh(id:String,success:Boolean,checkPeer:Boolean) {
        val old=saved(id);val before=counts();val title=requireNotNull(old.customTitle)
        ActivityScenario.launch(MainActivity::class.java).use{
            val refresh=hasContentDescription("Обновить подписку $title")
            compose.onNode(hasScrollAction()).performScrollToNode(refresh)
            compose.waitUntil(20_000){compose.onAllNodes(refresh and isEnabled()).fetchSemanticsNodes().isNotEmpty()}
            compose.onNode(refresh and isEnabled()).performTouchInput{click()}
            if(success){
                compose.waitUntil(30_000){saved(id).updatedAt>old.updatedAt}
                successful(old,saved(id))
            } else {
                compose.waitUntil(25_000){
                    compose.onAllNodes(hasText("Ошибка обновления · серверы сохранены")).fetchSemanticsNodes().isNotEmpty()
                }
                unchanged(old,saved(id))
            }
        }
        if(checkPeer) {
            if(success) assertTrue("HTTPS subscription did not reach actual remote XHTTP peer",counts()>before)
            else assertEquals("Fail-closed route must not reach peer",before,counts())
        }
        println("PH_SUB_MANUAL phase=$phase result=$success peerChecked=$checkPeer")
    }
    private fun worker(success:Boolean){
        store.update{items->items.map{if(it.id in remoteIds)it.copy(updatedAt=0L)else it}}
        val old=remoteIds.map(::saved);val before=counts()
        val worker=androidx.work.testing.TestListenableWorkerBuilder<SubscriptionRefreshWorker>(context).build()
        val result=runBlocking{worker.doWork()}
        if(success){
            assertEquals(androidx.work.ListenableWorker.Result.success(),result)
            old.zip(remoteIds.map(::saved)).forEach{(a,b)->successful(a,b)}
            assertTrue(counts()>=before+remoteIds.size)
        } else {
            assertEquals(androidx.work.ListenableWorker.Result.retry(),result)
            old.zip(remoteIds.map(::saved)).forEach{(a,b)->unchanged(a,b)}
            assertEquals(before,counts())
        }
        println("PH_SUB_WORKER phase=$phase result=$success")
    }
    @Test fun activeSubscriptionRefreshAcrossUpgrade(){
        val version=requireNotNull(InstrumentationRegistry.getArguments().getString("expectedVersion")).toLong()
        val info=context.packageManager.getPackageInfo(context.packageName,0)
        assertEquals(version,info.longVersionCode)
        assertEquals("xyz.wraithnet.phantom.beta",context.packageName)
        assertNotEquals(Process.myUid(),shell("id -u").trim().toInt())
        assertFalse(android.security.NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted("raw.githubusercontent.com"))
        val marker=context.getSharedPreferences("connected-subscription-upgrade",Context.MODE_PRIVATE)
        val identity="${Process.myUid()}:${info.firstInstallTime}"
        if(phase=="stable"){
            store.write(seed())
            assertTrue(marker.edit().putString("identity",identity).commit())
        }else{
            assertEquals(identity,marker.getString("identity",null))
            remoteIds.zip(urls).forEach{(id,url)->assertEquals(url,saved(id).source)}
        }
        stop()
        try{
            if(phase=="stable"){
                // Verify the exact public fixture before connecting. No synthetic CA.
                clickRefresh(remoteIds[0],true,false)
                start("domain")
                clickRefresh(remoteIds[0],true,false)
                println("PH_SUB_077_CONTROL disconnected=true connected=true sameInstall=true")
            }else if(phase=="before"){
                start("domain")
                clickRefresh(remoteIds[0],false,true)
                worker(false)
                start("ip")
                clickRefresh(remoteIds[0],false,true)
                // Explicit failure with VPN green and data preserved for both policy shapes.
                println("PH_SUB_082_REPRO green=true refresh=false serversRetained=true")
            }else{
                assertEquals("after",phase)
                // Clear only the synthetic age before manual tests, not app data.
                store.update { current -> current.map{if(it.id in remoteIds)it.copy(updatedAt=System.currentTimeMillis()-1000L)else it} }
                val first=start("domain")
                clickRefresh(remoteIds[0],true,true)
                clickRefresh(remoteIds[1],true,true)
                val route=checkNotNull(ActiveVpnSubscriptionProxy.forProfile(context,first))
                val strict=checkNotNull(VpnRuntimeBridge.routeForDigest(context,route.profileDigest,strictEgress=true))
                assertNotEquals(route.port,strict.port)
                val beforeStrict=counts()
                val rejected=runCatching{runBlocking{
                    PhantomHttp.get(context,urls[0],callTimeoutMs=5_000,vpnRoute=strict,manual=true){it.code}
                }}.exceptionOrNull()
                assertNotNull("Strict health/diagnostic route must still deny provider's direct exception",rejected)
                assertEquals(beforeStrict,counts())
                worker(true)
                start("ip")
                assertFalse(ActiveVpnSubscriptionProxy.isActive(context,route))
                clickRefresh(remoteIds[0],true,true)
                start("reserve")
                clickRefresh(remoteIds[1],true,true)
                stop()
                clickRefresh(remoteIds[0],true,false)
                start("blocked")
                clickRefresh(remoteIds[0],false,true)
                println("PH_SUB_083_FIXED sameInstall=true manual=true periodic=true domain=true ip=true reserve=true reconnect=true disconnected=true strictAndBlockDenied=true")
            }
        }finally{stop()}
    }
}
