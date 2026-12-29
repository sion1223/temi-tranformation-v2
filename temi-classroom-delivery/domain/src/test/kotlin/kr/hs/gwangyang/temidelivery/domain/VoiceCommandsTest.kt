package kr.hs.gwangyang.temidelivery.domain

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceCommandInterpreterTest {
    private val interpreter = VoiceCommandInterpreter()

    @Test
    fun `button lead ins before the wake word do not become part of the saved name`() {
        val samples = mapOf(
            "가자. 찢었다. 정보 교사실로 가죠." to "정보 교사실",
            "진짜 정보 교사실로 가줘. 이거 영광 가는 거." to "정보 교사실",
            "누르고요. 태미야, 교장실까지 가줘." to "교장실",
            "이 버튼을 누르고 태미야, AI 융합실로 가 줘." to "AI 융합실",
            "누르고. 태미야, 정보 교사실로 가줘." to "정보 교사실",
            "오늘 12시까지— 태, 태미야, 정보 교사실로 가 줘." to "정보 교사실",
        )
        for ((speech, place) in samples) {
            assertEquals(speech, VoiceCommandInterpretation.Matched(VoiceRobotCommand.GoToSavedLocation(place)),
                interpreter.interpret(interpreter.commandPhrase(speech, samples.values.distinct()), samples.values.distinct()))
        }
    }

    @Test
    fun `mixed speech cannot trigger a saved location by substring`() {
        val places = listOf("정보 교사실", "교장실")
        for (speech in listOf("멈춰. 멈췄나?", "멈춰. 태미야, 정보 교사실로 가줘")) {
            assertEquals(VoiceCommandInterpretation.Matched(VoiceRobotCommand.StopMovement),
                interpreter.interpret(interpreter.commandPhrase(speech, places), places))
        }
        for (speech in listOf("교장실 또는 정보 교사실로 가줘",
            "저기 신정보 교사실로 가줘", "정보 교사실로 가줘. 취소", "정보 교사실로 가줘. 라고 했어",
            "어떻게 정보 교사실로 가죠?", "태미야 정보 교사실로 가줘 라고 말했어")) {
            assertTrue(speech, interpreter.interpret(interpreter.commandPhrase(speech, places), places) !is VoiceCommandInterpretation.Matched)
        }
    }

    @Test
    fun `negated movement requests stop the robot instead of moving it`() {
        val phrases = listOf(
            "따라오지 마",
            "따라오지 마세요",
            "테미야, 따라오지 마!",
            "나 따라오지 말아 줘",
            "그만 따라와",
            "따라오기 그만",
            "오지 마",
            "움직이지 마",
            "도서관으로 가지 마",
            "가만히 있어",
            "Don't follow me",
            // Transcripts temi logged on 2026-12-15 that used to be rejected.
            "그만 따라와.",
            "그만 따라와 줄래?",
            "따라오지 마.",
            "그만 움직여",
        )

        phrases.forEach { phrase ->
            assertEquals(
                phrase,
                VoiceCommandInterpretation.Matched(VoiceRobotCommand.StopMovement),
                interpreter.interpret(phrase, listOf("도서관")),
            )
        }
    }

    @Test
    fun `negations of other verbs are not movement commands`() {
        listOf("걱정하지 마", "잊지 마", "울지 마").forEach { phrase ->
            assertEquals(phrase, VoiceCommandInterpretation.NotACommand, interpreter.interpret(phrase, emptyList()))
        }
    }

    @Test
    fun `take me there requests go to the saved location`() {
        val phrases = listOf(
            "도서관으로 데려다줘",
            "도서관으로 데려와 줘",
            "나를 도서관으로 데려다 주세요",
            "날 도서관까지 데려가 줘",
            "도서관 데려다줘",
            "도서관으로 안내해 줘",
            "테미야 도서관으로 데려다줘",
            "Take me to the 도서관",
        )

        phrases.forEach { phrase ->
            assertEquals(
                phrase,
                VoiceCommandInterpretation.Matched(VoiceRobotCommand.GoToSavedLocation("도서관")),
                interpreter.interpret(phrase, listOf("도서관")),
            )
        }
        assertEquals(
            VoiceCommandInterpretation.Matched(VoiceRobotCommand.GoToHomeBase),
            interpreter.interpret("홈베이스로 데려다줘", emptyList()),
        )
        assertEquals(VoiceCommandInterpretation.NotACommand, interpreter.interpret("나를 데려다줘", emptyList()))
        assertEquals(VoiceCommandInterpretation.NotACommand, interpreter.interpret("선생님 데려와", emptyList()))
    }

    @Test
    fun `commands said after the call word are still matched`() {
        assertEquals(
            VoiceCommandInterpretation.Matched(VoiceRobotCommand.FollowMe),
            interpreter.interpret("테미야, 따라와 줘", emptyList()),
        )
        assertEquals(
            VoiceCommandInterpretation.Matched(VoiceRobotCommand.StopMovement),
            interpreter.interpret("테미야 멈춰", emptyList()),
        )
    }

    @Test
    fun `Korean home base commands are matched explicitly`() {
        val phrases = listOf(
            "홈베이스로 가",
            "홈 베이스로 이동해 줘",
            "충전기로 가 주세요",
            "충전하러 가",
            "홈베이스로 가세요",
        )

        phrases.forEach { phrase ->
            assertEquals(
                VoiceCommandInterpretation.Matched(VoiceRobotCommand.GoToHomeBase),
                interpreter.interpret(phrase, emptyList()),
            )
        }
    }

    @Test
    fun `observed temi ASR home base variants are matched explicitly`() {
        val phrases = listOf(
            "홈베이스로.",
            "본베이스로.",
            "본베이스로 가",
        )

        phrases.forEach { phrase ->
            assertEquals(
                VoiceCommandInterpretation.Matched(VoiceRobotCommand.GoToHomeBase),
                interpreter.interpret(phrase, emptyList()),
            )
        }
    }

    @Test
    fun `English home base command is matched ignoring punctuation and case`() {
        assertEquals(
            VoiceCommandInterpretation.Matched(VoiceRobotCommand.GoToHomeBase),
            interpreter.interpret("Go to Home Base!", emptyList()),
        )
    }

    @Test
    fun `saved location command resolves to the canonical temi name`() {
        assertEquals(
            VoiceCommandInterpretation.Matched(
                VoiceRobotCommand.GoToSavedLocation("과학실-A"),
            ),
            interpreter.interpret("과학실 A로 이동해 주세요", listOf("과학실-A", "교탁")),
        )
    }

    @Test
    fun `unknown navigation destination is rejected instead of becoming a question`() {
        assertTrue(
            interpreter.interpret("교무실로 가", listOf("교탁")) is
                VoiceCommandInterpretation.UnknownDestination,
        )
    }

    @Test
    fun `ordinary questions mentioning home base do not move the robot`() {
        assertEquals(
            VoiceCommandInterpretation.NotACommand,
            interpreter.interpret("홈베이스가 어디에 있나요?", emptyList()),
        )
        assertEquals(
            VoiceCommandInterpretation.NotACommand,
            interpreter.interpret("본베이스가 무슨 뜻인가요?", emptyList()),
        )
    }

    @Test
    fun `ordinary Korean text ending in ga particle is not treated as navigation`() {
        assertEquals(
            VoiceCommandInterpretation.NotACommand,
            interpreter.interpret("진로 상담 담당자가?", listOf("상담실")),
        )
    }

    @Test
    fun `stop and follow commands are matched`() {
        assertEquals(
            VoiceCommandInterpretation.Matched(VoiceRobotCommand.StopMovement),
            interpreter.interpret("멈춰 주세요", emptyList()),
        )
        assertEquals(
            VoiceCommandInterpretation.Matched(VoiceRobotCommand.FollowMe),
            interpreter.interpret("나를 따라와", emptyList()),
        )
    }
}

class HandleVoiceCommandUseCaseTest {
    @Test
    fun `home command cancels an active delivery before navigating home slowly`() {
        val gateway = FakeRobotGateway(locations = listOf("배부-1", "교탁"))
        val coordinator = coordinatorFor(gateway)
        coordinator.start(route())
        val useCase = HandleVoiceCommandUseCase(VoiceCommandInterpreter(), coordinator, gateway)

        val result = useCase("홈베이스로 가", movementControlsEnabled = true)

        assertTrue(result is VoiceCommandResult.Executed)
        assertEquals(DeliveryPhase.CANCELLED, coordinator.state.value.phase)
        assertEquals(1, gateway.stopMovementCalls)
        assertEquals(
            Destination.SavedLocation("home base", "홈베이스"),
            gateway.navigationRequests.last().destination,
        )
        assertEquals(DeliverySpeed.VERY_SLOW, gateway.navigationRequests.last().speed)
    }

    @Test
    fun `movement commands respect the delivery controls setting`() {
        val gateway = FakeRobotGateway()
        val useCase = useCaseFor(gateway)

        val result = useCase("홈베이스로 가", movementControlsEnabled = false)

        assertTrue(result is VoiceCommandResult.Rejected)
        assertTrue(gateway.navigationRequests.isEmpty())
    }

    @Test
    fun `voice stop remains available when movement controls are disabled`() {
        val gateway = FakeRobotGateway()
        val useCase = useCaseFor(gateway)

        val result = useCase("멈춰", movementControlsEnabled = false)

        assertTrue(result is VoiceCommandResult.Executed)
        assertEquals(1, gateway.stopMovementCalls)
    }

    @Test
    fun `saved location and follow commands call the robot gateway`() {
        val gateway = FakeRobotGateway(locations = listOf("도서관"))
        val useCase = useCaseFor(gateway)

        val locationResult = useCase("도서관으로 가", movementControlsEnabled = true)
        val followResult = useCase("나를 따라와", movementControlsEnabled = true)

        assertTrue(locationResult is VoiceCommandResult.Executed)
        assertEquals(Destination.SavedLocation("도서관"), gateway.navigationRequests.single().destination)
        assertTrue(followResult is VoiceCommandResult.Executed)
        assertEquals(listOf(DeliverySpeed.VERY_SLOW), gateway.followRequests)
    }

    @Test
    fun `movement is not restarted by voice while emergency stopped`() {
        val gateway = FakeRobotGateway(locations = listOf("배부-1", "교탁"))
        val coordinator = coordinatorFor(gateway)
        coordinator.start(route())
        coordinator.emergencyStop()
        val requestsBeforeCommand = gateway.navigationRequests.size
        val useCase = HandleVoiceCommandUseCase(VoiceCommandInterpreter(), coordinator, gateway)

        val result = useCase("홈베이스로 가", movementControlsEnabled = true)

        assertTrue(result is VoiceCommandResult.Rejected)
        assertEquals(requestsBeforeCommand, gateway.navigationRequests.size)
    }

    @Test
    fun `AI commands run without matching the spoken phrase list`() {
        val gateway = FakeRobotGateway(locations = listOf("도서관"))
        val useCase = useCaseFor(gateway)

        val location = useCase.execute(VoiceRobotCommand.GoToSavedLocation(" 도서관 "), movementControlsEnabled = true)
        val follow = useCase.execute(VoiceRobotCommand.FollowMe, movementControlsEnabled = true)
        val home = useCase.execute(VoiceRobotCommand.GoToSavedLocation("충전기"), movementControlsEnabled = true)

        assertTrue(location is VoiceCommandResult.Executed)
        assertTrue(follow is VoiceCommandResult.Executed)
        assertTrue(home is VoiceCommandResult.Executed)
        assertEquals(
            listOf(Destination.SavedLocation("도서관"), Destination.SavedLocation("home base", "홈베이스")),
            gateway.navigationRequests.map { it.destination },
        )
    }

    @Test
    fun `AI commands still need the setting and a place on the map, but stop always runs`() {
        val gateway = FakeRobotGateway(locations = listOf("도서관"))
        val useCase = useCaseFor(gateway)

        assertTrue(useCase.execute(VoiceRobotCommand.FollowMe, movementControlsEnabled = false) is VoiceCommandResult.Rejected)
        assertTrue(useCase.execute(VoiceRobotCommand.GoToSavedLocation("체육관"), movementControlsEnabled = true)
            is VoiceCommandResult.Rejected)
        assertTrue(useCase.execute(VoiceRobotCommand.StopMovement, movementControlsEnabled = false) is VoiceCommandResult.Executed)
        assertTrue(gateway.navigationRequests.isEmpty())
        assertTrue(gateway.followRequests.isEmpty())
    }

    private fun useCaseFor(gateway: FakeRobotGateway): HandleVoiceCommandUseCase {
        val coordinator = coordinatorFor(gateway)
        return HandleVoiceCommandUseCase(VoiceCommandInterpreter(), coordinator, gateway)
    }

    private fun coordinatorFor(gateway: FakeRobotGateway) = DeliveryCoordinator(
        robotGateway = gateway,
        scope = CoroutineScope(Dispatchers.Unconfined),
    )

    private fun route() = DeliveryRoute(
        name = "테스트 배부",
        stops = listOf(
            DeliveryStop(
                id = "one",
                destination = Destination.SavedLocation("배부-1"),
                recipient = "1모둠",
                supply = "교재",
                quantity = 1,
            ),
        ),
        returnDestination = Destination.SavedLocation("교탁"),
    )

    private data class NavigationRequest(
        val destination: Destination,
        val speed: DeliverySpeed,
        val highAccuracyArrival: Boolean,
    )

    private class FakeRobotGateway(
        ready: Boolean = true,
        locations: List<String> = emptyList(),
    ) : RobotGateway {
        override val isReady = MutableStateFlow(ready)
        override val savedLocations = MutableStateFlow(locations)
        override val navigationEvents: Flow<NavigationEvent> = emptyFlow()
        val navigationRequests = mutableListOf<NavigationRequest>()
        val followRequests = mutableListOf<DeliverySpeed>()
        var stopMovementCalls = 0
            private set

        override fun refreshRobotState() = Unit

        override fun currentPose(): RobotPose? = null

        override fun navigateTo(
            destination: Destination,
            speed: DeliverySpeed,
            highAccuracyArrival: Boolean,
        ) {
            navigationRequests += NavigationRequest(destination, speed, highAccuracyArrival)
        }

        override fun stopMovement() {
            stopMovementCalls += 1
        }

        override fun followMe(speed: DeliverySpeed) {
            followRequests += speed
        }

        override fun speak(text: String) = Unit

        override fun startDefaultNlu(text: String) = Unit
    }
}
