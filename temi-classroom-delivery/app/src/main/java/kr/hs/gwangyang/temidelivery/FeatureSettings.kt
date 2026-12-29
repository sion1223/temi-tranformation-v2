package kr.hs.gwangyang.temidelivery

import android.content.Context
import androidx.core.content.edit
import kr.hs.gwangyang.temidelivery.basket.BasketClientBundle
import kr.hs.gwangyang.temidelivery.basket.BasketClientConfig
import kr.hs.gwangyang.temidelivery.basket.BasketClientFactory
import kr.hs.gwangyang.temidelivery.basket.DisabledBasketGateway
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

const val MAX_VOICE_RECORDING_MILLIS = 20_000L
const val DEFAULT_BASKET_BASE_URL = "http://192.168.105.177"
private const val LEGACY_BASKET_BASE_URL = "http://192.168.104.252"

internal fun migrateLegacyBasketBaseUrl(value: String): String =
    if (value.trim().trimEnd('/') == LEGACY_BASKET_BASE_URL) {
        DEFAULT_BASKET_BASE_URL
    } else {
        value
    }

/**
 * The on-screen button mode is independent of wake word detection.
 */
enum class VoiceActivationMode {
    TAP_TO_TALK,
    HOLD_TO_TALK,
    ;

    companion object {
        fun fromStoredValue(value: String?): VoiceActivationMode =
            entries.firstOrNull { it.name == value } ?: TAP_TO_TALK
    }
}

data class FeatureSettings(
    val aiAssistantEnabled: Boolean = true,
    val speechOutputEnabled: Boolean = true,
    val voiceInputEnabled: Boolean = true,
    val wakeWordEnabled: Boolean = true,
    val voiceActivationMode: VoiceActivationMode = VoiceActivationMode.TAP_TO_TALK,
    val keepScreenOnEnabled: Boolean = true,
    val immersiveModeEnabled: Boolean = true,
    val blockBackEnabled: Boolean = true,
    val deliveryControlsEnabled: Boolean = true,
    /** Patrol the mapped area after a minute with nobody using temi: 0.7 m/s, 0.2 m/s near obstacles. */
    val autoRoamEnabled: Boolean = true,
    /** Follow (temi beWithMe) whoever steps up in front of an idle temi. Off unless switched on. */
    val followPersonEnabled: Boolean = false,
    val headAngleHoldEnabled: Boolean = false,
    val headAngleDegrees: Int = 0,
    // Null leaves the robot's existing tracking preference alone until the user chooses.
    val personTrackingEnabled: Boolean? = null,
    val basketIntegrationEnabled: Boolean = false,
    val basketBaseUrl: String = DEFAULT_BASKET_BASE_URL,
    val basketDeviceId: String = "basket-01",
    val basketDeviceToken: String = "",
    /**
     * Stop goTo when the basket's ultrasonic sensors see something close (front/left/right).
     * Needs the basket ESP32 link; while on, temi does not drive a goTo without fresh readings.
     */
    val rangeGuardEnabled: Boolean = false,
    /**
     * The front ultrasonic sensor rides on temi's tilting screen. While a guarded goTo runs the
     * screen is held at 0° and temi does not drive until it is level, so the beam looks ahead.
     */
    val frontSonarOnScreen: Boolean = false,
) {
    val canListenForWakeWord: Boolean get() = voiceInputEnabled && wakeWordEnabled

    fun toBasketClientConfig() = BasketClientConfig(
        enabled = basketIntegrationEnabled,
        baseUrl = basketBaseUrl.trim().trimEnd('/'),
        expectedDeviceId = basketDeviceId.trim(),
        deviceToken = basketDeviceToken.trim(),
    )
}

class FeatureSettingsStore(context: Context) {
    private val preferences = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    private val _settings = MutableStateFlow(read())
    val settings: StateFlow<FeatureSettings> = _settings.asStateFlow()

    fun current(): FeatureSettings = _settings.value

    fun save(settings: FeatureSettings) {
        preferences.edit {
            putBoolean(KEY_AI_ASSISTANT, settings.aiAssistantEnabled)
            putBoolean(KEY_SPEECH_OUTPUT, settings.speechOutputEnabled)
            putBoolean(KEY_VOICE_INPUT, settings.voiceInputEnabled)
            putBoolean(KEY_WAKE_WORD, settings.wakeWordEnabled)
            putString(KEY_VOICE_MODE, settings.voiceActivationMode.name)
            putBoolean(KEY_KEEP_SCREEN_ON, settings.keepScreenOnEnabled)
            putBoolean(KEY_IMMERSIVE, settings.immersiveModeEnabled)
            putBoolean(KEY_BLOCK_BACK, settings.blockBackEnabled)
            putBoolean(KEY_DELIVERY_CONTROLS, settings.deliveryControlsEnabled)
            putBoolean(KEY_AUTO_ROAM, settings.autoRoamEnabled)
            putBoolean(KEY_FOLLOW_PERSON, settings.followPersonEnabled)
            putBoolean(KEY_HEAD_ANGLE_HOLD, settings.headAngleHoldEnabled)
            putInt(KEY_HEAD_ANGLE_DEGREES, settings.headAngleDegrees)
            settings.personTrackingEnabled?.let { putBoolean(KEY_PERSON_TRACKING, it) }
                ?: remove(KEY_PERSON_TRACKING)
            putBoolean(KEY_BASKET_ENABLED, settings.basketIntegrationEnabled)
            putString(KEY_BASKET_BASE_URL, settings.basketBaseUrl.trim())
            putString(KEY_BASKET_DEVICE_ID, settings.basketDeviceId.trim())
            putString(KEY_BASKET_TOKEN, settings.basketDeviceToken.trim())
            putBoolean(KEY_RANGE_GUARD, settings.rangeGuardEnabled)
            putBoolean(KEY_FRONT_SONAR_ON_SCREEN, settings.frontSonarOnScreen)
        }
        _settings.value = settings.copy(
            basketBaseUrl = settings.basketBaseUrl.trim(),
            basketDeviceId = settings.basketDeviceId.trim(),
            basketDeviceToken = settings.basketDeviceToken.trim(),
        )
    }

    private fun read(): FeatureSettings {
        val storedBasketBaseUrl = preferences.getString(
            KEY_BASKET_BASE_URL,
            DEFAULT_BASKET_BASE_URL,
        ).orEmpty()
        val basketBaseUrl = migrateLegacyBasketBaseUrl(storedBasketBaseUrl)
        if (basketBaseUrl != storedBasketBaseUrl) {
            preferences.edit { putString(KEY_BASKET_BASE_URL, basketBaseUrl) }
        }

        return FeatureSettings(
            aiAssistantEnabled = preferences.getBoolean(KEY_AI_ASSISTANT, true),
            speechOutputEnabled = preferences.getBoolean(KEY_SPEECH_OUTPUT, true),
            voiceInputEnabled = preferences.getBoolean(KEY_VOICE_INPUT, true),
            wakeWordEnabled = preferences.getBoolean(KEY_WAKE_WORD, true),
            voiceActivationMode = VoiceActivationMode.fromStoredValue(
                preferences.getString(KEY_VOICE_MODE, null),
            ),
            keepScreenOnEnabled = preferences.getBoolean(KEY_KEEP_SCREEN_ON, true),
            immersiveModeEnabled = preferences.getBoolean(KEY_IMMERSIVE, true),
            blockBackEnabled = preferences.getBoolean(KEY_BLOCK_BACK, true),
            deliveryControlsEnabled = preferences.getBoolean(KEY_DELIVERY_CONTROLS, true),
            autoRoamEnabled = preferences.getBoolean(KEY_AUTO_ROAM, true),
            followPersonEnabled = preferences.getBoolean(KEY_FOLLOW_PERSON, false),
            headAngleHoldEnabled = preferences.getBoolean(KEY_HEAD_ANGLE_HOLD, false),
            headAngleDegrees = preferences.getInt(KEY_HEAD_ANGLE_DEGREES, 0),
            personTrackingEnabled = if (preferences.contains(KEY_PERSON_TRACKING)) {
                preferences.getBoolean(KEY_PERSON_TRACKING, false)
            } else null,
            basketIntegrationEnabled = preferences.getBoolean(KEY_BASKET_ENABLED, false),
            basketBaseUrl = basketBaseUrl,
            basketDeviceId = preferences.getString(KEY_BASKET_DEVICE_ID, "basket-01").orEmpty(),
            basketDeviceToken = preferences.getString(KEY_BASKET_TOKEN, "").orEmpty(),
            rangeGuardEnabled = preferences.getBoolean(KEY_RANGE_GUARD, false),
            frontSonarOnScreen = preferences.getBoolean(KEY_FRONT_SONAR_ON_SCREEN, false),
        )
    }

    private companion object {
        const val PREFERENCES_NAME = "temi_mvp_feature_settings"
        const val KEY_AI_ASSISTANT = "ai_assistant_enabled"
        const val KEY_SPEECH_OUTPUT = "speech_output_enabled"
        const val KEY_VOICE_INPUT = "voice_input_enabled"
        const val KEY_WAKE_WORD = "wake_word_enabled"
        const val KEY_VOICE_MODE = "voice_activation_mode"
        const val KEY_KEEP_SCREEN_ON = "keep_screen_on_enabled"
        const val KEY_IMMERSIVE = "immersive_mode_enabled"
        const val KEY_BLOCK_BACK = "block_back_enabled"
        const val KEY_DELIVERY_CONTROLS = "delivery_controls_enabled"
        const val KEY_AUTO_ROAM = "auto_roam_enabled"
        // v2: a new key so temis that saved "on" start with following off.
        const val KEY_FOLLOW_PERSON = "follow_person_enabled_v2"
        const val KEY_HEAD_ANGLE_HOLD ="head_angle_hold_enabled"
        const val KEY_HEAD_ANGLE_DEGREES = "head_angle_degrees"
        const val KEY_PERSON_TRACKING = "person_tracking_enabled"
        const val KEY_BASKET_ENABLED = "basket_integration_enabled"
        const val KEY_BASKET_BASE_URL = "basket_base_url"
        const val KEY_BASKET_DEVICE_ID = "basket_device_id"
        const val KEY_BASKET_TOKEN = "basket_device_token"
        const val KEY_RANGE_GUARD = "range_guard_enabled"
        const val KEY_FRONT_SONAR_ON_SCREEN = "front_sonar_on_screen"
    }
}

class RuntimeBasketClient(initialSettings: FeatureSettings) {
    private val _bundle = MutableStateFlow(buildBundle(initialSettings))
    val bundle: StateFlow<BasketClientBundle> = _bundle.asStateFlow()

    fun current(): BasketClientBundle = _bundle.value

    fun validate(settings: FeatureSettings): Result<Unit> = runCatching {
        settings.toBasketClientConfig()
    }.map { Unit }

    fun apply(settings: FeatureSettings) {
        _bundle.value = buildBundle(settings)
    }

    private fun buildBundle(settings: FeatureSettings): BasketClientBundle = runCatching {
        BasketClientFactory.fromConfig(settings.toBasketClientConfig())
    }.getOrElse { error ->
        val message = error.message ?: "Arduino 바구니 설정이 올바르지 않습니다."
        BasketClientBundle(
            gateway = DisabledBasketGateway(message),
            enabled = false,
            statusMessage = message,
        )
    }
}
