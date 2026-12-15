package kr.hs.gwangyang.temidelivery

import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kr.hs.gwangyang.temidelivery.basket.BasketClientConfig
import kr.hs.gwangyang.temidelivery.basket.BasketRangeSample
import kr.hs.gwangyang.temidelivery.basket.HttpRangeSensorClient
import kr.hs.gwangyang.temidelivery.domain.RangeGuardedRobotGateway
import kr.hs.gwangyang.temidelivery.domain.RangeReading
import kr.hs.gwangyang.temidelivery.domain.RangeSample

/**
 * Feeds the basket ESP32's ultrasonic readings into [guard]: fast while temi drives a goTo,
 * slowly otherwise so the settings screen still shows live distances.
 */
class RangeSensorPoller(
    private val guard: RangeGuardedRobotGateway,
    private val settings: StateFlow<FeatureSettings>,
    private val now: () -> Long = SystemClock::elapsedRealtime,
) {
    @OptIn(ExperimentalCoroutinesApi::class)
    fun start(scope: CoroutineScope) {
        scope.launch {
            settings.map { it.rangeSensorConfigOrNull() }
                .distinctUntilChanged()
                .collectLatest { config ->
                    guard.setEnabled(config != null)
                    if (config == null) return@collectLatest
                    val client = HttpRangeSensorClient(config)
                    while (isActive) {
                        val reading = client.read().getOrNull()?.let { ranges ->
                            RangeReading(
                                front = ranges.front.toDomain(),
                                left = ranges.left.toDomain(),
                                right = ranges.right.toDomain(),
                                receivedAtMillis = now(),
                            )
                        }
                        guard.onReading(reading)
                        delay(if (guard.isGuarding) DRIVING_POLL_MILLIS else IDLE_POLL_MILLIS)
                    }
                }
        }
    }

    private fun BasketRangeSample.toDomain() = RangeSample(distanceMm, ageMillis)

    private companion object {
        const val DRIVING_POLL_MILLIS = 150L
        const val IDLE_POLL_MILLIS = 1_000L
    }
}

/** The sensors hang off the basket ESP32, so the guard needs its address and token. */
internal fun FeatureSettings.rangeSensorConfigOrNull(): BasketClientConfig? {
    if (!rangeGuardEnabled || !basketIntegrationEnabled) return null
    return runCatching { toBasketClientConfig() }.getOrNull()
}
