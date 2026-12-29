package kr.hs.gwangyang.temidelivery.aiguide

import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.util.Locale

/** One phone line from the school homepage's staff page, ready to show on screen. */
data class SchoolContact(
    val department: String,
    val label: String,
    val phone: String,
)

/**
 * Finds department phone numbers in school_guide.json without a network or a model, so
 * "수리과학부 선생님 찾으러 왔어요" always shows the same numbers the homepage lists.
 */
class SchoolContactDirectory internal constructor(
    private val departments: List<Department>,
) {
    internal data class Entry(
        val role: String,
        val subject: String,
        val duty: String,
        val classRoom: String,
        val phone: String,
    )

    internal data class Department(
        val name: String,
        val aliases: List<String>,
        val keywords: List<String>,
        val entries: List<Entry>,
    )

    val isEmpty: Boolean get() = departments.isEmpty()

    fun find(question: String): List<SchoolContact> {
        val text = compact(question)
        if (text.isEmpty() || departments.isEmpty()) return emptyList()

        findHomeroom(text)?.let { return listOf(it) }

        val named = departmentsNamedIn(text)
        if (named.isNotEmpty()) {
            return named.flatMap { department -> department.entries.map { it.toContact(department) } }
                .distinct()
                .take(MAX_CONTACTS)
        }

        if (INTENT_WORDS.none(text::contains)) return emptyList()

        val byDuty = matchingEntries(text) { entry -> dutyWords(entry) }
        if (byDuty.isNotEmpty()) return byDuty

        val byKeyword = departments.filter { department ->
            department.keywords.any { keyword -> compact(keyword).let { it.length >= 2 && text.contains(it) } }
        }
        if (byKeyword.isNotEmpty()) {
            return byKeyword.flatMap { department -> department.entries.map { it.toContact(department) } }
                .distinct()
                .take(MAX_CONTACTS)
        }

        return matchingEntries(text) { entry -> listOf(entry.subject) }
    }

    private fun findHomeroom(text: String): SchoolContact? {
        val match = HOMEROOM.find(text) ?: return null
        val classRoom = "${match.groupValues[1]}-${match.groupValues[2]}"
        for (department in departments) {
            val entry = department.entries.firstOrNull { it.classRoom == classRoom } ?: continue
            return entry.toContact(department)
        }
        return null
    }

    /** A key that sits inside a longer matched key of another department loses: 교무실 vs 1학년 교무실. */
    private fun departmentsNamedIn(text: String): List<Department> {
        val hits = departments.mapNotNull { department ->
            (listOf(department.name) + department.aliases)
                .map(::compact)
                .filter { it.length >= 2 && text.contains(it) }
                .maxByOrNull(String::length)
                ?.let { department to it }
        }
        return hits.filter { (department, key) ->
            hits.none { (other, otherKey) -> other !== department && otherKey.length > key.length && otherKey.contains(key) }
        }.map { it.first }
    }

    private fun matchingEntries(text: String, words: (Entry) -> List<String>): List<SchoolContact> =
        departments.flatMap { department ->
            department.entries
                .filter { entry -> words(entry).map(::compact).any { it.length >= 2 && text.contains(it) } }
                .map { it.toContact(department) }
        }.distinct().take(MAX_CONTACTS)

    private fun dutyWords(entry: Entry): List<String> =
        (entry.role.split(WORD_SEPARATORS) + entry.duty.split(WORD_SEPARATORS))
            .map(String::trim)
            .filter { it.length >= 2 && it !in GENERIC_ROLES && it.none(Char::isDigit) }

    private fun Entry.toContact(department: Department): SchoolContact {
        val details = listOf(subject, duty).filter(String::isNotBlank).joinToString(", ")
        val label = if (classRoom.isNotBlank()) {
            "$classRoom 담임" + listOf(role, subject).filter(String::isNotBlank)
                .joinToString(", ").let { if (it.isEmpty()) "" else "($it)" }
        } else {
            role + if (details.isEmpty()) "" else "($details)"
        }
        return SchoolContact(department = department.name, label = label, phone = phone)
    }

    companion object {
        val EMPTY = SchoolContactDirectory(emptyList())

        private const val MAX_CONTACTS = 10
        private val HOMEROOM = Regex("([1-3])학년([1-8])반")
        private val WORD_SEPARATORS = Regex("[/()·,\\s]+")
        private val NON_WORD = Regex("[^\\p{L}\\p{N}]+")
        private val GENERIC_ROLES = setOf(
            "부장", "기획", "기획1", "기획2", "교사", "수업", "주무관", "행정사무원", "대표", "교무실", "행정실",
        )
        private val INTENT_WORDS = listOf(
            "선생", "쌤", "교사", "담당", "담임", "부장", "찾", "연락", "전화", "번호", "만나", "왔", "뵈", "상담", "문의",
        )

        /** Throws when the guide is malformed, so the caller can fall back to [EMPTY]. */
        fun parse(schoolGuideJson: String): SchoolContactDirectory {
            val root = JSONObject(schoolGuideJson)
            require(root.optInt("schemaVersion", -1) == 1) { "지원하지 않는 학교 안내 자료입니다." }
            val array = root.optJSONArray("departments") ?: return EMPTY
            val departments = array.objects().map { department ->
                Department(
                    name = department.getString("name").trim(),
                    aliases = department.optJSONArray("aliases").strings(),
                    keywords = department.optJSONArray("keywords").strings(),
                    entries = department.getJSONArray("contacts").objects().map { contact ->
                        val phone = contact.getString("phone").trim()
                        require(PHONE.matches(phone)) { "학교 안내 자료의 전화번호 형식이 올바르지 않습니다: $phone" }
                        Entry(
                            role = contact.optString("role").trim(),
                            subject = contact.optString("subject").trim(),
                            duty = contact.optString("duty").trim(),
                            classRoom = contact.optString("class").trim(),
                            phone = phone,
                        )
                    },
                )
            }.filter { it.name.isNotEmpty() && it.entries.isNotEmpty() }
            return SchoolContactDirectory(departments)
        }

        /** The block shown under an answer; empty when nothing matched. */
        fun format(contacts: List<SchoolContact>): String = if (contacts.isEmpty()) "" else buildString {
            append("☎ 전화 연락처 (학교 홈페이지 교직원소개 기준)")
            contacts.forEach { append("\n• ${it.department} ${it.label}  ${it.phone}") }
        }

        internal fun compact(value: String): String = Normalizer
            .normalize(value, Normalizer.Form.NFKC)
            .lowercase(Locale.KOREAN)
            .replace(NON_WORD, "")

        private val PHONE = Regex("^0\\d{1,2}-\\d{3,4}-\\d{4}$")

        private fun JSONArray?.strings(): List<String> = buildList {
            if (this@strings == null) return@buildList
            for (index in 0 until length()) optString(index).trim().takeIf(String::isNotEmpty)?.let(::add)
        }

        private fun JSONArray.objects(): List<JSONObject> = buildList {
            for (index in 0 until length()) add(getJSONObject(index))
        }
    }
}
