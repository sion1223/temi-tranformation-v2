package kr.hs.gwangyang.temidelivery.basket

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress

class BasketDiscoveryTest {
    private val config = BasketClientConfig(
        enabled = true,
        baseUrl = "http://192.168.105.191",
        expectedDeviceId = "basket-01",
        deviceToken = "test-token",
    )

    @Test
    fun candidateHostsCoverTheNetworkWithPreferredSubnetsFirst() {
        val hosts = BasketDiscovery.candidateHosts(
            address = "192.168.105.74",
            prefixLength = 20,
            preferred = listOf("192.168.103.95"),
        )

        assertEquals(4093, hosts.size) // 4094 hosts minus temi itself
        assertEquals("192.168.103.95", hosts.first())
        assertTrue(hosts.take(256).all { it.startsWith("192.168.103.") })
        // In a /20, x.x.103.0 and x.x.103.255 are ordinary hosts: 256 of them, then 255 in temi's /24.
        assertTrue(hosts.subList(256, 256 + 255).all { it.startsWith("192.168.105.") })
        assertTrue("192.168.96.1" in hosts && "192.168.111.254" in hosts)
        assertTrue("192.168.105.74" !in hosts && "192.168.111.255" !in hosts)
    }

    @Test
    fun candidateHostsNeverScanMoreThanASlash20() {
        val hosts = BasketDiscovery.candidateHosts("10.1.2.3", prefixLength = 8)

        assertEquals(4093, hosts.size)
        assertTrue(hosts.all { it.startsWith("10.1.") })
    }

    @Test
    fun findReturnsOnlyAHostThatAnswersAsTheBasket() = runBlocking {
        val openHosts = setOf("192.168.100.120", "192.168.103.95", "192.168.103.109")
        val checked = mutableListOf<String>()
        val discovery = BasketDiscovery(
            config = config,
            parallelism = 4,
            isPortOpen = { host, port -> port == 80 && host in openHosts },
            isBasket = { baseUrl -> checked += baseUrl; baseUrl == "http://192.168.103.95" },
        )
        val hosts = BasketDiscovery.candidateHosts("192.168.105.74", 20)

        assertEquals("http://192.168.103.95", discovery.find(hosts))
        assertTrue(checked.all { it.removePrefix("http://") in openHosts })
    }

    @Test
    fun findReturnsNullWhenNoHostIsTheBasket() = runBlocking {
        val discovery = BasketDiscovery(
            config = config,
            isPortOpen = { _, _ -> true },
            isBasket = { false },
        )

        assertNull(discovery.find(listOf("192.168.1.2", "192.168.1.3")))
    }

    @Test
    fun findKeepsANonDefaultPortInTheBaseUrl() = runBlocking {
        val discovery = BasketDiscovery(
            config = config.copy(baseUrl = "http://192.168.1.50:8080"),
            isPortOpen = { _, port -> port == 8080 },
            isBasket = { true },
        )

        assertEquals("http://192.168.1.60:8080", discovery.find(listOf("192.168.1.60")))
    }

    @Test
    fun realProbeAcceptsOnlyTheRightTokenAndDeviceId() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/basket/status") { exchange ->
            val authorized = exchange.requestHeaders.getFirst("Authorization") == "Bearer test-token"
            val body = if (authorized) {
                """{"success":true,"data":{"status":{"protocolVersion":1,"deviceId":"basket-01",""" +
                    """"firmwareVersion":"0.3.0","sequence":0,"uptimeMs":1,"door":"CLOSED",""" +
                    """"lock":"LOCKED","sensor":"OK","weightGrams":null,"loadState":"UNKNOWN"}}}"""
            } else {
                """{"success":false,"error":{"code":"unauthorized","message":"no"}}"""
            }
            val bytes = body.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(if (authorized) 200 else 401, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val port = server.address.port
            val right = BasketDiscovery(config.copy(baseUrl = "http://127.0.0.1:$port"))
            val wrongToken = BasketDiscovery(config.copy(baseUrl = "http://127.0.0.1:$port", deviceToken = "nope"))
            val wrongDevice = BasketDiscovery(config.copy(baseUrl = "http://127.0.0.1:$port", expectedDeviceId = "basket-02"))

            assertEquals("http://127.0.0.1:$port", right.find(listOf("127.0.0.1")))
            assertNull(wrongToken.find(listOf("127.0.0.1")))
            assertNull(wrongDevice.find(listOf("127.0.0.1")))
        } finally {
            server.stop(0)
        }
    }
}
