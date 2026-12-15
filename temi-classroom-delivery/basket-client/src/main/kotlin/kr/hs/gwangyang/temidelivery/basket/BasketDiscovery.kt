package kr.hs.gwangyang.temidelivery.basket

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL

/**
 * Finds the basket ESP32 on the Wi-Fi after its DHCP address changes.
 *
 * Every candidate host is first checked with a short TCP connect on the basket port; only hosts
 * that accept are then asked for `/api/v1/basket/status` with the configured token. A host counts
 * as the basket only when that call succeeds, which [HttpBasketGateway] allows only for a correct
 * token and the expected device ID, so another web server on the network is never adopted.
 */
class BasketDiscovery(
    private val config: BasketClientConfig,
    private val parallelism: Int = 256,
    // An ESP32 in Wi-Fi power save answers the first ARP/SYN late (measured: 300 ms missed it).
    private val probeTimeoutMillis: Int = 1_500,
    private val isPortOpen: suspend (host: String, port: Int) -> Boolean = { host, port ->
        tcpPortOpen(host, port, probeTimeoutMillis)
    },
    private val isBasket: suspend (baseUrl: String) -> Boolean = { baseUrl ->
        val gateway = HttpBasketGateway(
            config.copy(baseUrl = baseUrl, connectTimeoutMillis = 1_500, readTimeoutMillis = 2_500),
        )
        // One retry: the basket's weak Wi-Fi drops single requests.
        gateway.refresh().isSuccess || gateway.refresh().isSuccess
    },
) {
    private val port: Int = basketPort(config.baseUrl)
    private val scheme: String = runCatching { URL(config.baseUrl).protocol }.getOrNull() ?: "http"

    /** @return the base URL of the basket, or null when no host in [hosts] answers as it. */
    suspend fun find(hosts: List<String>): String? = coroutineScope {
        for (batch in hosts.distinct().chunked(parallelism)) {
            val open = batch.map { host -> async { host.takeIf { isPortOpen(it, port) } } }
                .awaitAll()
                .filterNotNull()
            for (host in open) {
                val baseUrl = baseUrlFor(host)
                if (isBasket(baseUrl)) return@coroutineScope baseUrl
            }
        }
        null
    }

    fun baseUrlFor(host: String): String =
        if (port == defaultPort(scheme)) "$scheme://$host" else "$scheme://$host:$port"

    companion object {
        /** Largest network scanned: a /20 is 4094 hosts, at most about 25 s from temi. */
        const val WIDEST_PREFIX = 20

        /**
         * All host addresses of [address]'s IPv4 network, the /24s of [preferred] addresses
         * (the last known basket address) and of [address] itself first.
         */
        fun candidateHosts(
            address: String,
            prefixLength: Int,
            preferred: List<String> = emptyList(),
        ): List<String> {
            val own = ipv4ToInt(address) ?: return emptyList()
            val prefix = prefixLength.coerceIn(WIDEST_PREFIX, 30)
            val mask = (-1L shl (32 - prefix)).toInt()
            val network = own and mask
            val size = 1 shl (32 - prefix)
            val all = (1 until size - 1).map { intToIpv4(network + it) }.filter { it != address }

            val firstNets = (preferred.mapNotNull { ipv4ToInt(it) } + own).map { it and -256 }.distinct()
            val head = preferred.filter { it in all } +
                firstNets.flatMap { net -> all.filter { ipv4ToInt(it)!! and -256 == net } }
            return (head + all).distinct()
        }

        fun hostOf(baseUrl: String): String? = runCatching { URL(baseUrl).host }.getOrNull()

        private fun basketPort(baseUrl: String): Int {
            val url = runCatching { URL(baseUrl) }.getOrNull() ?: return 80
            return if (url.port > 0) url.port else defaultPort(url.protocol)
        }

        private fun defaultPort(scheme: String) = if (scheme == "https") 443 else 80

        internal fun ipv4ToInt(text: String): Int? {
            val parts = text.trim().split('.')
            if (parts.size != 4) return null
            var value = 0
            for (part in parts) {
                val octet = part.toIntOrNull()?.takeIf { it in 0..255 } ?: return null
                value = (value shl 8) or octet
            }
            return value
        }

        internal fun intToIpv4(value: Int): String =
            "${value ushr 24 and 255}.${value ushr 16 and 255}.${value ushr 8 and 255}.${value and 255}"

        private suspend fun tcpPortOpen(host: String, port: Int, timeoutMillis: Int): Boolean =
            withContext(Dispatchers.IO) {
                runCatching {
                    Socket().use { socket ->
                        socket.connect(InetSocketAddress(InetAddress.getByName(host), port), timeoutMillis)
                        true
                    }
                }.getOrDefault(false)
            }
    }
}
