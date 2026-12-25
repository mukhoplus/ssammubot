package com.mukho.ssammubot.service.impl

import com.fasterxml.jackson.databind.ObjectMapper
import com.mukho.ssammubot.client.GeminiClient
import com.mukho.ssammubot.client.GeminiClientImpl
import com.mukho.ssammubot.model.ResponseDto
import com.mukho.ssammubot.model.SundayMapleGeminiResult
import com.mukho.ssammubot.model.SundayMapleInfo
import com.mukho.ssammubot.service.ApiLogService
import com.mukho.ssammubot.service.RedisService
import com.mukho.ssammubot.utils.CryptoUtil
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.web.reactive.function.client.ClientRequest
import org.springframework.web.reactive.function.client.ClientResponse
import org.springframework.web.reactive.function.client.ExchangeFunction
import org.springframework.web.reactive.function.client.WebClient
import reactor.core.publisher.Mono
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.time.Clock
import java.time.Duration
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class NexonServiceImplTest {

    data class LogEntry(
        val apiName: String,
        val parameters: Map<String, Any?>,
        val result: Any?,
        val processingTime: Long,
        val error: String?
    )

    class FakeRedisService : RedisService {
        val ocidStore = ConcurrentHashMap<String, String>()
        val historyStore = ConcurrentHashMap<Pair<String, String>, String>()
        val levelExpStore = ConcurrentHashMap<Pair<String, String>, Pair<Int, Long>>()
        @Volatile var sundayMapleJson: String? = null
        @Volatile var sundayMapleTtl: Duration? = null
        val sundayDeleteCount = AtomicInteger(0)

        override fun saveOcid(characterName: String, ocid: String) {
            ocidStore[characterName] = ocid
        }

        override fun getOcid(characterName: String): String? = ocidStore[characterName]

        override fun deleteOcid(characterName: String) {
            ocidStore.remove(characterName)
        }

        override fun saveHistory(characterName: String, date: String, value: String) {
            historyStore[characterName to date] = value
        }

        override fun getHistory(characterName: String, date: String): String? =
            historyStore[characterName to date]

        override fun saveLevelExp(characterName: String, date: String, level: Int, exp: Long) {
            levelExpStore[characterName to date] = level to exp
        }

        override fun getLevelExp(characterName: String, date: String): Pair<Int, Long>? =
            levelExpStore[characterName to date]

        override fun getLevelExpHistory(characterName: String, dates: List<String>): List<Pair<Int, Long>> =
            dates.mapNotNull { levelExpStore[characterName to it] }

        override fun saveSundayMaple(json: String, ttl: Duration) {
            sundayMapleJson = json
            sundayMapleTtl = ttl
        }

        override fun getSundayMaple(): String? = sundayMapleJson

        override fun deleteSundayMaple() {
            sundayMapleJson = null
            sundayMapleTtl = null
            sundayDeleteCount.incrementAndGet()
        }
    }

    class RecordingApiLogService : ApiLogService {
        val logs = CopyOnWriteArrayList<LogEntry>()

        override fun logApiCall(
            apiName: String,
            parameters: Map<String, Any?>,
            result: Any?,
            processingTime: Long,
            error: String?
        ) {
            logs.add(LogEntry(apiName, parameters, result, processingTime, error))
        }

        override fun logExternalApiCall(
            externalApiUrl: String,
            parameters: Map<String, Any>,
            statusCode: Int,
            responseBody: String?,
            processingTime: Long
        ) = Unit
    }

    private lateinit var redisService: FakeRedisService
    private lateinit var apiLogService: RecordingApiLogService
    private lateinit var routes: MutableMap<String, (ClientRequest) -> ClientResponse>
    private lateinit var callCounts: ConcurrentHashMap<String, AtomicInteger>
    private lateinit var nexonService: NexonServiceImpl

    @BeforeEach
    fun setUp() {
        redisService = FakeRedisService()
        apiLogService = RecordingApiLogService()
        routes = ConcurrentHashMap()
        callCounts = ConcurrentHashMap()

        val exchangeFunction = ExchangeFunction { request ->
            val path = request.url().path
            callCounts.computeIfAbsent(path) { AtomicInteger(0) }.incrementAndGet()
            val handler = routes[path]
                ?: return@ExchangeFunction Mono.error(IllegalStateException("Unmocked path: $path"))
            try {
                Mono.just(handler(request))
            } catch (e: Exception) {
                Mono.error(e)
            }
        }

        val webClient = WebClient.builder()
            .baseUrl("https://open.api.nexon.com/maplestory/v1")
            .exchangeFunction(exchangeFunction)
            .build()

        nexonService = NexonServiceImpl(webClient, redisService, apiLogService)
    }

    private fun jsonResponse(status: Int, body: String): ClientResponse {
        return ClientResponse.create(HttpStatus.valueOf(status))
            .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
            .body(body)
            .build()
    }

    private fun errorBody(errorName: String, message: String = "error"): String {
        return """{"error":{"name":"$errorName","message":"$message"}}"""
    }

    private fun stubOcid(ocid: String = "test-ocid") {
        routes["/maplestory/v1/id"] = { jsonResponse(200, """{"ocid":"$ocid"}""") }
    }

    // ==================== scouter ====================

    @Test
    fun `scouter returns link when ocid succeeds`() {
        stubOcid()
        val res = nexonService.scouter("묵호")
        assertEquals("https://maplescouter.com/info?name=묵호", res.message)
    }

    @Test
    fun `scouter returns error message when ocid returns 400`() {
        routes["/maplestory/v1/id"] = { jsonResponse(400, errorBody("OPENAPI00004")) }
        val res = nexonService.scouter("없는케릭")
        assertEquals("닉네임을 다시 확인해주세요.", res.message)
    }

    @Test
    fun `scouter returns rate limit message when ocid returns 429`() {
        routes["/maplestory/v1/id"] = { jsonResponse(429, errorBody("OPENAPI00007")) }
        val res = nexonService.scouter("묵호")
        assertEquals("사용량이 많습니다. 다시 시도해주세요.", res.message)
    }

    // ==================== info ====================

    @Test
    fun `info formats basic, stat and union on success`() {
        stubOcid()
        routes["/maplestory/v1/character/basic"] = {
            jsonResponse(
                200,
                """{"character_name":"묵호","world_name":"스카니아","character_guild_name":"길드","character_class":"아크메이지(불,독)","character_level":285}"""
            )
        }
        routes["/maplestory/v1/character/stat"] = {
            jsonResponse(
                200,
                """{"character_class":"아크메이지(불,독)","final_stat":[{"stat_name":"전투력","stat_value":"123456789"}],"remain_ap":0}"""
            )
        }
        routes["/maplestory/v1/user/union"] = {
            jsonResponse(
                200,
                """{"union_level":9000,"union_grade":"그랜드 마스터 유니온 3","union_artifact_level":45}"""
            )
        }

        val res = nexonService.info("묵호")
        val expected = """
            묵호
            스카니아@길드
            아크메이지(불,독) | Lv.285
            전투력: 1억 2345만 6789
            유니온: Lv.9000 / 그랜드 마스터 유니온 3
            아티팩트: Lv.45
        """.trimIndent()
        assertEquals(expected, res.message)
    }

    @Test
    fun `info retries ocid once when basic returns OPENAPI00003`() {
        redisService.saveOcid("묵호", "stale-ocid")
        routes["/maplestory/v1/id"] = { jsonResponse(200, """{"ocid":"fresh-ocid"}""") }

        routes["/maplestory/v1/character/basic"] = { req ->
            if (req.url().query.contains("stale-ocid")) {
                jsonResponse(400, errorBody("OPENAPI00003"))
            } else {
                jsonResponse(
                    200,
                    """{"character_name":"묵호","world_name":"스카니아","character_class":"비숍","character_level":280}"""
                )
            }
        }
        routes["/maplestory/v1/character/stat"] = {
            jsonResponse(
                200,
                """{"character_class":"비숍","final_stat":[{"stat_name":"전투력","stat_value":"50000"}],"remain_ap":0}"""
            )
        }
        routes["/maplestory/v1/user/union"] = { jsonResponse(400, errorBody("OPENAPI00004")) }

        val res = nexonService.info("묵호")
        assertTrue(res.message.contains("비숍 | Lv.280"))
        assertEquals(1, callCounts["/maplestory/v1/id"]?.get())
        assertEquals("fresh-ocid", redisService.getOcid("묵호"))
    }

    @Test
    fun `info returns maintenance message on OPENAPI00010`() {
        stubOcid()
        routes["/maplestory/v1/character/basic"] = { jsonResponse(400, errorBody("OPENAPI00010")) }
        routes["/maplestory/v1/character/stat"] = { jsonResponse(400, errorBody("OPENAPI00010")) }
        routes["/maplestory/v1/user/union"] = { jsonResponse(400, errorBody("OPENAPI00010")) }

        val res = nexonService.info("묵호")
        assertEquals("정보 - 서버 점검 중에는 이용 불가합니다.", res.message)
    }

    // ==================== symbol ====================

    @Test
    fun `symbol formats equipped symbols`() {
        stubOcid()
        routes["/maplestory/v1/character/symbol-equipment"] = {
            jsonResponse(
                200,
                """{
                    "character_class":"비숍",
                    "symbol":[
                        {"symbol_name":"아케인심볼 : 소멸의 여로","symbol_icon":"","symbol_description":"","symbol_force":"220","symbol_level":20,"symbol_str":"0","symbol_dex":"0","symbol_int":"2200","symbol_luk":"0","symbol_drop_rate":"0%","symbol_meso_rate":"0%","symbol_exp_rate":"0%","symbol_growth_count":0,"symbol_require_growth_count":0},
                        {"symbol_name":"그랜드 어센틱심볼 : 탈라하트","symbol_icon":"","symbol_description":"","symbol_force":"50","symbol_level":5,"symbol_str":"0","symbol_dex":"0","symbol_int":"0","symbol_luk":"0","symbol_drop_rate":"0%","symbol_meso_rate":"0%","symbol_exp_rate":"0%","symbol_growth_count":0,"symbol_require_growth_count":0}
                    ]
                }"""
            )
        }

        val res = nexonService.symbol("묵호")
        assertTrue(res.message.contains("여로 Lv.20 / 츄츄 Lv.0"))
        assertTrue(res.message.contains("탈라하트 Lv.5"))
    }

    @Test
    fun `symbol returns maintenance message on OPENAPI00010`() {
        stubOcid()
        routes["/maplestory/v1/character/symbol-equipment"] = { jsonResponse(400, errorBody("OPENAPI00010")) }

        val res = nexonService.symbol("묵호")
        assertEquals("정보 - 서버 점검 중에는 이용 불가합니다.", res.message)
    }

    @Test
    fun `symbol returns api maintenance message on 503 OPENAPI00011`() {
        stubOcid()
        routes["/maplestory/v1/character/symbol-equipment"] = { jsonResponse(503, errorBody("OPENAPI00011")) }

        val res = nexonService.symbol("묵호")
        assertEquals("Nexon API 점검 중입니다.", res.message)
    }

    @Test
    fun `symbol returns data preparing message on OPENAPI00009`() {
        stubOcid()
        routes["/maplestory/v1/character/symbol-equipment"] = { jsonResponse(400, errorBody("OPENAPI00009")) }

        val res = nexonService.symbol("묵호")
        assertEquals("데이터 준비 중입니다. 잠시 후 다시 시도해주세요.", res.message)
    }

    // ==================== abil ====================

    @Test
    fun `abil formats ability presets with active preset marker`() {
        stubOcid()
        routes["/maplestory/v1/character/ability"] = {
            jsonResponse(
                200,
                """{
                    "ability_grade":"레전드리",
                    "ability_info":[],
                    "remain_fame":1000,
                    "preset_no":2,
                    "ability_preset_1":{"ability_preset_grade":"레전드리","ability_info":[{"ability_no":"1","ability_grade":"레전드리","ability_value":"보스 몬스터 공격 시 데미지 20% 증가"}]},
                    "ability_preset_2":{"ability_preset_grade":"레전드리","ability_info":[{"ability_no":"1","ability_grade":"레전드리","ability_value":"메소 획득량 20% 증가"}]},
                    "ability_preset_3":{"ability_preset_grade":"유니크","ability_info":[]}
                }"""
            )
        }

        val res = nexonService.abil("묵호")
        assertTrue(res.message.contains("프리셋 1[레전드리]"))
        assertTrue(res.message.contains("* 프리셋 2[레전드리]"))
        assertTrue(res.message.contains("프리셋 3[유니크]"))
    }

    // ==================== ring ====================

    @Test
    fun `ring formats main and reserve special rings`() {
        stubOcid()
        routes["/maplestory/v1/character/item-equipment"] = {
            jsonResponse(
                200,
                """{
                    "item_equipment":[
                        {"item_equipment_part":"반지","item_equipment_slot":"반지4","item_name":"리스트레인트 링","special_ring_level":4},
                        {"item_equipment_part":"반지","item_equipment_slot":"예비 특수 반지","item_name":"컨티뉴어스 링","special_ring_level":4}
                    ]
                }"""
            )
        }

        val res = nexonService.ring("묵호")
        val expected = """
            묵호 - 시드링 정보
            시드링: 리스트레인트 링 Lv.4
            보조 시드링: 컨티뉴어스 링 Lv.4
        """.trimIndent()
        assertEquals(expected, res.message)
    }

    @Test
    fun `ring 403 error message`() {
        stubOcid()
        routes["/maplestory/v1/character/item-equipment"] = { jsonResponse(403, errorBody("OPENAPI00002")) }

        val res = nexonService.ring("묵호")
        assertEquals("API 오류 발생", res.message)
    }

    // ==================== history & levelUp ====================

    @Test
    fun `history returns no record message on 400 unknown error`() {
        stubOcid()
        routes["/maplestory/v1/character/basic"] = { jsonResponse(400, errorBody("OPENAPI00004")) }

        val res = nexonService.history("묵호")
        assertEquals("2023년 12월 21일 이후의 접속 기록이 없습니다.", res.message)
    }

    @Test
    fun `history propagates maintenance and rate limit errors without IndexOutOfBounds`() {
        stubOcid()
        routes["/maplestory/v1/character/basic"] = { jsonResponse(429, errorBody("OPENAPI00007")) }

        val res = nexonService.history("묵호")
        assertEquals("사용량이 많습니다. 다시 시도해주세요.", res.message)
    }

    @Test
    fun `early return on error still records apiLogService call`() {
        routes["/maplestory/v1/id"] = { jsonResponse(400, errorBody("OPENAPI00004")) }

        val res = nexonService.scouter("없는케릭")
        assertEquals("닉네임을 다시 확인해주세요.", res.message)
        assertEquals(1, apiLogService.logs.size)
        assertEquals("scouter", apiLogService.logs[0].apiName)
        assertEquals(ResponseDto("닉네임을 다시 확인해주세요."), apiLogService.logs[0].result)
    }

    @Test
    fun `levelUp validates max level 350`() {
        stubOcid()
        routes["/maplestory/v1/character/basic"] = {
            jsonResponse(
                200,
                """{"character_name":"묵호","world_name":"스카니아","character_level":350,"character_exp":0,"character_exp_rate":"0.000"}"""
            )
        }

        val res = nexonService.levelUp("묵호", null)
        assertEquals("묵호 - 스카니아\n이미 만렙(350)입니다.", res.message)
        assertEquals(1_592_946_532_867_833L, com.mukho.ssammubot.utils.ExperienceUtil.getExpToNextLevel(300, 0L))
        assertEquals(41_929_353_792_547_312L, com.mukho.ssammubot.utils.ExperienceUtil.getExpToTargetLevel(349, 0L, 350))
        assertEquals(0L, com.mukho.ssammubot.utils.ExperienceUtil.getExpToNextLevel(350, 0L))
    }

    // ==================== encryptKey, boss, quest ====================

    @Test
    fun `encryptKey masks result in apiLogService`() {
        val res = nexonService.encryptKey(" test-raw-key ")
        assertEquals("test-raw-key", CryptoUtil.decrypt(res.message))
        assertEquals(1, apiLogService.logs.size)
        assertEquals("encryptKey", apiLogService.logs[0].apiName)
        assertEquals(ResponseDto("********"), apiLogService.logs[0].result)
    }

    @Test
    fun `boss returns registration guide when apiKey is blank`() {
        val res = nexonService.boss("묵호", "")
        assertEquals(
            "/키등록 명령어를 통해 NEXON Open API에서 발급받은 본인의 API_KEY를 등록해주세요.\n사용법: 키등록 [API_KEY]",
            res.message
        )
    }

    @Test
    fun `boss returns invalid apiKey message when decrypt fails`() {
        val res = nexonService.boss("묵호", "invalid-cipher-text")
        assertEquals("유효하지 않은 API Key입니다. /키등록 명령어를 통해 다시 등록해주세요.", res.message)
    }

    @Test
    fun `boss formats weekly and monthly bosses`() {
        stubOcid()
        val encryptedKey = CryptoUtil.encrypt("user-api-key")
        routes["/maplestory/v1/scheduler/character-state"] = {
            jsonResponse(
                200,
                """{
                    "weekly_boss_clear_count":1,
                    "weekly_boss_clear_limit_count":12,
                    "boss_contents":[
                        {"content_name":"세렌","difficulty":"hard","cycle":"bossWeekly","list_order_no":1,"registration_flag":"true","complete_flag":"true"},
                        {"content_name":"검은 마법사","difficulty":"hard","cycle":"bossMonthly","list_order_no":1,"registration_flag":"true","complete_flag":"false"}
                    ]
                }"""
            )
        }

        val res = nexonService.boss("묵호", encryptedKey)
        val expected = """
            묵호 - 보스 정보
            [주간 보스] (1/12)
            - 세렌(하드): 완료
            [월간 보스]
            - 검은 마법사(하드): 미완료
        """.trimIndent()
        assertEquals(expected, res.message)
    }

    @Test
    fun `boss 403 error message`() {
        stubOcid()
        val encryptedKey = CryptoUtil.encrypt("user-api-key")
        routes["/maplestory/v1/scheduler/character-state"] = { jsonResponse(403, errorBody("OPENAPI00002")) }

        val res = nexonService.boss("묵호", encryptedKey)
        assertEquals("유효하지 않은 API Key입니다. /키등록 명령어를 통해 다시 등록해주세요.", res.message)
    }

    @Test
    fun `boss returns invalid apiKey message when both apiKey and nickname are invalid`() {
        val encryptedKey = CryptoUtil.encrypt("invalid-nexon-api-key")
        routes["/maplestory/v1/id"] = { req ->
            assertEquals("invalid-nexon-api-key", req.headers().getFirst("x-nxopen-api-key"))
            jsonResponse(400, errorBody("OPENAPI00005"))
        }

        val res = nexonService.boss("없는닉네임", encryptedKey)
        assertEquals("유효하지 않은 API Key입니다. /키등록 명령어를 통해 다시 등록해주세요.", res.message)
    }

    @Test
    fun `quest returns not own character message on OPENAPI00004`() {
        stubOcid()
        val encryptedKey = CryptoUtil.encrypt("user-api-key")
        routes["/maplestory/v1/scheduler/character-state"] = { jsonResponse(400, errorBody("OPENAPI00004")) }

        val res = nexonService.quest("묵호", encryptedKey)
        assertEquals("자신의 계정에 속한 캐릭터만 조회가 가능합니다.", res.message)
    }

    // ==================== sunday ====================

    private fun buildServiceWithClock(
        isoKstDateTime: String,
        geminiClient: GeminiClient = GeminiClient { _, _ ->
            SundayMapleGeminiResult(
                eventDate = "2026년 11월 1일(일)",
                isSpecial = false,
                benefits = listOf("스타포스 강화 비용 30% 할인", "몬스터파크 클리어 경험치 +50%")
            )
        },
        sundayExecutor: Executor = Executor { runnable -> runnable.run() }
    ): NexonServiceImpl {
        val kst = ZoneId.of("Asia/Seoul")
        val fixedClock = Clock.fixed(ZonedDateTime.parse(isoKstDateTime).toInstant(), kst)
        val exchangeFunction = ExchangeFunction { request ->
            val path = request.url().path
            callCounts.computeIfAbsent(path) { AtomicInteger(0) }.incrementAndGet()
            val handler = routes[path]
                ?: return@ExchangeFunction Mono.error(IllegalStateException("Unmocked path: $path"))
            try {
                Mono.just(handler(request))
            } catch (e: Exception) {
                Mono.error(e)
            }
        }
        val testWebClient = WebClient.builder()
            .baseUrl("https://open.api.nexon.com/maplestory/v1")
            .exchangeFunction(exchangeFunction)
            .build()
        val testImageWebClient = WebClient.builder()
            .exchangeFunction(exchangeFunction)
            .build()

        return NexonServiceImpl(
            webClient = testWebClient,
            redisService = redisService,
            apiLogService = apiLogService,
            imageWebClient = testImageWebClient,
            geminiClient = geminiClient,
            objectMapper = ObjectMapper(),
            clock = fixedClock,
            sundayExecutor = sundayExecutor
        )
    }

    @Test
    fun `sunday returns waiting message during Monday to Friday before 10-00 when cache is empty without calling external API`() {
        // Thursday 2026-10-29 23:00:00 KST
        val thursdayService = buildServiceWithClock("2026-10-29T23:00:00+09:00")
        assertEquals("이번 주 썬데이 메이플 공지는 금요일 오전 10시에 공개됩니다.", thursdayService.sunday().message)

        // Friday 2026-10-30 09:56:00 KST (preload window, but cache is still empty)
        val fridayBeforeTenService = buildServiceWithClock("2026-10-30T09:56:00+09:00")
        assertEquals("이번 주 썬데이 메이플 공지는 금요일 오전 10시에 공개됩니다.", fridayBeforeTenService.sunday().message)
        assertNull(callCounts["/maplestory/v1/notice-event"])
    }

    @Test
    fun `sunday returns loading message during scheduler window 10-00 to 10-10 when cache is empty without calling external API`() {
        // Friday 2026-10-30 10:02:00 KST
        val service = buildServiceWithClock("2026-10-30T10:02:00+09:00")
        val res = service.sunday()

        assertEquals("썬데이 메이플 정보를 불러오는 중입니다.", res.message)
        assertNull(callCounts["/maplestory/v1/notice-event"])
    }

    @Test
    fun `sunday returns cached data immediately during scheduler window 09-55 to 10-10 when cache exists`() {
        // Friday 2026-10-30 09:58:00 KST
        val service = buildServiceWithClock("2026-10-30T09:58:00+09:00")
        val cachedInfo = SundayMapleInfo(
            noticeId = 987L,
            title = "썬데이 메이플",
            url = "https://maplestory.nexon.com/News/Event/Ongoing/987",
            imageUrl = "https://lwi.nexon.com/sunday.jpg",
            eventDate = "2026년 11월 1일(일)",
            isSpecial = true,
            benefits = listOf(
                "샤이닝 스타포스 타임",
                "스타포스 강화 비용 30% 할인",
                "21성 이하에서 스타포스 강화 시 파괴 확률 30% 감소",
                "흔적 복구 비용 20% 할인"
            ),
            eventEndAt = "2026-11-01T23:59:00+09:00",
            cachedAt = "2026-10-30T09:56:00",
            expiresAt = "2026-11-02T00:00:00"
        )
        redisService.saveSundayMaple(ObjectMapper().writeValueAsString(cachedInfo), Duration.ofHours(60))

        val res = service.sunday()
        val expected = """
            2026년 11월 1일(일) 스페셜 썬데이 메이플
            ★샤이닝 스타포스 타임★
            - 스타포스 강화 비용 30% 할인
            - 21성 이하에서 스타포스 강화 시 파괴 확률 30% 감소
            - 흔적 복구 비용 20% 할인
        """.trimIndent()

        assertEquals(expected, res.message)
        assertNull(callCounts["/maplestory/v1/notice-event"])
        assertEquals(
            listOf("★미라클 타임★", "잠재능력과 에디셔널 잠재능력 재설정 시 등급이 승급될 확률 2배!"),
            GeminiClientImpl.normalizeBenefits(
                listOf("미라클 타임", "잠재능력과 에디셔널 잠재능력 재설정 시 등급이 승급될 확률 2배!")
            )
        )
    }

    @Test
    fun `sunday keeps cache valid at Sunday 23-59-30 until Monday 00-00 expiresAt without calling external API`() {
        // Sunday 2026-11-01 23:59:30 KST (after eventEndAt 23:59:00, before expiresAt Monday 00:00:00)
        val service = buildServiceWithClock("2026-11-01T23:59:30+09:00")
        val cachedInfo = SundayMapleInfo(
            noticeId = 987L,
            title = "썬데이 메이플",
            url = "https://maplestory.nexon.com/News/Event/Ongoing/987",
            imageUrl = "https://lwi.nexon.com/sunday.jpg",
            eventDate = "2026년 11월 1일(일)",
            isSpecial = false,
            benefits = listOf("스타포스 강화 비용 30% 할인"),
            eventEndAt = "2026-11-01T23:59:00+09:00",
            cachedAt = "2026-10-30T10:00:10",
            expiresAt = "2026-11-02T00:00:00"
        )
        redisService.saveSundayMaple(ObjectMapper().writeValueAsString(cachedInfo), Duration.ofMinutes(1))

        val res = service.sunday()
        assertTrue(res.message.contains("2026년 11월 1일(일) 썬데이 메이플"))
        assertNull(callCounts["/maplestory/v1/notice-event"])
    }

    @Test
    fun `sunday after 10-11 triggers background fetch and returns loading message then serves cached data`() {
        // Friday 2026-10-30 10:15:00 KST (after scheduler window)
        val service = buildServiceWithClock("2026-10-30T10:15:00+09:00")
        routes["/maplestory/v1/notice-event"] = {
            jsonResponse(
                200,
                """{"event_notice":[{"title":"썬데이 메이플","url":"https://maplestory.nexon.com/987","notice_id":987,"date":"2026-10-30T10:00+09:00","date_event_start":"2026-11-01T00:00+09:00","date_event_end":"2026-11-01T23:59+09:00"}]}"""
            )
        }
        routes["/maplestory/v1/notice-event/detail"] = {
            jsonResponse(
                200,
                """{"title":"썬데이 메이플","url":"https://maplestory.nexon.com/987","contents":"<div><img src=\"https://lwi.nexon.com/sunday987.jpg\"></div>","date":"2026-10-30T10:00+09:00","date_event_start":"2026-11-01T00:00+09:00","date_event_end":"2026-11-01T23:59+09:00"}"""
            )
        }
        routes["/sunday987.jpg"] = {
            ClientResponse.create(HttpStatus.OK)
                .header(HttpHeaders.CONTENT_TYPE, MediaType.IMAGE_JPEG_VALUE)
                .body("fake-image-bytes")
                .build()
        }

        // First request returns loading message while background task populates Redis
        val firstRes = service.sunday()
        assertEquals("썬데이 메이플 정보를 불러오는 중입니다.", firstRes.message)
        assertNotNull(redisService.getSundayMaple())

        // Second request immediately returns the cached Sunday Maple data
        val secondRes = service.sunday()
        assertTrue(secondRes.message.contains("2026년 11월 1일(일) 썬데이 메이플"))
        assertTrue(secondRes.message.contains("- 스타포스 강화 비용 30% 할인"))
        assertEquals(1, callCounts["/maplestory/v1/notice-event"]?.get())
    }

    @Test
    fun `preloadSundayMaple deletes expired cache and populates new cache with dynamic TTL`() {
        // Friday 2026-10-30 10:00:10 KST
        val service = buildServiceWithClock("2026-10-30T10:00:10+09:00")
        val expiredInfo = SundayMapleInfo(
            noticeId = 900L,
            title = "썬데이 메이플",
            url = "https://maplestory.nexon.com/News/Event/Ongoing/900",
            imageUrl = "https://lwi.nexon.com/old.jpg",
            eventDate = "2026년 10월 25일(일)",
            isSpecial = false,
            benefits = listOf("이전 혜택"),
            eventEndAt = "2026-10-25T23:59:00+09:00",
            cachedAt = "2026-10-23T10:00:10",
            expiresAt = "2026-10-26T00:00:00"
        )
        redisService.saveSundayMaple(ObjectMapper().writeValueAsString(expiredInfo), Duration.ofHours(1))

        routes["/maplestory/v1/notice-event"] = {
            jsonResponse(
                200,
                """{"event_notice":[{"title":"썬데이 메이플","url":"https://maplestory.nexon.com/987","notice_id":987,"date":"2026-10-30T10:00+09:00","date_event_start":"2026-11-01T00:00+09:00","date_event_end":"2026-11-01T23:59+09:00"}]}"""
            )
        }
        routes["/maplestory/v1/notice-event/detail"] = {
            jsonResponse(
                200,
                """{"title":"썬데이 메이플","url":"https://maplestory.nexon.com/987","contents":"<div><img src=\"https://lwi.nexon.com/sunday987.jpg\"></div>","date":"2026-10-30T10:00+09:00","date_event_start":"2026-11-01T00:00+09:00","date_event_end":"2026-11-01T23:59+09:00"}"""
            )
        }
        routes["/sunday987.jpg"] = {
            ClientResponse.create(HttpStatus.OK)
                .header(HttpHeaders.CONTENT_TYPE, MediaType.IMAGE_JPEG_VALUE)
                .body("fake-image-bytes")
                .build()
        }

        assertTrue(service.preloadSundayMaple())
        assertEquals(1, redisService.sundayDeleteCount.get())
        assertNotNull(redisService.getSundayMaple())
        // Friday 10:00:10 -> Monday 00:00:00 = 61h 59m 50s = 223,190 seconds
        assertEquals(Duration.ofSeconds(223_190), redisService.sundayMapleTtl)
    }

    @Test
    fun `preloadSundayMaple falls back to maxNoticeId plus 1 when notice list has no active sunday maple notice`() {
        // Friday 2026-10-30 09:57:00 KST (within 09:57~10:10 scheduler window)
        val service = buildServiceWithClock("2026-10-30T09:57:00+09:00")
        routes["/maplestory/v1/notice-event"] = {
            jsonResponse(
                200,
                """{"event_notice":[{"title":"메이플M 연동 이벤트","url":"https://maplestory.nexon.com/1405","notice_id":1405,"date":"2026-10-29T10:00+09:00","date_event_start":"2026-10-29T10:00+09:00","date_event_end":"2026-11-11T23:59+09:00"}]}"""
            )
        }
        routes["/maplestory/v1/notice-event/detail"] = { req ->
            assertEquals("notice_id=1406", req.url().query)
            jsonResponse(
                200,
                """{"title":"스페셜 썬데이 메이플","url":"https://maplestory.nexon.com/News/Event/Ongoing/1406","contents":"<img src=\"https://lwi.nexon.com/sunday1406.png\">","date":"2026-10-30T09:56+09:00","date_event_start":"2026-11-01T00:00+09:00","date_event_end":"2026-11-01T23:59+09:00"}"""
            )
        }
        routes["/sunday1406.png"] = {
            ClientResponse.create(HttpStatus.OK)
                .header(HttpHeaders.CONTENT_TYPE, MediaType.IMAGE_PNG_VALUE)
                .body("fake-image-bytes")
                .build()
        }

        assertTrue(service.preloadSundayMaple())
        val res = service.sunday()
        assertTrue(res.message.contains("2026년 11월 1일(일) 스페셜 썬데이 메이플"))
        assertTrue(res.message.contains("- 스타포스 강화 비용 30% 할인"))
        assertNotNull(redisService.getSundayMaple())
    }

    @Test
    fun `preloadSundayMaple returns false and does not cache when only last week expired notice exists`() {
        val service = buildServiceWithClock("2026-10-30T10:00:00+09:00")
        routes["/maplestory/v1/notice-event"] = {
            jsonResponse(
                200,
                """{"event_notice":[{"title":"썬데이 메이플","url":"https://maplestory.nexon.com/900","notice_id":900,"date":"2026-10-23T10:00+09:00","date_event_start":"2026-10-25T00:00+09:00","date_event_end":"2026-10-25T23:59+09:00"}]}"""
            )
        }
        routes["/maplestory/v1/notice-event/detail"] = {
            jsonResponse(400, errorBody("OPENAPI00004"))
        }

        assertFalse(service.preloadSundayMaple())
        assertNull(redisService.getSundayMaple())
    }

    @Test
    fun `sunday after 10-11 caches failure reason for 60 seconds and prevents duplicate API calls`() {
        val service = buildServiceWithClock("2026-10-30T10:15:00+09:00")
        routes["/maplestory/v1/notice-event"] = {
            jsonResponse(
                200,
                """{"event_notice":[{"title":"썬데이 메이플","url":"https://maplestory.nexon.com/900","notice_id":900,"date":"2026-10-23T10:00+09:00","date_event_start":"2026-10-25T00:00+09:00","date_event_end":"2026-10-25T23:59+09:00"}]}"""
            )
        }
        routes["/maplestory/v1/notice-event/detail"] = {
            jsonResponse(400, errorBody("OPENAPI00004"))
        }

        // 1st request triggers background fetch and returns loading message
        val firstRes = service.sunday()
        assertEquals("썬데이 메이플 정보를 불러오는 중입니다.", firstRes.message)
        assertEquals(1, callCounts["/maplestory/v1/notice-event"]?.get())

        // 2nd request within 60s returns cached preparing message without calling external API again
        val secondRes = service.sunday()
        assertEquals("아직 이번 주 썬데이 메이플 공지가 등록되지 않았습니다. 잠시 후 다시 시도해주세요.", secondRes.message)
        assertEquals(1, callCounts["/maplestory/v1/notice-event"]?.get())
    }

    @Test
    fun `sunday returns preparing message when active notice detail returns 400 OPENAPI00004`() {
        val service = buildServiceWithClock("2026-10-30T10:15:00+09:00")
        routes["/maplestory/v1/notice-event"] = {
            jsonResponse(
                200,
                """{"event_notice":[{"title":"썬데이 메이플","url":"https://maplestory.nexon.com/987","notice_id":987,"date":"2026-10-30T10:00+09:00","date_event_start":"2026-11-01T00:00+09:00","date_event_end":"2026-11-01T23:59+09:00"}]}"""
            )
        }
        routes["/maplestory/v1/notice-event/detail"] = {
            jsonResponse(400, errorBody("OPENAPI00004"))
        }

        val firstRes = service.sunday()
        assertEquals("썬데이 메이플 정보를 불러오는 중입니다.", firstRes.message)

        val secondRes = service.sunday()
        assertEquals("아직 이번 주 썬데이 메이플 공지가 등록되지 않았습니다. 잠시 후 다시 시도해주세요.", secondRes.message)
    }

    @Test
    fun `preloadSundayMaple and concurrent sunday requests prevent duplicate Gemini API calls`() {
        val geminiCallCount = AtomicInteger(0)
        val insideGeminiLatch = CountDownLatch(1)
        val proceedGeminiLatch = CountDownLatch(1)

        val slowGeminiClient = GeminiClient { _, _ ->
            geminiCallCount.incrementAndGet()
            insideGeminiLatch.countDown()
            proceedGeminiLatch.await(5, TimeUnit.SECONDS)
            SundayMapleGeminiResult(
                eventDate = "2026년 11월 1일(일)",
                isSpecial = false,
                benefits = listOf("스타포스 30% 할인")
            )
        }

        val executor = Executors.newFixedThreadPool(2)
        val service = buildServiceWithClock("2026-10-30T10:15:00+09:00", slowGeminiClient, executor)
        routes["/maplestory/v1/notice-event"] = {
            jsonResponse(
                200,
                """{"event_notice":[{"title":"썬데이 메이플","url":"https://maplestory.nexon.com/987","notice_id":987,"date":"2026-10-30T10:00+09:00","date_event_start":"2026-11-01T00:00+09:00","date_event_end":"2026-11-01T23:59+09:00"}]}"""
            )
        }
        routes["/maplestory/v1/notice-event/detail"] = {
            jsonResponse(
                200,
                """{"title":"썬데이 메이플","url":"https://maplestory.nexon.com/987","contents":"<img src='https://lwi.nexon.com/sunday987.jpg'/>","date":"2026-10-30T10:00+09:00","date_event_start":"2026-11-01T00:00+09:00","date_event_end":"2026-11-01T23:59+09:00"}"""
            )
        }
        routes["/sunday987.jpg"] = {
            ClientResponse.create(HttpStatus.OK)
                .header(HttpHeaders.CONTENT_TYPE, MediaType.IMAGE_JPEG_VALUE)
                .body("fake-image-bytes")
                .build()
        }

        try {
            // Client 1 triggers background fetch at 10:15 and immediately receives loading message
            val firstClientRes = service.sunday()
            assertEquals("썬데이 메이플 정보를 불러오는 중입니다.", firstClientRes.message)
            assertTrue(insideGeminiLatch.await(3, TimeUnit.SECONDS))

            // While background thread is inside Gemini, concurrent Client 2 also immediately receives loading message
            val secondClientRes = service.sunday()
            assertEquals("썬데이 메이플 정보를 불러오는 중입니다.", secondClientRes.message)

            // And a concurrent preloadSundayMaple() call skips immediately via tryLock()
            assertFalse(service.preloadSundayMaple())

            proceedGeminiLatch.countDown()

            // Wait briefly for background thread to finish writing to Redis
            var cachedReady = false
            for (i in 1..20) {
                if (redisService.getSundayMaple() != null) {
                    cachedReady = true
                    break
                }
                Thread.sleep(50)
            }
            assertTrue(cachedReady)

            // Subsequent client request receives the cached Sunday Maple data
            val thirdClientRes = service.sunday()
            assertTrue(thirdClientRes.message.contains("스타포스 30% 할인"))

            // Only 1 call to Nexon API and 1 call to Gemini API occurred across all threads
            assertEquals(1, callCounts["/maplestory/v1/notice-event"]?.get())
            assertEquals(1, geminiCallCount.get())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `GeminiClientImpl sorts flash models by latest version and tier priority`() {
        val rawModels = listOf(
            "gemini-2.5-flash-lite",
            "gemini-2.5-flash",
            "gemini-3-flash-preview",
            "gemini-3.8-flash",
            "gemini-flash-latest",
            "gemini-2.5-flash-preview-tts"
        )

        val sorted = rawModels
            .filter { GeminiClientImpl.getModelSortScore(it) > 0 }
            .sortedByDescending { GeminiClientImpl.getModelSortScore(it) }

        assertEquals(
            listOf(
                "gemini-3.8-flash",
                "gemini-3-flash-preview",
                "gemini-flash-latest",
                "gemini-2.5-flash",
                "gemini-2.5-flash-lite"
            ),
            sorted
        )
    }

    @Test
    fun `GeminiClientImpl includes hydrogen model as candidate and ranks it first`() {
        val rawModels = listOf(
            "gemini-3-flash-preview",
            "gemini-4-hydrogen",
            "gemini-4-carbon",
            "gemini-2.5-flash-preview-tts"
        )

        val sorted = rawModels
            .filter { GeminiClientImpl.isCandidateModel(it) }
            .sortedByDescending { GeminiClientImpl.getModelSortScore(it) }

        assertEquals(listOf("gemini-4-hydrogen", "gemini-3-flash-preview"), sorted)
        assertEquals(mapOf("thinkingLevel" to "LOW"), GeminiClientImpl.resolveThinkingConfig("gemini-4-hydrogen"))
        assertEquals(mapOf("thinkingLevel" to "LOW"), GeminiClientImpl.resolveThinkingConfig("gemini-3-flash-preview"))
        assertNull(GeminiClientImpl.resolveThinkingConfig("gemini-2.5-flash"))
    }

    @Test
    fun `GeminiClientImpl executes candidate models concurrently and returns first successful result`() {
        val slowModelStarted = CountDownLatch(1)
        val slowModelRelease = CountDownLatch(1)
        val calledModels = CopyOnWriteArrayList<String>()
        val mapper = ObjectMapper()

        val restClient = org.springframework.web.client.RestClient.builder()
            .baseUrl("https://generativelanguage.googleapis.com")
            .requestFactory { uri, httpMethod ->
                object : org.springframework.http.client.AbstractClientHttpRequest() {
                    override fun getMethod(): org.springframework.http.HttpMethod = httpMethod
                    override fun getURI(): java.net.URI = uri
                    override fun getBodyInternal(headers: HttpHeaders): java.io.OutputStream = java.io.ByteArrayOutputStream()
                    override fun executeInternal(headers: HttpHeaders): org.springframework.http.client.ClientHttpResponse {
                        val path = uri.path
                        val bodyBytes = when {
                            path.endsWith("/v1beta/models") -> {
                                mapper.writeValueAsBytes(
                                    mapOf(
                                        "models" to listOf(
                                            mapOf("name" to "models/gemini-4-hydrogen", "supportedGenerationMethods" to listOf("generateContent")),
                                            mapOf("name" to "models/gemini-3-flash-preview", "supportedGenerationMethods" to listOf("generateContent")),
                                            mapOf("name" to "models/gemini-2.5-flash", "supportedGenerationMethods" to listOf("generateContent"))
                                        )
                                    )
                                )
                            }
                            path.contains("gemini-4-hydrogen") -> {
                                calledModels.add("gemini-4-hydrogen")
                                slowModelStarted.countDown()
                                slowModelRelease.await(5, TimeUnit.SECONDS)
                                throw java.io.IOException("Simulated slow model failure")
                            }
                            path.contains("gemini-3-flash-preview") -> {
                                calledModels.add("gemini-3-flash-preview")
                                slowModelStarted.await(2, TimeUnit.SECONDS)
                                val parsedPayload = mapper.writeValueAsString(
                                    SundayMapleGeminiResult(
                                        eventDate = "2026년 11월 1일(일)",
                                        isSpecial = true,
                                        benefits = listOf("샤이닝 스타포스 타임", "스타포스 30% 할인")
                                    )
                                )
                                mapper.writeValueAsBytes(
                                    mapOf(
                                        "candidates" to listOf(
                                            mapOf(
                                                "content" to mapOf(
                                                    "parts" to listOf(mapOf("text" to parsedPayload))
                                                )
                                            )
                                        )
                                    )
                                )
                            }
                            else -> {
                                calledModels.add("gemini-2.5-flash")
                                throw java.io.IOException("Should not be called when primary 2 models succeed")
                            }
                        }
                        return org.springframework.mock.http.client.MockClientHttpResponse(bodyBytes, HttpStatus.OK).apply {
                            this.headers.contentType = MediaType(MediaType.APPLICATION_JSON, Charsets.UTF_8)
                        }
                    }
                }
            }
            .build()

        val client = GeminiClientImpl(
            geminiRestClient = restClient,
            objectMapper = mapper,
            geminiApiKey = "test-key"
        )

        try {
            val startMs = System.currentTimeMillis()
            val result = client.extractSundayMaple("img".toByteArray(), "image/jpeg")
            val elapsedMs = System.currentTimeMillis() - startMs

            assertEquals("2026년 11월 1일(일)", result.eventDate)
            assertTrue(result.isSpecial)
            assertEquals(listOf("★샤이닝 스타포스 타임★", "스타포스 30% 할인"), result.benefits)
            assertTrue(elapsedMs < 3_000, "Concurrent execution should not wait for 5s slow model, elapsed=${elapsedMs}ms")
            assertTrue(calledModels.contains("gemini-3-flash-preview"))
            assertFalse(calledModels.contains("gemini-2.5-flash"))
        } finally {
            slowModelRelease.countDown()
            client.shutdownGeminiExecutor()
        }
    }

    @Test
    fun `preloadSundayMaple returns false within timeout when Nexon notice API hangs`() {
        val hangingWebClient = WebClient.builder()
            .baseUrl("https://open.api.nexon.com/maplestory/v1")
            .exchangeFunction { Mono.never() }
            .build()
        val kst = ZoneId.of("Asia/Seoul")
        val service = NexonServiceImpl(
            webClient = hangingWebClient,
            redisService = redisService,
            apiLogService = apiLogService,
            imageWebClient = hangingWebClient,
            geminiClient = GeminiClient { _, _ -> throw IllegalStateException("Gemini must not be called.") },
            objectMapper = ObjectMapper(),
            clock = Clock.fixed(ZonedDateTime.parse("2026-10-30T10:00:10+09:00").toInstant(), kst),
            sundayExecutor = Executor { runnable -> runnable.run() }
        ).apply {
            sundayNexonTimeout = Duration.ofMillis(300)
        }

        val startMs = System.currentTimeMillis()
        assertFalse(service.preloadSundayMaple())
        val elapsedMs = System.currentTimeMillis() - startMs

        assertTrue(elapsedMs < 3_000, "preloadSundayMaple must finish within timeout, elapsed=${elapsedMs}ms")
        assertNull(redisService.getSundayMaple())
    }

    @Test
    fun `GeminiClientImpl falls back sequentially when all primary 2 models fail`() {
        val calledModels = CopyOnWriteArrayList<String>()
        val mapper = ObjectMapper()

        val restClient = org.springframework.web.client.RestClient.builder()
            .baseUrl("https://generativelanguage.googleapis.com")
            .requestFactory { uri, httpMethod ->
                object : org.springframework.http.client.AbstractClientHttpRequest() {
                    override fun getMethod(): org.springframework.http.HttpMethod = httpMethod
                    override fun getURI(): java.net.URI = uri
                    override fun getBodyInternal(headers: HttpHeaders): java.io.OutputStream = java.io.ByteArrayOutputStream()
                    override fun executeInternal(headers: HttpHeaders): org.springframework.http.client.ClientHttpResponse {
                        val path = uri.path
                        val bodyBytes = when {
                            path.endsWith("/v1beta/models") -> {
                                mapper.writeValueAsBytes(
                                    mapOf(
                                        "models" to listOf(
                                            mapOf("name" to "models/gemini-4-hydrogen", "supportedGenerationMethods" to listOf("generateContent")),
                                            mapOf("name" to "models/gemini-3.8-flash", "supportedGenerationMethods" to listOf("generateContent")),
                                            mapOf("name" to "models/gemini-3.7-flash", "supportedGenerationMethods" to listOf("generateContent")),
                                            mapOf("name" to "models/gemini-2.5-flash", "supportedGenerationMethods" to listOf("generateContent"))
                                        )
                                    )
                                )
                            }
                            path.contains("gemini-2.5-flash:") -> {
                                calledModels.add("gemini-2.5-flash")
                                val parsedPayload = mapper.writeValueAsString(
                                    SundayMapleGeminiResult(
                                        eventDate = "2026년 12월 20일(일)",
                                        isSpecial = true,
                                        benefits = listOf("트레져 헌터 경험치 3배")
                                    )
                                )
                                mapper.writeValueAsBytes(
                                    mapOf(
                                        "candidates" to listOf(
                                            mapOf(
                                                "content" to mapOf(
                                                    "parts" to listOf(mapOf("text" to parsedPayload))
                                                )
                                            )
                                        )
                                    )
                                )
                            }
                            else -> {
                                val modelName = path.substringAfter("/models/").substringBefore(":")
                                calledModels.add(modelName)
                                throw java.io.IOException("503 Service Unavailable")
                            }
                        }
                        return org.springframework.mock.http.client.MockClientHttpResponse(bodyBytes, HttpStatus.OK).apply {
                            this.headers.contentType = MediaType(MediaType.APPLICATION_JSON, Charsets.UTF_8)
                        }
                    }
                }
            }
            .build()

        val client = GeminiClientImpl(
            geminiRestClient = restClient,
            objectMapper = mapper,
            geminiApiKey = "test-key"
        )

        try {
            val result = client.extractSundayMaple("img".toByteArray(), "image/png")

            assertEquals("2026년 12월 20일(일)", result.eventDate)
            assertTrue(result.isSpecial)
            assertEquals(listOf("트레져 헌터 경험치 3배"), result.benefits)
            assertTrue(calledModels.containsAll(listOf("gemini-4-hydrogen", "gemini-3.8-flash", "gemini-3.7-flash", "gemini-2.5-flash")))
        } finally {
            client.shutdownGeminiExecutor()
        }
    }

    @Test
    fun `preloadSundayMaple applies cooldown after Gemini error during scheduler window`() {
        val geminiCallCount = AtomicInteger(0)
        val failingGemini = GeminiClient { _, _ ->
            geminiCallCount.incrementAndGet()
            throw IllegalStateException("503 Service Unavailable")
        }
        val service = buildServiceWithClock("2026-10-30T10:00:30+09:00", failingGemini)
        routes["/maplestory/v1/notice-event"] = {
            jsonResponse(
                200,
                """{"event_notice":[{"title":"스페셜 썬데이 메이플","url":"https://maplestory.nexon.com/1450","notice_id":1450,"date":"2026-10-30T10:00+09:00","date_event_start":"2026-11-01T00:00+09:00","date_event_end":"2026-11-01T23:59+09:00"}]}"""
            )
        }
        routes["/maplestory/v1/notice-event/detail"] = {
            jsonResponse(
                200,
                """{"title":"스페셜 썬데이 메이플","url":"https://maplestory.nexon.com/1450","contents":"<img src='https://lwi.nexon.com/sunday1450.png'/>","date":"2026-10-30T10:00+09:00","date_event_start":"2026-11-01T00:00+09:00","date_event_end":"2026-11-01T23:59+09:00"}"""
            )
        }
        routes["/sunday1450.png"] = {
            ClientResponse.create(HttpStatus.OK)
                .header(HttpHeaders.CONTENT_TYPE, MediaType.IMAGE_PNG_VALUE)
                .body("fake-image-bytes")
                .build()
        }

        assertFalse(service.preloadSundayMaple())
        assertEquals(1, geminiCallCount.get())

        // Subsequent scheduler tick within 60s cooldown should skip without calling Gemini again
        assertFalse(service.preloadSundayMaple())
        assertEquals(1, geminiCallCount.get())
    }

    @Test
    fun `preloadSundayMaple caches early notice on Thursday 10-00 and skips subsequent API calls`() {
        // Thursday 2026-10-29 10:00:00 KST
        val thursdayAtTen = buildServiceWithClock("2026-10-29T10:00:00+09:00")
        routes["/maplestory/v1/notice-event"] = {
            jsonResponse(
                200,
                """{"event_notice":[{"title":"스페셜 썬데이 메이플","url":"https://maplestory.nexon.com/1453","notice_id":1453,"date":"2026-10-29T10:00+09:00","date_event_start":"2026-11-01T00:00+09:00","date_event_end":"2026-11-01T23:59+09:00"}]}"""
            )
        }
        routes["/maplestory/v1/notice-event/detail"] = {
            jsonResponse(
                200,
                """{"title":"스페셜 썬데이 메이플","url":"https://maplestory.nexon.com/1453","contents":"<img src='https://lwi.nexon.com/sunday1453.jpg'/>","date":"2026-10-29T10:00+09:00","date_event_start":"2026-11-01T00:00+09:00","date_event_end":"2026-11-01T23:59+09:00"}"""
            )
        }
        routes["/sunday1453.jpg"] = {
            ClientResponse.create(HttpStatus.OK)
                .header(HttpHeaders.CONTENT_TYPE, MediaType.IMAGE_JPEG_VALUE)
                .body("fake-image-bytes")
                .build()
        }

        assertTrue(thursdayAtTen.preloadSundayMaple())
        assertEquals(1, callCounts["/maplestory/v1/notice-event"]?.get())
        assertNotNull(redisService.getSundayMaple())

        // Subsequent tick at Thursday 10:00:10 skips external API because cache is already valid
        val thursdayAtTenTenSec = buildServiceWithClock("2026-10-29T10:00:10+09:00")
        assertTrue(thursdayAtTenTenSec.preloadSundayMaple())
        assertEquals(1, callCounts["/maplestory/v1/notice-event"]?.get())

        // Friday 10:00:00 tick also skips external API
        val fridayAtTen = buildServiceWithClock("2026-10-30T10:00:00+09:00")
        assertTrue(fridayAtTen.preloadSundayMaple())
        assertEquals(1, callCounts["/maplestory/v1/notice-event"]?.get())

        // User query on Thursday immediately returns cached Sunday Maple info
        val res = thursdayAtTenTenSec.sunday()
        assertTrue(res.message.contains("2026년 11월 1일(일) 스페셜 썬데이 메이플"))
    }

    @Test
    fun `preloadSundayMaple allows Wednesday 10-10 and skips outside 10-00 to 10-10 on Wednesday and Thursday`() {
        // Wednesday 2026-10-28 09:59:59 KST -> waiting window
        val wedBeforeTen = buildServiceWithClock("2026-10-28T09:59:59+09:00")
        assertFalse(wedBeforeTen.preloadSundayMaple())
        assertNull(callCounts["/maplestory/v1/notice-event"])

        // Thursday 2026-10-29 10:11:00 KST -> waiting window
        val thuAfterTenTen = buildServiceWithClock("2026-10-29T10:11:00+09:00")
        assertFalse(thuAfterTenTen.preloadSundayMaple())
        assertNull(callCounts["/maplestory/v1/notice-event"])

        // Wednesday 2026-10-28 10:10:00 KST -> allowed
        val wedAtTenTen = buildServiceWithClock("2026-10-28T10:10:00+09:00")
        routes["/maplestory/v1/notice-event"] = {
            jsonResponse(200, """{"event_notice":[]}""")
        }
        assertFalse(wedAtTenTen.preloadSundayMaple())
        assertEquals(1, callCounts["/maplestory/v1/notice-event"]?.get())
    }

    // ==================== security (S-2 & S-3) ====================

    @Test
    fun `invalid character names with injection payloads are rejected without external call or Redis pollution`() {
        stubOcid()
        val invalidNames = listOf(
            "묵호&extra=1",
            "묵호?a=1",
            "묵호#frag",
            "묵호{var}",
            "../admin",
            " 묵호 ",
            "",
            "a".repeat(13)
        )

        for (invalid in invalidNames) {
            val scouterRes = nexonService.scouter(invalid)
            assertEquals("닉네임을 다시 확인해주세요.", scouterRes.message)

            val infoRes = nexonService.info(invalid)
            assertEquals("닉네임을 다시 확인해주세요.", infoRes.message)
        }

        assertNull(callCounts["/maplestory/v1/id"])
        assertTrue(redisService.ocidStore.isEmpty())
    }

    @Test
    fun `nexonGet encodes query parameter values safely without parameter or template injection`() {
        redisService.saveOcid("묵호", "abc&evil=1{var}")
        var capturedRawQuery: String? = null
        routes["/maplestory/v1/character/symbol-equipment"] = { req ->
            capturedRawQuery = req.url().rawQuery
            jsonResponse(200, """{"character_class":"비숍","symbol":[]}""")
        }

        val res = nexonService.symbol("묵호")
        assertEquals("심볼 정보가 없습니다.", res.message)
        assertEquals("ocid=abc%26evil%3D1%7Bvar%7D", capturedRawQuery)
    }

    @Test
    fun `parseAllowedImageUri accepts only HTTPS Nexon official hosts without userInfo or non-default port`() {
        assertNotNull(nexonService.parseAllowedImageUri("https://lwi.nexon.com/sunday.jpg"))
        assertNotNull(nexonService.parseAllowedImageUri("https://file.nexon.com/event/img.png?v=1"))
        assertNotNull(nexonService.parseAllowedImageUri("https://cdn.nexoncdn.co.kr/maple/sunday.webp"))
        assertNotNull(nexonService.parseAllowedImageUri("https://img.nexon.co.kr:443/sunday.jpg"))

        val disallowedUrls = listOf(
            "http://lwi.nexon.com/sunday.jpg",
            "https://169.254.169.254/latest/meta-data/",
            "https://127.0.0.1/sunday.jpg",
            "https://evil-nexon.com/sunday.jpg",
            "https://lwi.nexon.com.evil.com/sunday.jpg",
            "https://lwi.nexon.com@evil.com/sunday.jpg",
            "https://lwi.nexon.com:8080/sunday.jpg",
            "/relative/sunday.jpg",
            "file:///etc/passwd",
            "https://lwi.nexon.com/invalid space.jpg"
        )

        for (url in disallowedUrls) {
            assertNull(nexonService.parseAllowedImageUri(url), "Expected URL to be blocked: $url")
        }
    }

    @Test
    fun `preloadSundayMaple blocks disallowed image host without downloading or calling Gemini`() {
        val geminiCallCount = AtomicInteger(0)
        val service = buildServiceWithClock(
            "2026-10-30T10:15:00+09:00",
            geminiClient = GeminiClient { _, _ ->
                geminiCallCount.incrementAndGet()
                throw IllegalStateException("Gemini must not be called for blocked image URL")
            }
        )
        routes["/maplestory/v1/notice-event"] = {
            jsonResponse(
                200,
                """{"event_notice":[{"title":"썬데이 메이플","url":"https://maplestory.nexon.com/987","notice_id":987,"date":"2026-10-30T10:00+09:00","date_event_start":"2026-11-01T00:00+09:00","date_event_end":"2026-11-01T23:59+09:00"}]}"""
            )
        }
        routes["/maplestory/v1/notice-event/detail"] = {
            jsonResponse(
                200,
                """{"title":"썬데이 메이플","url":"https://maplestory.nexon.com/987","contents":"<img src='https://169.254.169.254/latest/meta-data/'/>","date":"2026-10-30T10:00+09:00","date_event_start":"2026-11-01T00:00+09:00","date_event_end":"2026-11-01T23:59+09:00"}"""
            )
        }
        routes["/latest/meta-data/"] = {
            ClientResponse.create(HttpStatus.OK)
                .header(HttpHeaders.CONTENT_TYPE, MediaType.IMAGE_JPEG_VALUE)
                .body("should-never-be-fetched")
                .build()
        }

        assertFalse(service.preloadSundayMaple())
        assertNull(callCounts["/latest/meta-data/"])
        assertEquals(0, geminiCallCount.get())
        assertNull(redisService.getSundayMaple())
    }

    @Test
    fun `preloadSundayMaple rejects non-image Content-Type and redirect responses`() {
        val geminiCallCount = AtomicInteger(0)
        val service = buildServiceWithClock(
            "2026-10-30T10:15:00+09:00",
            geminiClient = GeminiClient { _, _ ->
                geminiCallCount.incrementAndGet()
                throw IllegalStateException("Gemini must not be called for invalid image response")
            }
        )
        routes["/maplestory/v1/notice-event"] = {
            jsonResponse(
                200,
                """{"event_notice":[{"title":"썬데이 메이플","url":"https://maplestory.nexon.com/987","notice_id":987,"date":"2026-10-30T10:00+09:00","date_event_start":"2026-11-01T00:00+09:00","date_event_end":"2026-11-01T23:59+09:00"}]}"""
            )
        }
        routes["/maplestory/v1/notice-event/detail"] = {
            jsonResponse(
                200,
                """{"title":"썬데이 메이플","url":"https://maplestory.nexon.com/987","contents":"<img src='https://lwi.nexon.com/sunday987.jpg'/>","date":"2026-10-30T10:00+09:00","date_event_start":"2026-11-01T00:00+09:00","date_event_end":"2026-11-01T23:59+09:00"}"""
            )
        }
        routes["/sunday987.jpg"] = {
            ClientResponse.create(HttpStatus.OK)
                .header(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_HTML_VALUE)
                .body("<html>error</html>")
                .build()
        }

        assertFalse(service.preloadSundayMaple())
        assertEquals(0, geminiCallCount.get())
        assertNull(redisService.getSundayMaple())

        val redirectService = buildServiceWithClock(
            "2026-10-30T10:15:00+09:00",
            geminiClient = GeminiClient { _, _ ->
                geminiCallCount.incrementAndGet()
                throw IllegalStateException("Gemini must not be called for redirect response")
            }
        )
        routes["/sunday987.jpg"] = {
            ClientResponse.create(HttpStatus.FOUND)
                .header(HttpHeaders.LOCATION, "http://169.254.169.254/latest/meta-data/")
                .build()
        }

        assertFalse(redirectService.preloadSundayMaple())
        assertEquals(0, geminiCallCount.get())
        assertNull(redisService.getSundayMaple())
    }
}
