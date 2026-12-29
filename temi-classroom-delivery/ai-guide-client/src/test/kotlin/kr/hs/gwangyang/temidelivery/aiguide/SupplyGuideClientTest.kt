package kr.hs.gwangyang.temidelivery.aiguide

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress

class SupplyGuideClientTest {
    @Test
    fun `Gemini robot command route carries the structured command`() {
        fun parse(json: String) = BazeVoiceRoutingGateway.parseGeminiRoute(json, "교무실로 데려다줄래", 1000, "m")

        val goTo = parse("""{"destination":"robot_command","answer":"","deviceCommand":null,
            "robotCommand":{"action":"go_to","location":"교무실"}}""")
        val stop = parse("""{"destination":"robot_command","answer":"","deviceCommand":null,
            "robotCommand":{"action":"stop","location":null}}""")
        val answer = parse("""{"destination":"assistant","answer":"안녕하세요","deviceCommand":null,
            "robotCommand":{"action":"stop","location":null}}""")

        assertEquals(AiRobotCommand(RobotCommandAction.GO_TO, "교무실"), goTo.robotCommand)
        assertEquals(AiRobotCommand(RobotCommandAction.STOP), stop.robotCommand)
        assertEquals(null, answer.robotCommand)
    }

    @Test
    fun `bundled school guide parses and keeps visit purposes`() {
        val raw = java.io.File("../app/src/main/assets/school_guide.json").readText(Charsets.UTF_8)
        val compact = JSONObject(SupplyGuideClientFactory.parseSchoolGuide(raw))

        assertTrue(compact.getJSONArray("places").length() > 5)
        assertTrue(compact.getJSONArray("visitPurposes").length() > 5)
        assertEquals("광양고등학교", compact.getJSONObject("school").getString("name"))
    }

    @Test
    fun `voice routing sends the school guide and today's date to Gemini`() = runBlocking {
        val bodies = mutableListOf<String>()
        val requests = mutableListOf<String>()
        var heard = "행정실은 어디서 뭐 해요"
        var decision = ""
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/audio/transcriptions/") { exchange ->
                requests += exchange.requestMethod + " " + exchange.requestURI.rawPath
                val response = when (requests.size) {
                    1 -> {
                        bodies += exchange.requestBody.use { it.readBytes().toString(Charsets.UTF_8) }
                        """{"operation_id":"job/1"}"""
                    }
                    2 -> """{"status":"processing"}"""
                    else -> """{"status":"completed","text":"$heard"}"""
                }.toByteArray()
                exchange.sendResponseHeaders(200, response.size.toLong())
                exchange.responseBody.use { it.write(response) }
            }
            createContext("/gemini/v1beta/models/") { exchange ->
                bodies += exchange.requestBody.use { it.readBytes().toString(Charsets.UTF_8) }
                val text =
                    """{$decision"destination":"assistant","deviceCommand":null,"answer":"행정실은 방문객 접수를 해요."}"""
                val bytes = JSONObject().put("candidates", org.json.JSONArray().put(JSONObject().put("content",
                    JSONObject().put("parts", org.json.JSONArray().put(JSONObject().put("text", text))))))
                    .toString().toByteArray(Charsets.UTF_8)
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }
        try {
            val gateway = BazeVoiceRoutingGateway(
                BazeDirectClient("test-key", "http://127.0.0.1:${server.address.port}"),
                schoolGuideJson = """{"schemaVersion":1,"places":[{"name":"행정실"}]}""",
                today = { java.time.LocalDate.of(2026, 11, 13) },
            )
            val route = gateway.routeWav(ByteArray(3_244)).getOrThrow()

            assertEquals(VoiceRouteDestination.ASSISTANT, route.destination)
            assertEquals("행정실은 방문객 접수를 해요.", route.answer)
            assertEquals(listOf("POST /audio/transcriptions/", "GET /audio/transcriptions/job%2F1/",
                "GET /audio/transcriptions/job%2F1/"), requests)
            assertTrue(bodies.first().contains("name=\"model\"\r\n\r\nstt-async-v6\r\n"))
            assertTrue(bodies.first().contains("Content-Type: audio/wav"))
            assertTrue(bodies[1].contains("행정실은 어디서 뭐 해요"))
            val routing = JSONObject(bodies[1])
            val system = routing.getJSONObject("systemInstruction").getJSONArray("parts")
                .getJSONObject(0).getString("text")
            assertTrue(system.contains("학교 안내 자료:"))
            assertTrue(system.contains("\"name\":\"행정실\""))
            val user = JSONObject(routing.getJSONArray("contents").getJSONObject(0)
                .getJSONArray("parts").getJSONObject(0).getString("text"))
            assertEquals("2026-11-13", user.getString("today"))
            suspend fun ambient(clip: String): Result<VoiceRoute> {
                requests.clear()
                heard = clip
                return gateway.routeWavIfCalled(ByteArray(3244))
            }
            for (clip in listOf("테미야!", "홈베이스로 가", "태민이야, 움직여")) {
                assertTrue(ambient(clip).exceptionOrNull() is NotCalledException)
            }
            val quote = "테미야 행정실 어디야 이렇게 물어봐"
            assertTrue(ambient(quote).exceptionOrNull() is NotCalledException)
            assertTrue(bodies.last().contains(quote))
            assertTrue(bodies.last().contains("addressedToTemi"))
            decision = """"addressedToTemi":false,"""
            assertTrue(ambient(quote).exceptionOrNull() is NotCalledException)
            decision = """"addressedToTemi":true,"""
            assertTrue(ambient("테미야 행정실 어디야").isSuccess)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `config parser reads an enabled backend`() {
        val config = SupplyGuideClientFactory.parseConfig(
            JSONObject(
                """
                {
                  "schemaVersion": 1,
                  "enabled": true,
                  "baseUrl": "http://192.168.0.10:8787/",
                  "clientToken": "classroom"
                }
                """.trimIndent(),
            ),
        )

        assertTrue(config.enabled)
        assertEquals("http://192.168.0.10:8787/", config.baseUrl)
        assertEquals("classroom", config.clientToken)
    }

    @Test
    fun `HTTP client maps legacy OpenAI source to Luna and sends its token`() = runBlocking {
        var authorization: String? = null
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/api/v1/guides") { exchange ->
                authorization = exchange.requestHeaders.getFirst("Authorization")
                exchange.requestBody.use { it.readBytes() }
                val response = """
                    {
                      "success": true,
                      "data": {
                        "itemId": "science-kit",
                        "itemName": "과학 실험 키트",
                        "explanation": "선생님의 안내에 따라 사용하세요.",
                        "source": "openai",
                        "model": "gpt-5.6-luna",
                        "warning": null
                      }
                    }
                """.trimIndent().toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, response.size.toLong())
                exchange.responseBody.use { it.write(response) }
            }
            start()
        }

        try {
            val gateway = HttpSupplyGuideGateway(
                SupplyGuideClientConfig(
                    enabled = true,
                    baseUrl = "http://127.0.0.1:${server.address.port}",
                    clientToken = "robot-token",
                ),
            )

            val result = gateway.explain("science-kit").getOrThrow()

            assertEquals("Bearer robot-token", authorization)
            assertEquals(SupplyGuideSource.LUNA, result.source)
            assertEquals("gpt-5.6-luna", result.model)
            assertEquals("선생님의 안내에 따라 사용하세요.", result.explanation)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `guide parser distinguishes NVIDIA NIM and Luna sources`() {
        val gateway = HttpSupplyGuideGateway(
            SupplyGuideClientConfig(
                enabled = true,
                baseUrl = "http://127.0.0.1:8787",
                clientToken = "",
            ),
        )

        val nim = gateway.parseGuide(guideResponse("nvidia_nim", "deepseek-ai/deepseek-v4-flash-0731"))
        val luna = gateway.parseGuide(guideResponse("luna", "gpt-5.6-luna"))

        assertEquals(SupplyGuideSource.NVIDIA_NIM, nim.source)
        assertEquals(SupplyGuideSource.LUNA, luna.source)
    }

    @Test
    fun `school answer client sends a role question and parses teacher matches`() = runBlocking {
        var authorization: String? = null
        var requestQuestion: String? = null
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/api/v1/school/answers") { exchange ->
                authorization = exchange.requestHeaders.getFirst("Authorization")
                requestQuestion = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
                    .getString("question")
                val response = """
                    {
                      "success": true,
                      "data": {
                        "answer": "진로 상담은 김진로 선생님을 찾아가세요.",
                        "source": "nvidia_nim",
                        "model": "deepseek-ai/deepseek-v4-flash-0731",
                        "warning": null,
                        "matches": [
                          {
                            "id": "career-counselor",
                            "name": "김진로",
                            "title": "교사",
                            "department": "진로상담부",
                            "location": "진로상담실",
                            "responsibilities": ["진로 상담", "진학 상담"]
                          }
                        ]
                      }
                    }
                """.trimIndent().toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, response.size.toLong())
                exchange.responseBody.use { it.write(response) }
            }
            start()
        }

        try {
            val gateway = HttpSchoolAnswerGateway(
                SupplyGuideClientConfig(
                    enabled = true,
                    baseUrl = "http://127.0.0.1:${server.address.port}",
                    clientToken = "robot-token",
                ),
            )

            val result = gateway.answer("진로 상담은 어떤 선생님을 찾아야 해?").getOrThrow()

            assertEquals("Bearer robot-token", authorization)
            assertEquals("진로 상담은 어떤 선생님을 찾아야 해?", requestQuestion)
            assertEquals(SupplyGuideSource.NVIDIA_NIM, result.source)
            assertEquals("김진로", result.matches.single().name)
            assertEquals(listOf("진로 상담", "진학 상담"), result.matches.single().responsibilities)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `voice routing client sends raw WAV and parses the LLM destination`() = runBlocking {
        var authorization: String? = null
        var contentType: String? = null
        var audioSize = 0
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/api/v1/voice/route") { exchange ->
                authorization = exchange.requestHeaders.getFirst("Authorization")
                contentType = exchange.requestHeaders.getFirst("Content-Type")
                audioSize = exchange.requestBody.use { it.readBytes().size }
                val response = """
                    {
                      "success": true,
                      "data": {
                        "transcript": "진로 상담 선생님을 찾아 주세요.",
                        "destination": "school_assistant",
                        "model": "gpt-audio-1.5",
                        "durationMs": 850,
                        "warning": null
                      }
                    }
                """.trimIndent().toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, response.size.toLong())
                exchange.responseBody.use { it.write(response) }
            }
            start()
        }

        try {
            val gateway = HttpVoiceRoutingGateway(
                SupplyGuideClientConfig(
                    enabled = true,
                    baseUrl = "http://127.0.0.1:${server.address.port}",
                    clientToken = "robot-token",
                ),
            )
            val wav = ByteArray(144) { index -> index.toByte() }

            val result = gateway.routeWav(wav).getOrThrow()

            assertEquals("Bearer robot-token", authorization)
            assertEquals("audio/wav", contentType)
            assertEquals(wav.size, audioSize)
            assertEquals("진로 상담 선생님을 찾아 주세요.", result.transcript)
            assertEquals(VoiceRouteDestination.SCHOOL_ASSISTANT, result.destination)
            assertEquals("gpt-audio-1.5", result.model)
            assertEquals(850, result.durationMs)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `bundled supply guide works without a remote server`() = runBlocking {
        val data = bundledData()
        val gateway = BundledSupplyGuideGateway(data.items)

        val result = gateway.explain("science-kit").getOrThrow()

        assertEquals(SupplyGuideSource.LOCAL_DEVICE, result.source)
        assertTrue(result.explanation.contains("1단계"))
        assertTrue(result.explanation.contains("맛보지 않습니다"))
    }

    @Test
    fun `bundled directory searches only public staff`() = runBlocking {
        val data = bundledData()
        val gateway = BundledSchoolAnswerGateway(data.teachers)

        val career = gateway.answer("진로 상담 선생님을 찾아 주세요").getOrThrow()
        val privateRole = gateway.answer("비공개 업무 담당자를 찾아 주세요").getOrThrow()

        assertEquals(SupplyGuideSource.LOCAL_DEVICE, career.source)
        assertEquals("김진로", career.matches.single().name)
        assertTrue(career.answer.contains("진로상담실"))
        assertTrue(privateRole.matches.isEmpty())
        assertFalse(privateRole.answer.contains("내부교사"))
    }

    @Test
    fun `remote failure falls back to bundled data and opens circuit`() = runBlocking {
        val data = bundledData()
        var remoteCalls = 0
        var remoteSchoolCalls = 0
        val availability = RemoteAvailabilityGate(retryDelayMillis = 60_000) { 1_000 }
        val remote = object : SupplyGuideGateway {
            override suspend fun explain(itemId: String, question: String?): Result<SupplyGuide> {
                remoteCalls += 1
                return Result.failure(IllegalStateException("PC is off"))
            }
        }
        val gateway = ResilientSupplyGuideGateway(
            remote = remote,
            local = BundledSupplyGuideGateway(data.items),
            availability = availability,
        )
        val schoolGateway = ResilientSchoolAnswerGateway(
            remote = object : SchoolAnswerGateway {
                override suspend fun answer(question: String): Result<SchoolAnswer> {
                    remoteSchoolCalls += 1
                    return Result.failure(IllegalStateException("PC is off"))
                }
            },
            local = BundledSchoolAnswerGateway(data.teachers),
            availability = availability,
        )

        val first = gateway.explain("science-kit").getOrThrow()
        val second = gateway.explain("science-kit").getOrThrow()
        val school = schoolGateway.answer("진로 상담 담당자").getOrThrow()

        assertEquals(1, remoteCalls)
        assertEquals(0, remoteSchoolCalls)
        assertEquals(SupplyGuideSource.LOCAL_DEVICE, first.source)
        assertTrue(first.warning.orEmpty().contains("PC 안내 서버 연결 없이"))
        assertEquals(SupplyGuideSource.LOCAL_DEVICE, second.source)
        assertEquals("김진로", school.matches.single().name)
    }

    private fun bundledData(): BundledGuideData = BundledGuideDataParser.parse(
        supplyCatalogJson = """
            {
              "schemaVersion": 1,
              "items": [
                {
                  "id": "science-kit",
                  "name": "과학 실험 키트",
                  "shortDescription": "관찰 실험 준비물입니다.",
                  "usageSteps": ["내용물을 확인합니다."],
                  "safetyNotes": ["재료를 맛보지 않습니다."]
                }
              ]
            }
        """.trimIndent(),
        staffDirectoryJson = """
            {
              "schemaVersion": 1,
              "staff": [
                {
                  "id": "career-teacher",
                  "name": "김진로",
                  "title": "진로 교사",
                  "subjects": ["진로"],
                  "responsibilities": ["진로 상담", "진학 상담"],
                  "department": "진로상담부",
                  "location": "진로상담실",
                  "aliases": ["진로쌤"],
                  "visibility": "public"
                },
                {
                  "id": "internal-teacher",
                  "name": "내부교사",
                  "title": "교사",
                  "subjects": ["비공개"],
                  "responsibilities": ["비공개 업무"],
                  "department": "내부",
                  "location": "비공개",
                  "aliases": [],
                  "visibility": "internal"
                }
              ]
            }
        """.trimIndent(),
    )

    private fun guideResponse(source: String, model: String): String = """
        {
          "success": true,
          "data": {
            "itemId": "science-kit",
            "itemName": "과학 실험 키트",
            "explanation": "안전하게 사용하세요.",
            "source": "$source",
            "model": "$model",
            "warning": null
          }
        }
    """.trimIndent()
}
