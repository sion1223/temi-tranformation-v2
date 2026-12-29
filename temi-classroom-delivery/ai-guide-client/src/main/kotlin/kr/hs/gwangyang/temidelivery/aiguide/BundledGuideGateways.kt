package kr.hs.gwangyang.temidelivery.aiguide

import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.util.Locale

internal data class BundledGuideData(
    val items: List<BundledSupplyItem>,
    val teachers: List<BundledTeacherProfile>,
)

internal data class BundledSupplyItem(
    val id: String,
    val name: String,
    val shortDescription: String,
    val usageSteps: List<String>,
    val safetyNotes: List<String>,
)

internal data class BundledTeacherProfile(
    val id: String,
    val name: String,
    val title: String,
    val subjects: List<String>,
    val responsibilities: List<String>,
    val department: String,
    val location: String,
    val aliases: List<String>,
    val visibility: String,
)

internal object BundledGuideDataParser {
    fun parse(supplyCatalogJson: String, staffDirectoryJson: String): BundledGuideData =
        BundledGuideData(
            items = parseSupplyItems(JSONObject(supplyCatalogJson)),
            teachers = parseTeachers(JSONObject(staffDirectoryJson)),
        )

    private fun parseSupplyItems(root: JSONObject): List<BundledSupplyItem> {
        require(root.optInt("schemaVersion", -1) == 1) {
            "지원하지 않는 로봇 내장 물품 데이터입니다."
        }
        val items = root.getJSONArray("items").mapObjects { item ->
            BundledSupplyItem(
                id = item.requiredString("id").lowercase(Locale.ROOT).also(::requireSafeId),
                name = item.requiredString("name"),
                shortDescription = item.requiredString("shortDescription"),
                usageSteps = item.requiredStringList("usageSteps"),
                safetyNotes = item.requiredStringList("safetyNotes"),
            )
        }
        require(items.map(BundledSupplyItem::id).distinct().size == items.size) {
            "로봇 내장 물품 ID가 중복되었습니다."
        }
        return items
    }

    private fun parseTeachers(root: JSONObject): List<BundledTeacherProfile> {
        require(root.optInt("schemaVersion", -1) == 1) {
            "지원하지 않는 로봇 내장 교직원 데이터입니다."
        }
        val teachers = root.getJSONArray("staff").mapObjects { teacher ->
            val visibility = teacher.requiredString("visibility")
            require(visibility == "public" || visibility == "internal") {
                "교직원 visibility는 public 또는 internal이어야 합니다."
            }
            BundledTeacherProfile(
                id = teacher.requiredString("id").lowercase(Locale.ROOT).also(::requireSafeId),
                name = teacher.requiredString("name"),
                title = teacher.requiredString("title"),
                subjects = teacher.requiredStringList("subjects"),
                responsibilities = teacher.requiredStringList("responsibilities"),
                department = teacher.requiredString("department"),
                location = teacher.requiredString("location"),
                aliases = teacher.optionalStringList("aliases"),
                visibility = visibility,
            )
        }
        require(teachers.map(BundledTeacherProfile::id).distinct().size == teachers.size) {
            "로봇 내장 교직원 ID가 중복되었습니다."
        }
        return teachers
    }

    private fun requireSafeId(id: String) {
        require(ID_PATTERN.matches(id)) {
            "로봇 내장 데이터 ID는 영문 소문자, 숫자, 하이픈만 사용할 수 있습니다."
        }
    }

    private fun JSONObject.requiredString(name: String): String {
        val value = opt(name)
        require(value is String && value.isNotBlank()) { "$name 값이 비어 있습니다." }
        return value.trim()
    }

    private fun JSONObject.requiredStringList(name: String): List<String> {
        val values = getJSONArray(name).toStringList()
        require(values.isNotEmpty()) { "$name 배열이 비어 있습니다." }
        return values
    }

    private fun JSONObject.optionalStringList(name: String): List<String> =
        optJSONArray(name)?.toStringList().orEmpty()

    private fun JSONArray.toStringList(): List<String> = buildList {
        for (index in 0 until length()) {
            val value = opt(index)
            require(value is String && value.isNotBlank()) { "문자열 배열 값이 비어 있습니다." }
            add(value.trim())
        }
    }

    private fun <T> JSONArray.mapObjects(transform: (JSONObject) -> T): List<T> = buildList {
        for (index in 0 until length()) add(transform(getJSONObject(index)))
    }

    private val ID_PATTERN = Regex("^[a-z0-9][a-z0-9-]{0,63}$")
}

internal class BundledSupplyGuideGateway(
    items: List<BundledSupplyItem>,
) : SupplyGuideGateway {
    private val itemsById = items.associateBy(BundledSupplyItem::id)

    override suspend fun explain(itemId: String, question: String?): Result<SupplyGuide> = runCatching {
        val normalizedId = itemId.trim().lowercase(Locale.ROOT)
        require(normalizedId.isNotEmpty()) { "물품 ID가 비어 있습니다." }
        require(question == null || question.trim().length <= 300) { "질문은 300자 이하여야 합니다." }
        val item = itemsById[normalizedId] ?: throw SupplyGuideServiceException(
            statusCode = 404,
            errorCode = "item_not_found",
            message = "로봇에 등록되지 않은 수업용품입니다.",
        )
        SupplyGuide(
            itemId = item.id,
            itemName = item.name,
            explanation = buildSupplyExplanation(item),
            source = SupplyGuideSource.LOCAL_DEVICE,
            model = null,
            warning = null,
        )
    }

    private fun buildSupplyExplanation(item: BundledSupplyItem): String {
        val steps = item.usageSteps.mapIndexed { index, step -> "${index + 1}단계, $step" }.joinToString(" ")
        val safety = item.safetyNotes.joinToString(" 또한, ")
        return "이 물품은 ${item.name}입니다. ${item.shortDescription} 사용 순서는 다음과 같습니다. " +
            "$steps 안전을 위해 $safety 선생님의 직접 지시를 가장 먼저 따라 주세요."
    }
}

internal class BundledSchoolAnswerGateway(
    private val teachers: List<BundledTeacherProfile>,
    private val contacts: SchoolContactDirectory = SchoolContactDirectory.EMPTY,
) : SchoolAnswerGateway {
    val contactDirectory: SchoolContactDirectory get() = contacts

    override suspend fun answer(question: String): Result<SchoolAnswer> = runCatching {
        val normalizedQuestion = question.trim()
        require(normalizedQuestion.isNotEmpty()) { "학교 안내 질문을 입력해 주세요." }
        require(normalizedQuestion.length <= 300) { "학교 안내 질문은 300자 이하여야 합니다." }

        val matchedTeachers = search(normalizedQuestion)
        val matchedContacts = if (matchedTeachers.isEmpty()) contacts.find(normalizedQuestion) else emptyList()
        if (matchedContacts.isNotEmpty()) {
            SchoolAnswer(
                answer = buildContactAnswer(matchedContacts),
                source = SupplyGuideSource.LOCAL_DEVICE,
                model = null,
                warning = null,
                matches = emptyList(),
                contacts = matchedContacts,
            )
        } else if (matchedTeachers.isEmpty()) {
            SchoolAnswer(
                answer = "로봇에 저장된 학교 자료에서 질문과 관련된 담당자를 찾지 못했습니다. " +
                    "교무실 061-762-3338로 문의해 주세요.",
                source = SupplyGuideSource.LOCAL_DEVICE,
                model = null,
                warning = "부서 이름이나 업무(예: 수리과학부, 생활지도, 2학년 3반 담임)로 다시 물어봐 주세요.",
                matches = emptyList(),
            )
        } else {
            SchoolAnswer(
                answer = buildTeacherAnswer(matchedTeachers),
                source = SupplyGuideSource.LOCAL_DEVICE,
                model = null,
                warning = null,
                matches = matchedTeachers.map { it.toPublicMatch() },
            )
        }
    }

    private fun search(question: String): List<BundledTeacherProfile> {
        val normalizedQuestion = normalizeSearchText(question)
        val tokens = normalizedQuestion.split(' ')
            .filter { it.length > 1 && it !in SEARCH_STOP_WORDS }
        if (tokens.isEmpty()) return emptyList()

        return teachers.asSequence()
            .filter { it.visibility == "public" }
            .map { teacher -> teacher to score(teacher, normalizedQuestion, tokens) }
            .filter { (_, score) -> score > 0 }
            .sortedWith(
                compareByDescending<Pair<BundledTeacherProfile, Int>> { it.second }
                    .thenBy { it.first.name }
                    .thenBy { it.first.id },
            )
            .take(MAX_TEACHER_MATCHES)
            .map { it.first }
            .toList()
    }

    private fun score(
        teacher: BundledTeacherProfile,
        question: String,
        tokens: List<String>,
    ): Int {
        val fields = listOf(
            teacher.responsibilities.joinToString(" ") to 6,
            teacher.subjects.joinToString(" ") to 5,
            teacher.title to 5,
            teacher.department to 4,
            teacher.aliases.joinToString(" ") to 3,
            teacher.name to 3,
            teacher.location to 2,
        )
        return fields.sumOf { (value, weight) ->
            val normalizedField = normalizeSearchText(value)
            if (normalizedField.isEmpty()) {
                0
            } else {
                (if (question.contains(normalizedField)) weight * 2 else 0) +
                    tokens.count(normalizedField::contains) * weight
            }
        }
    }

    private fun buildTeacherAnswer(matches: List<BundledTeacherProfile>): String {
        val facts = matches.joinToString(" ") { teacher ->
            val responsibilities = teacher.responsibilities.joinToString(", ")
            "${teacher.name} 선생님(${teacher.title}, ${teacher.department})은(는) " +
                "${responsibilities}을(를) 담당하고, ${teacher.location}에 있습니다."
        }
        return "$facts 로봇에 등록된 정보만 안내했으며, 구체적인 담당 여부는 선생님께 확인해 주세요."
    }

    private fun buildContactAnswer(matches: List<SchoolContact>): String {
        val first = matches.first()
        val departments = matches.map(SchoolContact::department).distinct()
        return if (departments.size == 1) {
            "${first.department} ${first.label} 번호는 ${first.phone}입니다." +
                if (matches.size > 1) " 화면에 ${first.department} 연락처 ${matches.size}개를 모두 표시했습니다." else ""
        } else {
            "관련 연락처 ${matches.size}개를 화면에 표시했습니다. 먼저 ${first.department} ${first.phone}로 전화해 보세요."
        }
    }

    private fun BundledTeacherProfile.toPublicMatch() = TeacherMatch(
        id = id,
        name = name,
        title = title,
        department = department,
        location = location,
        responsibilities = responsibilities,
    )

    private fun normalizeSearchText(value: String): String = Normalizer
        .normalize(value, Normalizer.Form.NFKC)
        .lowercase(Locale.KOREAN)
        .replace(NON_ALPHANUMERIC, " ")
        .trim()
        .replace(WHITESPACE, " ")

    private companion object {
        const val MAX_TEACHER_MATCHES = 5
        val NON_ALPHANUMERIC = Regex("[^\\p{L}\\p{N}]+")
        val WHITESPACE = Regex("\\s+")
        val SEARCH_STOP_WORDS = setOf(
            "어떤", "사람", "사람을", "누구", "누구예요", "선생님", "교사", "담당", "담당자",
            "담당자를", "찾아", "찾아줘", "찾아주세요", "찾아야", "알려", "알려줘", "알려주세요",
            "하는", "해야", "무엇", "무엇을", "입니다", "인가요", "주세요",
        )
    }
}

internal class RemoteAvailabilityGate(
    private val retryDelayMillis: Long = 60_000,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    @Volatile
    private var retryAfterMillis: Long = 0

    fun canAttemptRemote(): Boolean = nowMillis() >= retryAfterMillis

    fun recordSuccess() {
        retryAfterMillis = 0
    }

    fun recordFailure() {
        retryAfterMillis = nowMillis() + retryDelayMillis
    }
}

internal class ResilientSupplyGuideGateway(
    private val remote: SupplyGuideGateway,
    private val local: SupplyGuideGateway,
    private val availability: RemoteAvailabilityGate,
) : SupplyGuideGateway {
    override suspend fun explain(itemId: String, question: String?): Result<SupplyGuide> {
        if (!availability.canAttemptRemote()) return local.explain(itemId, question).withOfflineWarning()

        val remoteResult = remote.explain(itemId, question)
        remoteResult.getOrNull()?.let { result ->
            availability.recordSuccess()
            return Result.success(result)
        }
        val error = remoteResult.exceptionOrNull()
        if (error is CancellationException) throw error
        availability.recordFailure()
        return local.explain(itemId, question).withOfflineWarning()
    }

    private fun Result<SupplyGuide>.withOfflineWarning(): Result<SupplyGuide> = map { guide ->
        guide.copy(warning = joinWarnings(guide.warning, OFFLINE_FALLBACK_MESSAGE))
    }
}

internal class ResilientSchoolAnswerGateway(
    private val remote: SchoolAnswerGateway,
    private val local: SchoolAnswerGateway,
    private val availability: RemoteAvailabilityGate,
) : SchoolAnswerGateway {
    override suspend fun answer(question: String): Result<SchoolAnswer> {
        if (!availability.canAttemptRemote()) return local.answer(question).withOfflineWarning()

        val remoteResult = remote.answer(question)
        remoteResult.getOrNull()?.let { result ->
            availability.recordSuccess()
            return Result.success(result)
        }
        val error = remoteResult.exceptionOrNull()
        if (error is CancellationException) throw error
        availability.recordFailure()
        return local.answer(question).withOfflineWarning()
    }

    private fun Result<SchoolAnswer>.withOfflineWarning(): Result<SchoolAnswer> = map { answer ->
        answer.copy(warning = joinWarnings(answer.warning, OFFLINE_FALLBACK_MESSAGE))
    }
}

private fun joinWarnings(first: String?, second: String): String =
    listOfNotNull(first?.takeIf(String::isNotBlank), second).joinToString(" ")

private const val OFFLINE_FALLBACK_MESSAGE =
    "PC 안내 서버 연결 없이 로봇에 저장된 승인 자료로 안내했습니다."
