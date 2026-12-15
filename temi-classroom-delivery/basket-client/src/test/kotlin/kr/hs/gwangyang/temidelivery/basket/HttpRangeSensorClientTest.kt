package kr.hs.gwangyang.temidelivery.basket

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress

class HttpRangeSensorClientTest {
    @Test
    fun `reads three sensors with the device token`() = runBlocking {
        var authorization: String? = null
        val server = server { exchange ->
            authorization = exchange.requestHeaders.getFirst("Authorization")
            respond(
                exchange,
                envelope(
                    """
                    "front": {"mm": 823, "ageMs": 40, "badFrames": 2},
                    "left": {"mm": 1500, "ageMs": 120, "badFrames": 0},
                    "right": {"mm": null, "ageMs": null, "badFrames": 0}
                    """,
                ),
            )
        }
        try {
            val ranges = client(server).read().getOrThrow()

            assertEquals("Bearer device-secret", authorization)
            assertEquals(823, ranges.front.distanceMm)
            assertEquals(40L, ranges.front.ageMillis)
            assertEquals(2L, ranges.front.badFrames)
            assertEquals(1500, ranges.left.distanceMm)
            assertNull(ranges.right.distanceMm)
            assertNull(ranges.right.ageMillis)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `wrong token is a failure, not a reading`() = runBlocking {
        val server = server { exchange ->
            respond(exchange, """{"success":false,"error":{"code":"unauthorized","message":"x"}}""", 401)
        }
        try {
            val result = client(server).read()

            assertTrue(result.isFailure)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `another basket's sensors are rejected`() = runBlocking {
        val server = server { exchange ->
            respond(exchange, envelope(""""front": {"mm": 900, "ageMs": 10}""", deviceId = "basket-02"))
        }
        try {
            assertTrue(client(server).read().isFailure)
        } finally {
            server.stop(0)
        }
    }

    private fun client(server: HttpServer) = HttpRangeSensorClient(
        BasketClientConfig(
            enabled = true,
            baseUrl = "http://127.0.0.1:${server.address.port}",
            expectedDeviceId = "basket-01",
            deviceToken = "device-secret",
        ),
        timeoutMillis = 500,
    )

    private fun server(handler: (HttpExchange) -> Unit): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/api/v1/ranges") { exchange -> handler(exchange) }
            start()
        }

    private fun envelope(ranges: String, deviceId: String = "basket-01") =
        """
        {
          "success": true,
          "data": {
            "protocolVersion": 1,
            "deviceId": "$deviceId",
            "uptimeMs": 1234,
            "ranges": { $ranges }
          }
        }
        """.trimIndent()

    private fun respond(exchange: HttpExchange, body: String, statusCode: Int = 200) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(statusCode, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }
}
