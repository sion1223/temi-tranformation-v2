package kr.hs.gwangyang.temidelivery.basket

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** One A02YYUW ultrasonic sensor as reported by the basket ESP32. */
data class BasketRangeSample(
    /** Null until the sensor sent its first valid frame. */
    val distanceMm: Int?,
    /** Age of [distanceMm] on the ESP32 when it answered. */
    val ageMillis: Long?,
    /** Frames with a bad checksum since boot; a growing count points at wiring or noise. */
    val badFrames: Long,
)

data class BasketRanges(
    val front: BasketRangeSample,
    val left: BasketRangeSample,
    val right: BasketRangeSample,
)

/**
 * Reads `GET /api/v1/ranges` from the basket ESP32 several times a second while temi drives.
 * Read-only, so short timeouts and failures are harmless: the caller treats them as "unknown".
 */
class HttpRangeSensorClient(
    private val config: BasketClientConfig,
    timeoutMillis: Long = 400,
) {
    private val endpoint = "${config.baseUrl.trimEnd('/')}/api/v1/ranges"
    private val client = OkHttpClient.Builder()
        .connectTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
        .readTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
        .callTimeout(timeoutMillis * 2, TimeUnit.MILLISECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build()

    suspend fun read(): Result<BasketRanges> = withContext(Dispatchers.IO) {
        try {
            Result.success(fetch())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            Result.failure(failure)
        }
    }

    private fun fetch(): BasketRanges {
        val request = Request.Builder()
            .url(endpoint)
            .header("Accept", "application/json")
            .header("Authorization", "Bearer ${config.deviceToken}")
            .get()
            .build()
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (body.length > MAX_BODY_CHARS) throw BasketProtocolException("초음파 센서 응답이 너무 큽니다.")
            if (!response.isSuccessful) {
                throw BasketHttpException(response.code, "http_error", "초음파 센서 요청이 HTTP ${response.code}로 실패했습니다.")
            }
            return parse(JSONObject(body))
        }
    }

    internal fun parse(root: JSONObject): BasketRanges {
        if (!root.optBoolean("success", false)) throw BasketProtocolException("초음파 센서 응답이 실패 상태입니다.")
        val data = root.getJSONObject("data")
        val protocolVersion = data.getInt("protocolVersion")
        if (protocolVersion != BASKET_PROTOCOL_VERSION) {
            throw BasketProtocolException("지원하지 않는 바구니 프로토콜 버전입니다: $protocolVersion")
        }
        val deviceId = data.optString("deviceId", "").trim()
        if (config.expectedDeviceId.isNotBlank() && deviceId != config.expectedDeviceId) {
            throw BasketProtocolException("예상한 바구니 장치가 아닙니다: $deviceId")
        }
        val ranges = data.getJSONObject("ranges")
        return BasketRanges(
            front = sample(ranges, "front"),
            left = sample(ranges, "left"),
            right = sample(ranges, "right"),
        )
    }

    private fun sample(ranges: JSONObject, name: String): BasketRangeSample {
        val sensor = ranges.optJSONObject(name) ?: return BasketRangeSample(null, null, 0)
        val mm = if (sensor.isNull("mm")) null else sensor.getInt("mm")
        val age = if (sensor.isNull("ageMs")) null else sensor.getLong("ageMs")
        if (mm != null && mm !in 0..MAX_DISTANCE_MM) throw BasketProtocolException("$name 거리값이 범위를 벗어났습니다: $mm")
        if (age != null && age < 0) throw BasketProtocolException("$name ageMs는 음수일 수 없습니다.")
        return BasketRangeSample(
            distanceMm = mm.takeIf { age != null },
            ageMillis = age.takeIf { mm != null },
            badFrames = sensor.optLong("badFrames", 0),
        )
    }

    private companion object {
        const val MAX_BODY_CHARS = 4 * 1024
        const val MAX_DISTANCE_MM = 4_500
    }
}
