package party.qwer.iris.ex

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** #8 — 닉네임 변경 이벤트. 닉네임·ID 는 모두 가짜 값이고, "암호화"는 `enc:` 접두사를 붙인 가짜다. */
class MemberEventsTest {
    private val link = "700000001"
    private val chat = 18014398509486226L

    /** open_chat_member 와 chat_rooms 를 흉내 낸다. [members] 를 바꿔 가며 [MemberWatch.scan] 을 부른다. */
    private inner class FakeDb {
        var members: List<Map<String, String?>> = emptyList()
        var chats: List<Map<String, String?>> = listOf(mapOf("id" to chat.toString()))
        var failWith: RuntimeException? = null
        var failChats = false
        val calls = mutableListOf<Pair<String, List<String?>?>>()
        val query: RoomQuery = { sql, args ->
            calls += sql to args?.toList()
            when (sql) {
                MemberWatch.MEMBER_SQL -> failWith?.let { throw it } ?: members
                MemberWatch.CHATS_SQL -> if (failChats) throw IllegalStateException("db locked") else chats
                else -> error("unexpected sql")
            }
        }
    }

    private fun row(user: String?, nick: String?, enc: String? = "31", linkId: String? = link) =
        mapOf("link_id" to linkId, "user_id" to user, "nickname" to nick, "enc" to enc)

    private val decrypt: (Int, String) -> String = { enc, text ->
        when {
            text == "broken" -> error("bad padding")
            text == "blank" -> ""
            else -> "$enc/${text.removePrefix("enc:")}"
        }
    }

    private fun watch(db: FakeDb, chatInfo: RoomChatInfo = { _, _ -> arrayOf("가짜 오픈채팅", "x") }) =
        MemberWatch(db.query, chatInfo, decrypt) { 1796551234567L }

    @After
    fun cleanUp() {
        ExInfoSections.unregister("member_events")
    }

    @Test
    fun firstScanOnlyRemembersAndAChangeMakesAFrame() {
        val db = FakeDb()
        db.members = listOf(row("9000000101", "enc:a"), row("9000000102", "enc:b"))
        val watch = watch(db)
        assertEquals(0, watch.tracked)
        assertEquals(emptyList<String>(), watch.scan())
        assertEquals(2, watch.tracked)

        db.members = listOf(row("9000000101", "enc:a2"), row("9000000102", "enc:b"))
        val frames = watch.scan()
        assertEquals(1, frames.size)
        val frame = Json.parseToJsonElement(frames[0]).jsonObject
        assertEquals(
            Json.parseToJsonElement(
                """{"event":"member_profile_changed","room":"가짜 오픈채팅","chat_id":"$chat","user_id":"9000000101",
                   "changes":{"nickname":{"from":"31/a","to":"31/a2"}},"detected_at_ms":1796551234567}"""
            ),
            frame
        )
        // 채팅 프레임과 섞이지 않게 msg·json 이 없다
        assertFalse(frame.containsKey("json"))
        assertFalse(frame.containsKey("msg"))
        assertEquals(MemberWatch.CHATS_SQL to listOf<String?>(link), db.calls.last())

        // 다시 읽어도 바뀐 것이 없으면 조용하다
        assertEquals(emptyList<String>(), watch.scan())
    }

    @Test
    fun onlyRealNicknameChangesAreReported() {
        val db = FakeDb()
        db.members = listOf(
            row("1", "enc:same"),
            row("2", "enc:x"),
            row("3", "enc:y"),
            row("4", null),
            row("5", "enc:z"),
            row("6", "enc:w", enc = null),
        )
        val watch = watch(db)
        watch.scan()
        db.members = listOf(
            row("1", "enc:same", enc = "x"),   // enc 가 숫자가 아니면 0 — 복호화한 이름이 달라져 보낸다
            row("2", "broken"),                // 복호화 실패 → 보내지 않음
            row("3", ""),                      // 지워짐 → 보내지 않음
            row("4", "enc:new"),               // 이전 값 없음 → 보내지 않음
            row("5", "blank"),                 // 복호화 결과가 빔 → 보내지 않음
            row("6", "enc:w", enc = "0"),      // 암호문 같고 enc null→0 : 같은 값
            row("7", "enc:joined"),            // 새로 들어온 사람 → 보내지 않음
        )
        val frames = watch.scan().map { Json.parseToJsonElement(it).jsonObject }
        assertEquals(listOf("1"), frames.map { it["user_id"]!!.jsonPrimitive.content })
        assertEquals("31/same", frames[0]["changes"]!!.jsonObject["nickname"]!!.jsonObject["from"]!!.jsonPrimitive.content)
        assertEquals("0/same", frames[0]["changes"]!!.jsonObject["nickname"]!!.jsonObject["to"]!!.jsonPrimitive.content)

        // 복호화한 값이 같으면(암호문만 다름) 보내지 않는다
        db.members = listOf(row("1", "enc:same", enc = "0"))
        watch.scan()
        db.members = listOf(row("1", "same", enc = "0"))
        assertEquals(emptyList<String>(), watch.scan())
        // 이전 값이 비어 있으면 보내지 않는다
        db.members = listOf(row("1", null))
        watch.scan()
        db.members = listOf(row("1", "enc:back"))
        assertEquals(emptyList<String>(), watch.scan())
    }

    @Test
    fun rowsWithoutKeysAreSkippedAndTheLastRowWins() {
        val db = FakeDb()
        db.members = listOf(
            row(null, "enc:a"), row("", "enc:a"), row("1", "enc:a", linkId = null), row("1", "enc:a", linkId = ""),
            row("1", "enc:old"), row("1", "enc:a"),
        )
        val watch = watch(db)
        watch.scan()
        assertEquals(1, watch.tracked)
        db.members = listOf(row("1", "enc:b"))
        assertEquals(1, watch.scan().size)
    }

    @Test
    fun everyRoomOfTheLinkGetsAFrameAndBadRoomRowsAreSkipped() {
        val db = FakeDb()
        db.chats = listOf(mapOf("id" to "11"), mapOf("id" to null), mapOf("id" to "x"), mapOf("id" to "12"))
        db.members = listOf(row("1", "enc:a"))
        val watch = watch(db) { chatId, _ -> if (chatId == 12L) error("no name") else arrayOf("방", null) }
        watch.scan()
        db.members = listOf(row("1", "enc:b"))
        val frames = watch.scan().map { Json.parseToJsonElement(it).jsonObject }
        assertEquals(listOf("11", "12"), frames.map { it["chat_id"]!!.jsonPrimitive.content })
        assertEquals("방", frames[0]["room"]!!.jsonPrimitive.content)
        assertEquals(JsonNull, frames[1]["room"])
    }

    @Test
    fun resetForgetsThePreviousValues() {
        val db = FakeDb()
        db.members = listOf(row("1", "enc:a"))
        val watch = watch(db)
        watch.scan()
        watch.reset()
        assertEquals(0, watch.tracked)
        db.members = listOf(row("1", "enc:b"))
        assertEquals(emptyList<String>(), watch.scan())
    }

    // ── 켜기·끄기·주기 실행 ──────────────────────────────────────

    /** 손으로 돌리는 [Ticker] — 예약된 일을 기억했다가 [fire] 로 한 번씩 실행한다. */
    private class ManualTicker : Ticker {
        var task: Runnable? = null
        var interval: Long? = null
        var cancels = 0
        override fun invoke(intervalMs: Long, task: Runnable): Runnable {
            this.task = task
            interval = intervalMs
            return Runnable { cancels++; this.task = null }
        }

        fun fire() = task!!.run()
    }

    private class Sent {
        val ws = mutableListOf<String>()
        val hooks = mutableListOf<Pair<String, String>>()
    }

    private fun control(
        dir: File? = tempDir("member-events"),
        env: Map<String, String> = emptyMap(),
        endpoint: String = "",
        ticker: ManualTicker = ManualTicker(),
        sent: Sent = Sent(),
        failingHook: Boolean = false,
        deliver: (Runnable) -> Boolean = { it.run(); true }
    ) = MemberEventsControl(
        env = env::get,
        stateFile = { MemberEventsControl.stateFileIn(dir) },
        endpoint = { endpoint },
        ticker = ticker,
        webhook = { url, body -> if (failingHook) error("refused") else sent.hooks += url to body },
        deliver = deliver
    )

    @Test
    fun offByDefaultNothingIsReadOrSent() {
        val db = FakeDb()
        val ticker = ManualTicker()
        val sent = Sent()
        val control = control(ticker = ticker, sent = sent)
        assertFalse(control.enabled)
        assertEquals("0", control.info().jsonObject["tracked"]!!.jsonPrimitive.content)
        control.start(db.query, { _, _ -> arrayOf("r") }, decrypt, { sent.ws += it })
        assertNull(ticker.task)
        assertEquals(emptyList<Pair<String, List<String?>?>>(), db.calls)
        val info = control.info().jsonObject
        assertEquals("false", info["enabled"]!!.jsonPrimitive.content)
        assertEquals("false", info["running"]!!.jsonPrimitive.content)
        assertEquals(JsonNull, info["last_scan_at_ms"])
        assertEquals(info, ExInfoSections.snapshot()["member_events"])
    }

    @Test
    fun enablingStartsScanningAndSendsToWsAndWebhook() {
        val db = FakeDb()
        val ticker = ManualTicker()
        val sent = Sent()
        val dir = tempDir("member-events")
        val control = control(dir = dir, endpoint = "http://127.0.0.1:9/hook", ticker = ticker, sent = sent)
        control.start(db.query, { _, _ -> arrayOf("r") }, decrypt, { sent.ws += it })

        assertTrue(control.setEnabled(true))
        assertEquals("on", File(dir, MemberEventsControl.STATE_FILE).readText().trim())
        assertEquals(MemberEventsControl.DEFAULT_INTERVAL_MS, ticker.interval)
        db.members = listOf(row("1", "enc:a"))
        ticker.fire()
        assertEquals(emptyList<String>(), sent.ws)
        db.members = listOf(row("1", "enc:b"))
        ticker.fire()
        assertEquals(1, sent.ws.size)
        assertEquals(listOf("http://127.0.0.1:9/hook" to sent.ws[0]), sent.hooks)
        assertEquals(1L, control.events)
        assertTrue(control.lastScanAtMs > 0)
        val info = control.info().jsonObject
        assertEquals("true", info["running"]!!.jsonPrimitive.content)
        assertEquals("1", info["tracked"]!!.jsonPrimitive.content)

        // 끄면 멈추고 상태 파일이 지워진다
        assertTrue(control.setEnabled(false))
        assertNull(ticker.task)
        assertFalse(File(dir, MemberEventsControl.STATE_FILE).exists())
    }

    @Test
    fun enabledStateSurvivesARestart() {
        val dir = tempDir("member-events")
        File(dir, MemberEventsControl.STATE_FILE).writeText("on\n")
        val ticker = ManualTicker()
        val control = control(dir = dir, ticker = ticker)
        assertTrue(control.enabled)
        // 시작 전에는 돌지 않는다
        assertTrue(control.setEnabled(true))
        assertNull(ticker.task)
        control.start(FakeDb().query, { _, _ -> arrayOf("r") }, decrypt, {})
        assertTrue(ticker.task != null)
        // 같은 값으로 다시 켜면 아무것도 다시 시작하지 않는다
        control.setEnabled(true)
        assertEquals(0, ticker.cancels)
        // 껐다 켜면 멈추고 새로 건다
        control.setEnabled(false)
        control.setEnabled(true)
        assertEquals(1, ticker.cancels)
        assertTrue(ticker.task != null)

        File(dir, MemberEventsControl.STATE_FILE).writeText("off\n")
        assertFalse(control(dir = dir).enabled)
    }

    @Test
    fun stateThatCannotBeReadOrSavedStaysInMemory() {
        assertFalse(control(dir = null).enabled)
        val noDir = control(dir = null)
        assertFalse(noDir.setEnabled(true))
        assertTrue(noDir.enabled)

        val broken = MemberEventsControl(
            env = { null },
            stateFile = { error("no work dir") },
            endpoint = { "" },
            ticker = ManualTicker(),
            webhook = { _, _ -> },
            deliver = { false }
        )
        assertFalse(broken.enabled)
        assertFalse(broken.setEnabled(true))
        assertTrue(broken.enabled)
        assertNull(MemberEventsControl.stateFileIn(null))
    }

    @Test
    fun failuresAreRecordedAndDoNotStopTheNextScan() {
        val db = FakeDb()
        val ticker = ManualTicker()
        val control = control(endpoint = "http://127.0.0.1:9/hook", ticker = ticker, failingHook = true)
        control.start(db.query, { _, _ -> arrayOf("r") }, decrypt, { error("ws closed") })
        control.setEnabled(true)
        db.members = listOf(row("1", "enc:a"))
        ticker.fire()
        db.failWith = IllegalStateException("closed")
        ticker.fire()
        assertEquals("db: IllegalStateException", control.lastError)
        assertEquals("db: IllegalStateException", control.info().jsonObject["error"]!!.jsonPrimitive.content)
        db.failWith = android.database.sqlite.SQLiteException("locked")
        ticker.fire()
        assertEquals("db: SQLiteException", control.lastError)
        db.failWith = IndexOutOfBoundsException()
        ticker.fire()
        assertEquals("unexpected: IndexOutOfBoundsException", control.lastError)
        db.failWith = null
        db.members = listOf(row("1", "enc:b"))
        ticker.fire()
        assertNull(control.lastError)
        assertEquals(1L, control.events)
    }

    @Test
    fun intervalComesFromTheEnvironment() {
        assertEquals(3000L, MemberEventsControl.parseInterval(null))
        assertEquals(3000L, MemberEventsControl.parseInterval("abc"))
        assertEquals(3000L, MemberEventsControl.parseInterval("100"))
        assertEquals(500L, MemberEventsControl.parseInterval(" 500 "))
        val ticker = ManualTicker()
        val control = control(env = mapOf("IRIS_MEMBER_EVENTS_MS" to "1500"), ticker = ticker)
        control.start(FakeDb().query, { _, _ -> arrayOf("r") }, decrypt, {})
        control.setEnabled(true)
        assertEquals(1500L, ticker.interval)
        assertEquals("1500", control.info().jsonObject["interval_ms"]!!.jsonPrimitive.content)
    }

    // ── 리뷰 반영: 복호화 실패, 기준 보존, 세대, 큐, 종료 ─────────────

    @Test
    fun passThroughDecryptionIsTreatedAsFailure() {
        val db = FakeDb()
        // upstream KakaoDecrypt 처럼 실패하면 입력을 그대로 돌려준다
        val passThrough: (Int, String) -> String = { enc, text -> if (text.startsWith("bad")) text else "$enc/$text" }
        val watch = MemberWatch(db.query, { _, _ -> arrayOf("r") }, passThrough) { 1L }
        db.members = listOf(row("1", "a"), row("2", "plain0", enc = "0"), row("3", "c"))
        watch.scan()
        db.members = listOf(row("1", "bad1"), row("2", "plain1", enc = "0"), row("3", "d"))
        val users = watch.scan().map { Json.parseToJsonElement(it).jsonObject["user_id"]!!.jsonPrimitive.content }
        // enc=0 이면 입력이 곧 평문이라 그대로 쓴다
        assertEquals(listOf("2", "3"), users)
    }

    @Test
    fun aFailedRoomLookupKeepsTheBaselineSoTheChangeIsFoundAgain() {
        val db = FakeDb()
        db.members = listOf(row("1", "enc:a"))
        val watch = watch(db)
        watch.scan()
        db.members = listOf(row("1", "enc:b"))
        db.failChats = true
        assertTrue(runCatching { watch.scan() }.isFailure)
        db.failChats = false
        assertEquals(1, watch.scan().size)
        assertEquals(emptyList<String>(), watch.scan())
    }

    @Test
    fun nothingIsSentForAScanStartedBeforeDisabling() {
        val db = FakeDb()
        val ticker = ManualTicker()
        val sent = Sent()
        val queued = mutableListOf<Runnable>()
        val control = control(endpoint = "http://127.0.0.1:9/hook", ticker = ticker, sent = sent,
            deliver = { queued += it; true })
        control.start(db.query, { _, _ -> arrayOf("r") }, decrypt, { sent.ws += it })
        control.setEnabled(true)
        val gen = control.generation
        db.members = listOf(row("1", "enc:a"))
        ticker.fire()
        db.members = listOf(row("1", "enc:b"))
        ticker.fire()
        assertEquals(1, sent.ws.size)
        assertEquals(1, queued.size)

        // 끈 뒤에 도착한 webhook 작업과, 끄기 전에 시작한 감지는 내보내지 않는다
        control.setEnabled(false)
        queued.single().run()
        assertEquals(emptyList<Pair<String, String>>(), sent.hooks)
        val watch = watch(db)
        watch.scan()
        db.members = listOf(row("1", "enc:c"))
        control.tick(watch, gen)
        assertEquals(1, sent.ws.size)
        assertEquals(1L, control.events)
    }

    @Test
    fun aFullWebhookQueueDropsAndCounts() {
        val db = FakeDb()
        val ticker = ManualTicker()
        val control = control(endpoint = "http://127.0.0.1:9/hook", ticker = ticker, deliver = { false })
        control.start(db.query, { _, _ -> arrayOf("r") }, decrypt, {})
        control.setEnabled(true)
        db.members = listOf(row("1", "enc:a"))
        ticker.fire()
        db.members = listOf(row("1", "enc:b"))
        ticker.fire()
        assertEquals(1L, control.webhookDrops)
        assertEquals("1", control.info().jsonObject["webhook_drops"]!!.jsonPrimitive.content)
    }

    @Test
    fun shutdownStopsAndEnablingDoesNotRestartUntilStartedAgain() {
        val ticker = ManualTicker()
        val control = control(ticker = ticker)
        control.start(FakeDb().query, { _, _ -> arrayOf("r") }, decrypt, {})
        control.setEnabled(true)
        control.shutdown()
        assertNull(ticker.task)
        control.setEnabled(false)
        control.setEnabled(true)
        assertNull(ticker.task)
        control.start(FakeDb().query, { _, _ -> arrayOf("r") }, decrypt, {})
        assertTrue(ticker.task != null)
    }

    @Test
    fun aStateFileThatCannotBeRemovedIsReportedAsNotSaved() {
        val dir = tempDir("member-events")
        // 상태 파일 자리에 비어 있지 않은 폴더 — 쓰지도 지우지도 못한다
        File(File(dir, MemberEventsControl.STATE_FILE), "x").apply { parentFile!!.mkdirs(); writeText("x") }
        val control = control(dir = dir)
        assertFalse(control.setEnabled(true))
        assertFalse(control.setEnabled(false))
    }

    @Test
    fun boundedWorkerRejectsWhenFull() {
        val worker = BoundedWorker("member-events-worker-test", 1)
        val release = CountDownLatch(1)
        val started = CountDownLatch(1)
        assertTrue(worker(Runnable { started.countDown(); release.await(5, TimeUnit.SECONDS) }))
        assertTrue(started.await(5, TimeUnit.SECONDS))
        assertTrue(worker(Runnable {}))
        assertFalse(worker(Runnable {}))
        release.countDown()
    }

    // ── HTTP ─────────────────────────────────────────────────────

    @Test
    fun configRouteWinsOverTheUpstreamConfigRoute() {
        val control = control()
        testApplication {
            application {
                install(ContentNegotiation) { json() }
                routing {
                    control.routes(this)
                    post("/config/{name}") { call.respondText("upstream") }
                }
            }
            suspend fun send(body: String) = client.post("/config/memberevents") {
                contentType(ContentType.Application.Json)
                setBody(body)
            }

            val on = send("""{"enable":true}""")
            assertEquals(HttpStatusCode.OK, on.status)
            assertEquals("""{"success":true,"message":"success"}""", on.bodyAsText())
            assertTrue(control.enabled)
            send("""{"enable":"false"}""")
            assertFalse(control.enabled)
            for (bad in listOf("", "[]", "{}", """{"enable":null}""", """{"enable":{}}""", """{"enable":"maybe"}""")) {
                val res = send(bad)
                assertEquals(bad, HttpStatusCode.BadRequest, res.status)
                assertEquals("""{"success":false,"message":"missing or invalid value"}""", res.bodyAsText())
            }
            assertEquals("upstream", client.post("/config/extension").bodyAsText())
        }

        val unsaved = control(dir = null)
        testApplication {
            application {
                install(ContentNegotiation) { json() }
                routing { unsaved.routes(this) }
            }
            val res = client.post("/config/memberevents") { setBody("""{"enable":true}""") }
            assertEquals("""{"success":true,"message":"applied (not saved)"}""", res.bodyAsText())
        }
    }

    @Test
    fun configRouteIsBehindTheToken() {
        val token = "test-token-0123456789"
        val env = envOf("IRIS_TOKEN" to token)
        val control = control()
        val deps = ExDeps(
            env = env,
            auth = TokenAuth(env, { null }),
            tls = TlsSetup(env, { null }),
            asset = { error("no assets") },
            pollingRateMs = { 100 },
            botId = { 1 },
            replies = testTracker(),
            memberEvents = control
        )
        testApplication {
            application {
                install(ContentNegotiation) { json() }
                install(WebSockets)
                ExServer.install(this, deps)
                routing { ExServer.routes(this, deps) }
            }
            assertEquals(HttpStatusCode.Unauthorized, client.post("/config/memberevents") { setBody("""{"enable":true}""") }.status)
            assertFalse(control.enabled)
            val ok = client.post("/config/memberevents") {
                header(IrisAuth.HEADER, token)
                setBody("""{"enable":true}""")
            }
            assertEquals(HttpStatusCode.OK, ok.status)
            assertTrue(control.enabled)
            assertEquals(HttpStatusCode.OK, client.get("/healthz").status)
        }
    }

    // ── 실제 구현 ─────────────────────────────────────────────────

    @Test
    fun daemonTickerRepeatsUntilCancelled() {
        val latch = CountDownLatch(2)
        val cancel = DaemonTicker("member-events-test")(10, Runnable { latch.countDown() })
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        cancel.run()
    }

    @Test
    fun jsonWebhookPostsTheFrame() {
        // 아주 작은 HTTP 서버 — 요청 하나를 읽고 204 로 답한다 (android.jar 에는 com.sun.net.httpserver 가 없다).
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        var head = ""
        var body = ""
        val thread = Thread {
            server.accept().use { socket ->
                val input = socket.getInputStream().bufferedReader()
                val lines = generateSequence { input.readLine() }.takeWhile { it.isNotEmpty() }.toList()
                head = lines.joinToString("\n")
                val length = lines.first { it.startsWith("Content-Length:", ignoreCase = true) }.substringAfter(':').trim().toInt()
                body = CharArray(length).also { input.read(it, 0, length) }.concatToString()
                socket.getOutputStream().write("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n".toByteArray())
            }
        }.apply { start() }
        try {
            JsonWebhook("http://127.0.0.1:${server.localPort}/hook", """{"event":"member_profile_changed"}""")
            thread.join(5000)
            assertTrue(head, head.startsWith("POST /hook HTTP/1.1"))
            assertTrue(head, head.lowercase().contains("content-type: application/json"))
            assertEquals("""{"event":"member_profile_changed"}""", body)
        } finally {
            server.close()
        }
    }

    @Test
    fun theDaemonInstanceUsesTheWorkDirAndConfiguredEndpoint() {
        val defaults = MemberEvents
        assertSame(defaults, ExDeps.default.memberEvents)
        // Gradle 이 IRIS_WORK_DIR 를 빌드 폴더로 준다 — 상태 파일이 없으면 꺼짐
        File(party.qwer.iris.WorkDirs.root, MemberEventsControl.STATE_FILE).delete()
        assertFalse(defaults.enabled)
        // endpoint 는 Configurable 에서 읽는다(테스트 설정은 빈 값이라 webhook 을 보내지 않음)
        val db = FakeDb()
        db.members = listOf(row("1", "enc:a"))
        val watch = watch(db)
        watch.scan()
        db.members = listOf(row("1", "enc:b"))
        defaults.tick(watch, defaults.generation)
        assertEquals(1L, defaults.events)
    }
}
