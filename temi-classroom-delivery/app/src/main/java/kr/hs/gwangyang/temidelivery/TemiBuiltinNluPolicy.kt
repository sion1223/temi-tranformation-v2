package kr.hs.gwangyang.temidelivery

import java.util.Locale

/** Final fail-closed gate before untrusted model output reaches temi's default NLU. */
internal object TemiBuiltinNluPolicy {
    fun canDelegate(transcript: String): Boolean {
        val normalized = transcript.lowercase(Locale.ROOT).filter(Char::isLetterOrDigit)
        if (normalized.isEmpty()) return false
        return BLOCKED_MOTION_MARKERS.none(normalized::contains)
    }

    private val BLOCKED_MOTION_MARKERS = listOf(
        "홈베이스",
        "충전기로가",
        "충전소로가",
        "도크로가",
        "이동",
        "움직",
        "따라와",
        "따라오",
        "정지",
        "멈춰",
        "멈추",
        "복귀",
        "돌아가",
        "회전",
        "직진",
        "후진",
        "앞으로가",
        "뒤로가",
        "왼쪽으로가",
        "오른쪽으로가",
        "으로가",
        "로가",
        "에가",
        "로가줘",
        "으로가줘",
        "에가줘",
        "로가세요",
        "으로가세요",
        "에가세요",
        "goto",
        "move",
        "followme",
        "stopmoving",
        "returnhome",
        "turnleft",
        "turnright",
    )
}
