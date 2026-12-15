package kr.hs.gwangyang.temidelivery

import android.content.Context
import android.net.ConnectivityManager
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kr.hs.gwangyang.temidelivery.basket.BasketDiscovery
import kr.hs.gwangyang.temidelivery.basket.HttpBasketGateway
import java.net.Inet4Address

/**
 * Keeps the saved basket address pointing at the ESP32 when the school DHCP hands it a new IP.
 *
 * While basket integration is on, the saved address is checked every [CHECK_INTERVAL_MILLIS].
 * When it fails twice in a row, the Wi-Fi network is searched with [BasketDiscovery] (the last
 * good address and its /24 first). An ESP32 found at another address, answering with the saved
 * device ID and token, becomes the saved address, so the basket buttons and the ultrasonic
 * poller pick it up without anyone opening the settings. Searches back off from 1 to 10 minutes
 * while the basket stays unreachable (switched off, out of range).
 */
class BasketAddressWatcher(
    context: Context,
    private val settingsStore: FeatureSettingsStore,
    private val basketClient: RuntimeBasketClient,
    private val now: () -> Long = SystemClock::elapsedRealtime,
) {
    private val connectivity = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    private var lastGoodHost: String? = null
    private var nextSearchAt = 0L
    private var searchBackoffMillis = MIN_SEARCH_BACKOFF_MILLIS

    fun start(scope: CoroutineScope) {
        scope.launch {
            delay(FIRST_CHECK_DELAY_MILLIS)
            while (true) {
                runCatching { checkOnce() }
                    .onFailure { Log.w(TAG, "basket address check failed", it) }
                delay(CHECK_INTERVAL_MILLIS)
            }
        }
    }

    private suspend fun checkOnce() {
        val settings = settingsStore.current()
        if (!settings.basketIntegrationEnabled) return
        val config = runCatching { settings.toBasketClientConfig() }.getOrNull() ?: return

        if (reachable(config.baseUrl, settings) || reachableAfterRetry(config.baseUrl, settings)) {
            lastGoodHost = BasketDiscovery.hostOf(config.baseUrl)
            searchBackoffMillis = MIN_SEARCH_BACKOFF_MILLIS
            nextSearchAt = 0L
            return
        }
        if (now() < nextSearchAt) return

        val local = localIpv4() ?: return
        val preferred = listOfNotNull(BasketDiscovery.hostOf(config.baseUrl), lastGoodHost).distinct()
        val hosts = BasketDiscovery.candidateHosts(local.first, local.second, preferred)
        Log.i(TAG, "basket not answering at ${config.baseUrl}; searching ${hosts.size} hosts")
        val found = BasketDiscovery(config).find(hosts)

        if (found == null) {
            nextSearchAt = now() + searchBackoffMillis
            searchBackoffMillis = (searchBackoffMillis * 2).coerceAtMost(MAX_SEARCH_BACKOFF_MILLIS)
            Log.i(TAG, "basket not found; next search in ${searchBackoffMillis / 1000}s")
            return
        }
        lastGoodHost = BasketDiscovery.hostOf(found)
        searchBackoffMillis = MIN_SEARCH_BACKOFF_MILLIS
        nextSearchAt = 0L

        val latest = settingsStore.current()
        if (latest.basketBaseUrl.trim().trimEnd('/') == found) return
        // The user may have changed the basket settings while the search ran; keep theirs.
        if (latest.basketBaseUrl != settings.basketBaseUrl ||
            latest.basketDeviceId != settings.basketDeviceId ||
            latest.basketDeviceToken != settings.basketDeviceToken ||
            !latest.basketIntegrationEnabled
        ) return

        Log.i(TAG, "basket moved: ${latest.basketBaseUrl} -> $found")
        val updated = latest.copy(basketBaseUrl = found)
        settingsStore.save(updated)
        basketClient.apply(updated)
    }

    private suspend fun reachable(baseUrl: String, settings: FeatureSettings): Boolean =
        HttpBasketGateway(settings.toBasketClientConfig().copy(baseUrl = baseUrl)).refresh().isSuccess

    /** The ESP32's Wi-Fi is weak: one lost request must not start a network search. */
    private suspend fun reachableAfterRetry(baseUrl: String, settings: FeatureSettings): Boolean {
        delay(RETRY_DELAY_MILLIS)
        return reachable(baseUrl, settings)
    }

    private fun localIpv4(): Pair<String, Int>? {
        val network = connectivity?.activeNetwork ?: return null
        val link = connectivity.getLinkProperties(network) ?: return null
        return link.linkAddresses
            .firstOrNull { it.address is Inet4Address && !it.address.isLoopbackAddress }
            ?.let { (it.address.hostAddress ?: return null) to it.prefixLength }
    }

    private companion object {
        const val TAG = "BasketAddressWatcher"
        const val FIRST_CHECK_DELAY_MILLIS = 5_000L
        const val CHECK_INTERVAL_MILLIS = 30_000L
        const val RETRY_DELAY_MILLIS = 2_000L
        const val MIN_SEARCH_BACKOFF_MILLIS = 60_000L
        const val MAX_SEARCH_BACKOFF_MILLIS = 600_000L
    }
}
