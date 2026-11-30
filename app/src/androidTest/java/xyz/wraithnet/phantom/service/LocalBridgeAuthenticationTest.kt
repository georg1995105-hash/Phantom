package xyz.wraithnet.phantom.service

import android.os.ParcelFileDescriptor
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket

/** Real libbox TCP/UDP forwarding and an unauthorised independent Android UID. */
@RunWith(AndroidJUnit4::class)
class LocalBridgeAuthenticationTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val request = "GET /BridgeAuthPayload HTTP/1.1\r\nHost: fixture\r\nConnection: close\r\n\r\n".toByteArray()

    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        instrumentation.uiAutomation.executeShellCommand(command)).bufferedReader().use { it.readText() }

    private fun counts(): List<Int> {
        return Socket().use { socket ->
            socket.connect(java.net.InetSocketAddress("10.0.2.2", 34301), 2_000)
            socket.soTimeout = 2_000
            socket.getOutputStream().write("GET /BridgeAuthCounts HTTP/1.1\r\nHost: fixture\r\nConnection: close\r\n\r\n".toByteArray())
            val response = socket.getInputStream().bufferedReader().readText()
            check(response.startsWith("HTTP/1.0 200") || response.startsWith("HTTP/1.1 200"))
            val json = JSONArray(response.substringAfter("\r\n\r\n"))
            listOf(json.getInt(0), json.getInt(1))
        }
    }

    private fun otherUid(port: Int, packet: ByteArray, udp: Boolean): ByteArray =
        ShellSocketProbe.exchange("127.0.0.1", port, packet, udp, timeoutSeconds = 2)

    private fun allowedTcp(port: Int, password: String) {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 6_000
            socket.getOutputStream().write(AeadBridgeFixture.tcp(password, 34301, payload = request))
            val response = AeadBridgeFixture.readTcp(socket.getInputStream(), password).toString(Charsets.US_ASCII)
            assertTrue("Authenticated local bridge failed actual remote TCP", response.contains("204"))
        }
    }

    private fun allowedUdp(socket: DatagramSocket, port: Int, password: String, payload: ByteArray) {
        val frame = AeadBridgeFixture.udp(password, 34305, payload)
        socket.send(DatagramPacket(frame, frame.size, InetAddress.getByName("127.0.0.1"), port))
        val response = DatagramPacket(ByteArray(4096), 4096)
        socket.receive(response)
        val decoded = AeadBridgeFixture.readUdp(response.data.copyOf(response.length), password)
        assertTrue("Expected IPv4 AEAD response", decoded.size > 7 && decoded[0] == 1.toByte())
        assertArrayEquals("Authenticated UDP failed through real TUIC peer", payload, decoded.copyOfRange(7, decoded.size))
    }

    @Test fun anotherUidCannotForwardTcpOrUdpBeforeOrDuringAnAuthenticatedSession() {
        val assets = instrumentation.context.assets
        assumeTrue("Requires isolated CI TUIC peer", "peers.json" in assets.list("").orEmpty())
        val peer = JSONObject(assets.open("peers.json").bufferedReader().use { it.readText() }).getString("tuic")
        val context = instrumentation.targetContext
        assertNotEquals(Process.myUid(), shell("id -u").trim().toInt())
        val bridge = SingBoxBridge(context)
        try {
            val port = bridge.start(peer)
            // Prove the SAME independent UID and byte-writing helper can reach
            // the real origin when given a valid encrypted frame. Neither the
            // bridge key nor plaintext credentials enter a shell command.
            val shellTcp = otherUid(port,
                AeadBridgeFixture.tcp(bridge.bridgePassword, 34301, payload = request), false)
            val shellHttp = AeadBridgeFixture.readTcp(shellTcp.inputStream(), bridge.bridgePassword)
            assertTrue("Independent shell UID failed authenticated TCP positive control",
                shellHttp.toString(Charsets.US_ASCII).contains("204"))
            val shellPayload = "shell-udp-positive-control".toByteArray()
            val shellUdp = otherUid(port,
                AeadBridgeFixture.udp(bridge.bridgePassword, 34305, shellPayload), true)
            val decoded = AeadBridgeFixture.readUdp(shellUdp, bridge.bridgePassword)
            assertArrayEquals("Independent shell UID failed authenticated UDP positive control",
                shellPayload, decoded.copyOfRange(7, decoded.size))
            allowedTcp(port, bridge.bridgePassword)
            DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { udp ->
                udp.soTimeout = 6_000
                val payload = "phantom-udp-bridge-proof".toByteArray()
                allowedUdp(udp, port, bridge.bridgePassword, payload)
                val before = counts()

                // Old no-auth SOCKS TCP and UDP frames cannot reach either origin.
                otherUid(port, byteArrayOf(5, 1, 0, 5, 1, 0, 1, 127, 0, 0, 1,
                    (34301 ushr 8).toByte(), 34301.toByte()) + request, false)
                otherUid(port, byteArrayOf(0, 0, 0, 1, 127, 0, 0, 1,
                    (34305 ushr 8).toByte(), 34305.toByte()) + payload, true)
                // Correct AEAD wire format is insufficient without this session's key.
                otherUid(port, AeadBridgeFixture.tcp("wrong-session-key", 34301, payload = request), false)
                otherUid(port, AeadBridgeFixture.udp("wrong-session-key", 34305, payload), true)
                assertEquals("Unauthorised UID reached the TCP/UDP origin", before, counts())

                // An attack against an existing UDP association must not hijack or break it.
                allowedUdp(udp, port, bridge.bridgePassword, payload + byteArrayOf(2))
                allowedTcp(port, bridge.bridgePassword)
                val after = counts()
                assertEquals(before[0] + 1, after[0])
                assertEquals(before[1] + 1, after[1])
            }
        } finally { bridge.stop() }
    }
}
