package kr.hs.gwangyang.temidelivery

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TemiBuiltinNluPolicyTest {
    @Test
    fun `non-motion temi features may be delegated`() {
        assertTrue(TemiBuiltinNluPolicy.canDelegate("오늘 날씨 알려 줘"))
        assertTrue(TemiBuiltinNluPolicy.canDelegate("지금 몇 시야?"))
        assertTrue(TemiBuiltinNluPolicy.canDelegate("소리 좀 키워 줘"))
    }

    @Test
    fun `motion-like text never reaches default NLU`() {
        assertFalse(TemiBuiltinNluPolicy.canDelegate("교무실로 이동해 줘"))
        assertFalse(TemiBuiltinNluPolicy.canDelegate("홈베이스로 돌아가"))
        assertFalse(TemiBuiltinNluPolicy.canDelegate("나를 따라와"))
        assertFalse(TemiBuiltinNluPolicy.canDelegate("turn left"))
    }
}
