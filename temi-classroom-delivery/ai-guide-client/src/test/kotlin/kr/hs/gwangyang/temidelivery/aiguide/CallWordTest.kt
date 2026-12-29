package kr.hs.gwangyang.temidelivery.aiguide

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CallWordTest {
    @Test
    fun `returns the command after the call word in its common spellings`() {
        assertEquals("노래 틀어줘", CallWord.commandAfter("테미야 노래 틀어줘."))
        assertEquals("지금 뭐 하고 있어", CallWord.commandAfter("테미야, 지금 뭐 하고 있어?"))
        assertEquals("홈베이스로 가죠", CallWord.commandAfter("태미야, 홈베이스로 가죠."))
    }

    @Test
    fun `only a complete wake word with a command in one clip activates`() {
        for (text in listOf("테미야!", "태미야…", "테미야 테미야", "테미야", "멈춰", "테미", "테미 멈춰",
            "태민이야, 뭐 하니?", "하이 테미 멈춰", "Hey temi, stop", "테미야말로 최고야")) {
            assertNull(text, CallWord.commandAfter(text))
        }
    }

    @Test
    fun `speech that is not addressed to temi is not a call`() {
        assertNull(CallWord.commandAfter("어제 학원 끝나고 편의점 갔는데"))
        assertNull(CallWord.commandAfter("테미는 지금 뭐 하는 거야?"))
        assertNull(CallWord.commandAfter("저 로봇 이름이 테미야"))
        assertNull(CallWord.commandAfter("테미가 움직인다"))
        assertNull(CallWord.commandAfter(""))
    }
}
