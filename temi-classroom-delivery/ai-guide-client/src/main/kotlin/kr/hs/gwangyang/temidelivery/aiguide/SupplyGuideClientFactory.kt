package kr.hs.gwangyang.temidelivery.aiguide

import android.content.Context
import org.json.JSONObject

object SupplyGuideClientFactory {
    fun fromAsset(
        context: Context,
        assetName: String = "ai_guide_config.json",
        localAssetName: String = "ai_guide_config.local.json",
        bundledSupplyAssetName: String = "offline_supply_items.json",
        bundledStaffAssetName: String = "offline_staff_directory.json",
        schoolGuideAssetName: String = "school_guide.json",
        bazeApiKey: String = "",
    ): SupplyGuideClientBundle {
        val bundledData = runCatching {
            BundledGuideDataParser.parse(
                supplyCatalogJson = context.readUtf8Asset(bundledSupplyAssetName),
                staffDirectoryJson = context.readUtf8Asset(bundledStaffAssetName),
            )
        }.getOrElse { error ->
            return disabledBundle(
                error.message ?: "로봇 내장 안내 데이터를 읽지 못했습니다.",
            )
        }

        val schoolGuideRaw = runCatching { context.readUtf8Asset(schoolGuideAssetName) }.getOrNull()
        val contactDirectory = schoolGuideRaw
            ?.let { runCatching { SchoolContactDirectory.parse(it) }.getOrNull() }
            ?: SchoolContactDirectory.EMPTY
        val localSupplyGateway = BundledSupplyGuideGateway(bundledData.items)
        val localSchoolGateway = BundledSchoolAnswerGateway(bundledData.teachers, contactDirectory)

        // Robot-direct BAZE takes priority: no PC server has to be running.
        if (bazeApiKey.isNotBlank()) {
            val baze = BazeDirectClient(bazeApiKey)
            return SupplyGuideClientBundle(
                contactDirectory = contactDirectory,
                gateway = ResilientSupplyGuideGateway(
                    remote = BazeSupplyGuideGateway(baze, bundledData.items),
                    local = localSupplyGateway,
                    availability = RemoteAvailabilityGate(),
                ),
                schoolAnswerGateway = localSchoolGateway,
                voiceRoutingGateway = BazeVoiceRoutingGateway(
                    baze,
                    schoolGuideJson = readSchoolGuide(context, schoolGuideAssetName),
                ),
                speechSynthesisGateway = BazeSpeechSynthesisGateway(baze),
                voiceRoutingEnabled = true,
                voiceRoutingStatusMessage = "Soniox v6 음성 인식 · Gemini 답변·음성 사용 가능 (PC 불필요)",
                enabled = true,
                statusMessage = "로봇 직접 연결 · Gemini (PC 서버 불필요)",
            )
        }

        val config = readOptionalRemoteConfig(context, assetName, localAssetName).getOrNull()

        if (config?.enabled != true) {
            return localBundle(
                supplyGateway = localSupplyGateway,
                schoolGateway = localSchoolGateway,
                statusMessage = "로봇 내장 안내 사용 가능 · PC 서버 없이 작동",
            )
        }

        return runCatching {
            val availability = RemoteAvailabilityGate()
            SupplyGuideClientBundle(
                contactDirectory = contactDirectory,
                gateway = ResilientSupplyGuideGateway(
                    remote = HttpSupplyGuideGateway(
                        config = config,
                        connectTimeoutMillis = REMOTE_CONNECT_TIMEOUT_MILLIS,
                        readTimeoutMillis = REMOTE_READ_TIMEOUT_MILLIS,
                    ),
                    local = localSupplyGateway,
                    availability = availability,
                ),
                schoolAnswerGateway = ResilientSchoolAnswerGateway(
                    remote = HttpSchoolAnswerGateway(
                        config = config,
                        connectTimeoutMillis = REMOTE_CONNECT_TIMEOUT_MILLIS,
                        readTimeoutMillis = REMOTE_READ_TIMEOUT_MILLIS,
                    ),
                    local = localSchoolGateway,
                    availability = availability,
                ),
                voiceRoutingGateway = HttpVoiceRoutingGateway(
                    config = config,
                    connectTimeoutMillis = VOICE_ROUTER_CONNECT_TIMEOUT_MILLIS,
                    readTimeoutMillis = VOICE_ROUTER_READ_TIMEOUT_MILLIS,
                ),
                speechSynthesisGateway = HttpSpeechSynthesisGateway(config),
                voiceRoutingEnabled = true,
                voiceRoutingStatusMessage = "Gemini 음성 이해·출력 사용 가능",
                enabled = true,
                statusMessage = "로봇 내장 안내 사용 가능 · PC 서버는 선택적 AI 보강",
            )
        }.getOrElse {
            localBundle(
                supplyGateway = localSupplyGateway,
                schoolGateway = localSchoolGateway,
                statusMessage = "로봇 내장 안내 사용 가능 · PC 서버 설정은 무시됨",
            )
        }
    }

    internal fun parseConfig(json: JSONObject): SupplyGuideClientConfig {
        require(json.getInt("schemaVersion") == 1) { "지원하지 않는 AI 안내 설정입니다." }
        val baseUrl = json.getString("baseUrl").trim()
        require(baseUrl.startsWith("http://") || baseUrl.startsWith("https://")) {
            "AI 안내 서버 주소는 http:// 또는 https://로 시작해야 합니다."
        }
        return SupplyGuideClientConfig(
            enabled = json.optBoolean("enabled", false),
            baseUrl = baseUrl,
            clientToken = json.optString("clientToken", "").trim(),
        )
    }

    private fun readOptionalRemoteConfig(
        context: Context,
        assetName: String,
        localAssetName: String,
    ): Result<SupplyGuideClientConfig> = runCatching {
        val selectedAsset = context.assets.list("")
            ?.firstOrNull { it == localAssetName }
            ?: assetName
        parseConfig(JSONObject(context.readUtf8Asset(selectedAsset)))
    }

    /** Optional: a missing or broken guide only turns school answers off, never voice routing. */
    private fun readSchoolGuide(context: Context, assetName: String): String? = runCatching {
        parseSchoolGuide(context.readUtf8Asset(assetName))
    }.getOrNull()

    /** Validates and compacts the guide so the prompt carries no indentation. */
    internal fun parseSchoolGuide(json: String): String {
        val root = JSONObject(json)
        require(root.optInt("schemaVersion", -1) == 1) { "지원하지 않는 학교 안내 자료입니다." }
        require(root.optJSONArray("places")?.length() ?: 0 > 0) { "학교 안내 자료에 장소가 없습니다." }
        return root.toString().also { require(it.length <= 40_000) { "학교 안내 자료가 너무 큽니다." } }
    }

    private fun Context.readUtf8Asset(name: String): String =
        assets.open(name).bufferedReader(Charsets.UTF_8).use { it.readText() }

    private fun localBundle(
        supplyGateway: SupplyGuideGateway,
        schoolGateway: SchoolAnswerGateway,
        statusMessage: String,
    ) = SupplyGuideClientBundle(
        contactDirectory = (schoolGateway as? BundledSchoolAnswerGateway)?.contactDirectory
            ?: SchoolContactDirectory.EMPTY,
        gateway = supplyGateway,
        schoolAnswerGateway = schoolGateway,
        voiceRoutingGateway = DisabledVoiceRoutingGateway(VOICE_ROUTER_DISABLED_MESSAGE),
        voiceRoutingEnabled = false,
        voiceRoutingStatusMessage = VOICE_ROUTER_DISABLED_MESSAGE,
        enabled = true,
        statusMessage = statusMessage,
    )

    private fun disabledBundle(message: String) = SupplyGuideClientBundle(
        gateway = DisabledSupplyGuideGateway(message),
        schoolAnswerGateway = DisabledSchoolAnswerGateway(message),
        voiceRoutingGateway = DisabledVoiceRoutingGateway(message),
        voiceRoutingEnabled = false,
        voiceRoutingStatusMessage = message,
        enabled = false,
        statusMessage = message,
    )

    private const val REMOTE_CONNECT_TIMEOUT_MILLIS = 1_000
    private const val REMOTE_READ_TIMEOUT_MILLIS = 12_000
    private const val VOICE_ROUTER_CONNECT_TIMEOUT_MILLIS = 3_000
    private const val VOICE_ROUTER_READ_TIMEOUT_MILLIS = 45_000
    private const val VOICE_ROUTER_DISABLED_MESSAGE =
        "Gemini 음성 이해·출력를 사용하려면 ai_guide_config에서 PC 서버 연결을 켜야 합니다."
}

private class DisabledSupplyGuideGateway(
    private val message: String,
) : SupplyGuideGateway {
    override suspend fun explain(itemId: String, question: String?): Result<SupplyGuide> =
        Result.failure(IllegalStateException(message))
}

private class DisabledSchoolAnswerGateway(
    private val message: String,
) : SchoolAnswerGateway {
    override suspend fun answer(question: String): Result<SchoolAnswer> =
        Result.failure(IllegalStateException(message))
}

private class DisabledVoiceRoutingGateway(
    private val message: String,
) : VoiceRoutingGateway {
    override suspend fun routeWav(wavBytes: ByteArray): Result<VoiceRoute> =
        Result.failure(IllegalStateException(message))
}
