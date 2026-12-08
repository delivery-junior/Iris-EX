package party.qwer.iris.ex

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 봇 계정 ID 를 기동 뒤에도 찾는다 — 카카오톡 로그인 전에 뜬 데몬이 다시 띄우지 않아도 로그인 뒤에 제대로 읽게.
 * ID 는 가짜 값이다.
 */
class BotIdStateTest {
    private var now = 1_000_000L
    private var stored = 0L
    private var resolvedAtStart = false
    private var failures = 0L
    private var dbEvents = 0L
    private var dbValue: Long? = null
    private var dbError: Exception? = null
    private val saved = ArrayList<Long>()
    private val marks = ArrayList<Boolean>()
    private val changes = ArrayList<String>()
    private val logs = ArrayList<String>()
    private var reads = 0

    private val watch = BotIdWatch(
        current = { stored },
        save = { stored = it; saved.add(it) },
        markResolved = { marks.add(it) },
        resolvedAtStart = { resolvedAtStart },
        failures = { failures },
        dbEvents = { dbEvents },
        onChange = { changes.add(it) },
        clock = { now },
        log = { logs.add(it) },
        retryMinMs = 3_000,
        retryMaxMs = 12_000,
        verifyMs = 30_000,
        verifyMaxMs = 60_000
    )

    private val reader: () -> Long? = {
        reads++
        dbError?.let { throw it }
        dbValue
    }

    @Test
    fun beforeStartNothingHappens() {
        watch.beforePoll()
        assertFalse(watch.recheck("early"))
        assertEquals(0, reads)
        assertNull(watch.info().next_check_at_ms)
        assertFalse(watch.isResolved())
    }

    @Test
    fun unresolvedAtStartKeepsLookingWithBackoffAndResolvesAfterLogin() {
        watch.start(reader)
        assertFalse(watch.isResolved())
        assertTrue(logs.single().contains("unresolved at start"))
        assertEquals(JsonPrimitive(false), ExInfoSections.snapshot()["bot_id_resolved"])

        // 로그인 전: 바로 한 번, 그 뒤 3s → 6s → 12s → 12s (상한) 간격으로만 찾는다
        watch.beforePoll()
        assertEquals(1, reads)
        val attempts = mutableListOf<Long>()
        repeat(40) {
            now += 1_000
            val before = reads
            watch.beforePoll()
            if (reads > before) attempts.add(now)
        }
        val start = 1_000_000L
        assertEquals(listOf(start + 3_000, start + 9_000, start + 21_000, start + 33_000), attempts)
        // 로그는 1·2·4 번째 시도에만 (5번째는 남기지 않는다)
        assertEquals(3, logs.count { it.contains("still unresolved") })
        assertTrue(saved.isEmpty())
        assertEquals("retry", watch.info().last_attempt_reason)

        // 로그인: DB 가 바뀌면 간격(12s)을 기다리지 않고 retryMinMs 만 지나면 찾는다
        now += 1_000
        dbValue = 4242L
        dbEvents = 1
        watch.beforePoll()
        assertTrue(watch.isResolved())
        assertEquals(listOf(4242L), saved)
        assertEquals(listOf(true), marks)
        assertTrue(changes.isEmpty()) // 0 → ID 는 계정이 바뀐 것이 아니다
        assertTrue(logs.last().contains("resolved (db changed, attempt 6)"))
        val info = watch.info()
        assertEquals(now, info.resolved_at_ms)
        assertEquals(now + 30_000, info.next_check_at_ms)
        assertEquals(0, info.changes)
        assertEquals(JsonPrimitive(true), ExInfoSections.snapshot()["bot_id_resolved"])
        assertEquals(6L, ExInfoSections.snapshot()[BotIdWatch.SECTION]!!.jsonObject["attempts"]!!.jsonPrimitive.long)

        // 찾은 뒤에는 복호화 실패가 늘지 않으면 다시 찾지 않는다
        val readsAfter = reads
        now += 120_000
        watch.beforePoll()
        assertEquals(readsAfter, reads)
    }

    @Test
    fun dbChangesDoNotTriggerFasterThanTheMinimumGap() {
        watch.start(reader)
        dbEvents = 1
        watch.beforePoll() // 첫 시도 — 아직 시도한 적이 없으니 바로
        assertEquals("db changed", watch.info().last_attempt_reason)
        dbEvents = 2
        now += 1_000
        watch.beforePoll()
        assertEquals(1, reads)
        now += 2_000 // 마지막 시도에서 3s — 정기 시도(3s)와 같은 때
        watch.beforePoll()
        assertEquals(2, reads)
        assertEquals("db changed", watch.info().last_attempt_reason)
    }

    @Test
    fun lookupErrorsAreKeptAndDoNotStopPolling() {
        watch.start(reader)
        dbError = IllegalStateException("no such table: chat_logs")
        watch.beforePoll()
        assertFalse(watch.isResolved())
        assertTrue(watch.info().last_error!!.contains("no such table"))
        assertTrue(logs.last().contains("attempt 1, next in 3s, java.lang.IllegalStateException"))
        dbError = null
        now += 3_000
        watch.beforePoll()
        assertNull(watch.info().last_error)
        assertTrue(logs.last().endsWith("(attempt 2, next in 6s)"))
    }

    @Test
    fun aZeroOrNegativeIdCountsAsNotFound() {
        resolvedAtStart = true // upstream 이 찾았다고 해도 저장된 값이 0 이면 못 찾은 것
        watch.start(reader)
        assertFalse(watch.isResolved())
        dbValue = 0L
        watch.beforePoll()
        assertFalse(watch.isResolved())
        assertTrue(saved.isEmpty())
    }

    @Test
    fun resolvedAtStartOnlyRechecksAfterDecryptFailures() {
        stored = 4242L
        resolvedAtStart = true
        dbValue = 4242L
        watch.start(reader)
        assertTrue(watch.isResolved())
        assertTrue(logs.single().contains("confirmed from the DB at start"))

        failures = 5
        watch.beforePoll() // 간격(30s) 전이라 아직
        assertEquals(0, reads)
        now += 30_000
        watch.beforePoll()
        assertEquals(1, reads)
        assertEquals("decrypt failures", watch.info().last_attempt_reason)
        assertTrue(saved.isEmpty() && marks.isEmpty() && changes.isEmpty())
        // 같은 계정이었다 — 다음 확인은 60s 뒤 (두 배, 상한 60s)
        assertEquals(now + 60_000, watch.info().next_check_at_ms)
        // 실패가 더 늘지 않으면 간격이 지나도 찾지 않는다
        now += 60_000
        watch.beforePoll()
        assertEquals(1, reads)
        failures = 6
        watch.beforePoll()
        assertEquals(2, reads)
        assertEquals(now + 60_000, watch.info().next_check_at_ms) // 상한
    }

    @Test
    fun anAccountSwitchSavesTheNewIdAndRefreshesTheSender() {
        stored = 4242L
        resolvedAtStart = true
        watch.start(reader)
        dbValue = 5353L
        failures = 1
        now += 30_000
        watch.beforePoll()
        assertEquals(listOf(5353L), saved)
        assertEquals(listOf(true), marks)
        assertEquals(listOf(BotIdWatch.CHANGE_REASON), changes)
        assertTrue(logs.last().contains("changed (decrypt failures)"))
        assertEquals(1, watch.info().changes)
        assertEquals(now, watch.info().last_change_at_ms)
    }

    @Test
    fun aMissAfterResolvingKeepsTheIdAndResetsTheVerifyInterval() {
        stored = 4242L
        resolvedAtStart = true
        dbValue = 4242L
        watch.start(reader)
        failures = 1
        now += 30_000
        watch.beforePoll() // 같은 값 → 60s
        dbValue = null // 로그아웃 중
        failures = 2
        now += 60_000
        watch.beforePoll()
        assertTrue(watch.isResolved())
        assertTrue(saved.isEmpty())
        assertEquals(now + 30_000, watch.info().next_check_at_ms)
    }

    @Test
    fun recheckLooksNowAndReportsAChange() {
        stored = 4242L
        resolvedAtStart = true
        dbValue = 4242L
        watch.start(reader)
        assertFalse(watch.recheck("kakao:process"))
        dbValue = 5353L
        assertTrue(watch.recheck("kakao:process"))
        assertEquals("kakao:process", watch.info().last_attempt_reason)
        assertEquals(listOf(BotIdWatch.CHANGE_REASON), changes)
    }

    @Test
    fun aStoredButUnconfirmedIdIsConfirmedWithoutSaving() {
        // upstream 이 못 찾았는데 이전 설정에 값이 있던 경우와 같은 값을 찾았다
        stored = 4242L
        dbValue = 4242L
        watch.start(reader)
        assertFalse(watch.isResolved())
        watch.beforePoll()
        assertTrue(watch.isResolved())
        assertTrue(saved.isEmpty())
        assertEquals(listOf(true), marks)
        assertTrue(changes.isEmpty())
        assertTrue(logs.last().contains("resolved (retry, attempt 1)"))
    }

    @Test
    fun aDifferentIdThanAnUnconfirmedStoredOneIsAChange() {
        stored = 4242L
        dbValue = 5353L
        watch.start(reader)
        watch.beforePoll()
        assertEquals(listOf(5353L), saved)
        assertEquals(listOf(BotIdWatch.CHANGE_REASON), changes)
    }

    @Test
    fun recheckRestoresAnIdThatWasReset() {
        dbValue = 4242L
        watch.start(reader)
        watch.beforePoll()
        stored = 0L // 설정 파일을 누가 되돌렸다
        assertFalse(watch.recheck("api"))
        assertEquals(listOf(4242L, 4242L), saved)
        assertTrue(logs.last().contains("resolved (api, attempt 2)"))
    }

    @Test
    fun failuresInsideTheCheckAreLoggedNotThrown() {
        val broken = BotIdWatch(
            current = { error("config unreadable") },
            save = {}, markResolved = {}, resolvedAtStart = { false }, failures = { 0 }, dbEvents = { 0 },
            onChange = {}, clock = { now }, log = { logs.add(it) }
        )
        broken.start { 1L }
        broken.beforePoll()
        assertTrue(logs.last().startsWith("BotIdState: check failed: java.lang.IllegalStateException: config unreadable"))
    }
}
