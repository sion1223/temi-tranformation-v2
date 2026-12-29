package kr.hs.gwangyang.temidelivery.aiguide

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SchoolContactDirectoryTest {
    private val guide = java.io.File("../app/src/main/assets/school_guide.json").readText(Charsets.UTF_8)
    private val directory = SchoolContactDirectory.parse(guide)

    private fun phones(question: String) = directory.find(question).map(SchoolContact::phone)

    @Test
    fun `department name shows every number of that department head first`() {
        val found = directory.find("수리과학부 선생님 찾으러 왔어요")
        assertEquals(listOf("061-760-0662", "061-760-0663"), found.map(SchoolContact::phone))
        assertTrue(found.all { it.department == "수리과학부" })
        assertTrue(found.first().label.startsWith("부장"))
    }

    @Test
    fun `spacing and short names still find the department`() {
        assertEquals("061-760-0654", phones("자치 생활 안전부에 왔는데요").first())
        assertEquals("061-760-0669", phones("진로진학 선생님 만나러 왔어요").single())
        assertEquals("061-760-0646", phones("장학연구 담당 선생님").first())
    }

    @Test
    fun `homeroom finds the class teacher only`() {
        assertEquals(listOf("061-760-0623"), phones("2학년 3반 담임 선생님 만나러 왔어요"))
        assertEquals(listOf("061-760-0638"), phones("3 학년 8 반 선생님"))
    }

    @Test
    fun `grade office does not also match the main staff room`() {
        val found = directory.find("1학년 교무실 선생님 찾아요")
        assertTrue(found.all { it.department == "1학년부" })
        assertEquals("061-760-0614", found.first().phone)
    }

    @Test
    fun `duty words find the person in charge`() {
        assertEquals(listOf("061-760-0671"), phones("보건 선생님 어디 계세요"))
        assertEquals(listOf("061-760-0672"), phones("사서 선생님 찾으러 왔어요"))
        assertEquals(listOf("061-760-0607"), phones("급여 담당 찾아요"))
        assertTrue(phones("생활지도 선생님 찾아요").containsAll(listOf("061-760-0656", "061-760-0657")))
    }

    @Test
    fun `principal and vice principal`() {
        assertEquals(listOf("061-760-0600"), phones("교장 선생님 뵈러 왔습니다"))
        assertEquals(listOf("061-760-0602"), phones("교감선생님 계세요?"))
    }

    @Test
    fun `small talk shows no numbers`() {
        assertTrue(directory.find("오늘 날씨 어때").isEmpty())
        assertTrue(directory.find("수학 문제 하나 내 줘").isEmpty())
        assertTrue(directory.find("").isEmpty())
    }

    @Test
    fun `format lists department label and phone`() {
        val text = SchoolContactDirectory.format(directory.find("수리과학부"))
        assertTrue(text.contains("수리과학부 부장(화학)  061-760-0662"))
        assertEquals("", SchoolContactDirectory.format(emptyList()))
    }

    @Test
    fun `offline school answer speaks the head number and attaches contacts`() = runBlocking {
        val gateway = BundledSchoolAnswerGateway(teachers = emptyList(), contacts = directory)
        val answer = gateway.answer("교육정보부 선생님 찾으러 왔어요").getOrThrow()
        assertTrue(answer.answer.contains("061-760-0652"))
        assertEquals(2, answer.contacts.size)

        val unknown = gateway.answer("아무개 선생님 찾아요").getOrThrow()
        assertTrue(unknown.contacts.isEmpty())
        assertTrue(unknown.answer.contains("061-762-3338"))
    }

    @Test
    fun `guide without departments gives an empty directory`() {
        assertTrue(SchoolContactDirectory.parse("""{"schemaVersion":1,"places":[]}""").isEmpty)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `malformed phone is rejected`() {
        SchoolContactDirectory.parse(
            """{"schemaVersion":1,"departments":[{"name":"x부","contacts":[{"role":"부장","phone":"010 1234"}]}]}""",
        )
    }
}
