package party.qwer.iris.ex

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import party.qwer.iris.Configurable
import party.qwer.iris.KakaoDecrypt

/**
 * 봇 계정 ID(`Configurable.botId`)를 기동한 뒤에도 계속 찾는다.
 *
 * upstream 은 기동할 때(`KakaoDB` 생성자) 한 번만 찾는다. Iris-Box 처럼 카카오톡 DB 폴더가 생기자마자 데몬을
 * 띄우면 그때는 아직 로그인 전이라 찾지 못하고, `botId` 가 0 인 채로 남아 닉네임 같은 계정 키로 암호화된 값이
 * 모두 깨진다(`KakaoDecrypt: user_id<=0 — zero-filled salt`). 다시 띄울 때까지 그대로였다.
 *
 *  - **못 찾았을 때**: DB 폴링 직전([beforePoll])마다 확인하되, [retryMinMs] 부터 [retryMaxMs] 까지 간격을 두 배씩
 *    늘려 다시 찾는다. 카카오톡 DB 파일이 바뀌었으면(로그인·동기화) 간격과 상관없이 [retryMinMs] 뒤에 찾는다.
 *    찾으면 설정에 저장하고 `resolved` 로 표시한다 — 그 뒤 폴링부터는 맞는 키로 읽는다.
 *  - **찾은 뒤**: 복호화 실패 수([failures])가 늘면 계정이 바뀌었을 수 있으므로 다시 찾는다. 같은 값이 나오면
 *    다음 확인까지의 간격을 [verifyMaxMs] 까지 늘린다(다른 까닭의 실패로 DB 를 계속 훑지 않게).
 *  - 못 찾았다고 저장된 값을 0 으로 되돌리지 않는다(upstream ISSUE-34 와 같은 규칙).
 *
 * 로그에는 ID 를 남기지 않는다. 못 찾는 동안의 로그는 1·2·4·8… 번째 시도에만 남긴다.
 */
object BotIdState : BotIdWatch(
    current = { Configurable.botId },
    save = { Configurable.botId = it },
    markResolved = { Configurable.markBotIdResolved(it) },
    resolvedAtStart = { Configurable.botIdResolved },
    failures = { KakaoDecrypt.failureCount() },
    dbEvents = { Realtime.events.get() },
    // SenderState 는 부를 때 찾는다 — 묶인 참조는 초기화 순서에 따라 null 을 붙잡는다 (KakaoState 와 같은 까닭).
    onChange = { reason -> SenderState.refresh(reason) }
)

open class BotIdWatch(
    /** 지금 설정에 있는 봇 ID */
    private val current: () -> Long,
    /** 새로 찾은 봇 ID 를 설정에 저장한다 */
    private val save: (Long) -> Unit,
    /** `/process-status` 의 `bot_id_resolved` */
    private val markResolved: (Boolean) -> Unit,
    /** 기동 때(upstream `KakaoDB`) 찾았는가 */
    private val resolvedAtStart: () -> Boolean,
    /** 지금까지의 복호화 실패 수 */
    private val failures: () -> Long,
    /** 카카오톡 DB 파일 변경 수 ([Realtime]) — 바뀌면 다음 시도를 앞당긴다 */
    private val dbEvents: () -> Long,
    /** 찾은 ID 가 이전 ID 와 다를 때 (계정이 바뀜) */
    private val onChange: (String) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = ::println,
    private val retryMinMs: Long = 3_000L,
    private val retryMaxMs: Long = 60_000L,
    private val verifyMs: Long = 30_000L,
    private val verifyMaxMs: Long = 600_000L
) {
    @Volatile
    private var reader: (() -> Long?)? = null

    private var resolved = false
    private var retryDelayMs = retryMinMs
    private var nextAttemptAtMs = 0L
    private var verifyDelayMs = verifyMs
    private var lastFailures = 0L
    private var lastDbEvents = 0L

    private var attempts = 0L
    private var lastAttemptAtMs: Long? = null
    private var lastAttemptReason: String? = null
    private var lastError: String? = null
    private var resolvedAtMs: Long? = null
    private var changes = 0L
    private var lastChangeAtMs: Long? = null

    /**
     * 데몬 기동 때 한 번 — DB 연결이 생긴 뒤. [reader] 는 DB 에서 봇 ID 를 찾는 함수(못 찾으면 null).
     * `/ex/info` 에 `bot_id_resolved` 와 [SECTION] 구역을 단다.
     */
    @Synchronized
    fun start(reader: () -> Long?) {
        this.reader = reader
        resolved = resolvedAtStart() && current() > 0L
        lastFailures = failures()
        lastDbEvents = dbEvents()
        val now = clock()
        nextAttemptAtMs = if (resolved) now + verifyMs else now
        // upstream 의 기동 줄 `Configurable{… botId=<id> (unresolved!) …}` 은 DB 에서 찾기 **전에** 찍혀서, 값이 있어도
        // 늘 "(unresolved!)" 로 나온다. 찾은 결과를 여기서 한 줄로 분명히 남긴다.
        log(
            if (resolved) "BotIdState: bot id confirmed from the DB at start (ignore \"(unresolved!)\" in the earlier Configurable line)"
            else "BotIdState: bot id unresolved at start (KakaoTalk not logged in yet?) — will keep looking"
        )
        ExInfoSections.register("bot_id_resolved") { JsonPrimitive(isResolved()) }
        ExInfoSections.register(SECTION) { infoJson() }
    }

    /** DB 폴링 태스크가 행을 읽기 직전에 부른다. 예외를 던지지 않는다 — 폴링을 멈추지 않게. */
    fun beforePoll() {
        val r = reader ?: return
        runCatching { if (tick(r)) onChange(CHANGE_REASON) }.onFailure { log("BotIdState: check failed: $it") }
    }

    /** 간격과 상관없이 지금 다시 찾는다 (카카오톡이 다시 떴을 때 등). @return 찾은 ID 가 바뀌었으면 true */
    fun recheck(reason: String): Boolean {
        val r = reader ?: return false
        val changed = synchronized(this) { attempt(r, clock(), reason) }
        if (changed) onChange(CHANGE_REASON)
        return changed
    }

    @Synchronized
    fun isResolved(): Boolean = resolved

    /** @return 이전과 다른 ID 를 찾았으면 true — [onChange] 는 잠금 밖에서 부른다 */
    @Synchronized
    private fun tick(r: () -> Long?): Boolean {
        val now = clock()
        if (!resolved) {
            val events = dbEvents()
            val dbChanged = events != lastDbEvents && now - (lastAttemptAtMs ?: 0L) >= retryMinMs
            if (now < nextAttemptAtMs && !dbChanged) return false
            lastDbEvents = events
            return attempt(r, now, if (dbChanged) "db changed" else "retry")
        }
        // 실패 수는 확인할 때만 기준을 옮긴다 — 간격 안에 늘어난 실패도 다음 확인 때 본다.
        if (now < nextAttemptAtMs || failures() == lastFailures) return false
        return attempt(r, now, "decrypt failures")
    }

    /** @return 이전과 다른 ID 를 찾았으면 true. 잠금 안에서 부른다 */
    private fun attempt(r: () -> Long?, now: Long, reason: String): Boolean {
        attempts++
        lastAttemptAtMs = now
        lastAttemptReason = reason
        val result = runCatching { r() }
        lastError = result.exceptionOrNull()?.toString()
        val found = result.getOrNull()?.takeIf { it > 0L }
        if (found == null) {
            missed(now)
            return false
        }
        val previous = current()
        if (resolved && found == previous) {
            // 같은 계정 — 실패의 다른 까닭이다. 다음 확인을 늦춘다.
            lastFailures = failures()
            verifyDelayMs = (verifyDelayMs * 2).coerceAtMost(verifyMaxMs)
            nextAttemptAtMs = now + verifyDelayMs
            return false
        }
        if (found != previous) save(found)
        markResolved(true)
        resolved = true
        resolvedAtMs = now
        retryDelayMs = retryMinMs
        verifyDelayMs = verifyMs
        nextAttemptAtMs = now + verifyMs
        lastFailures = failures()
        if (previous <= 0L || found == previous) {
            log("BotIdState: bot id resolved ($reason, attempt $attempts)")
            return false
        }
        changes++
        lastChangeAtMs = now
        log("BotIdState: bot id changed ($reason) — account switched? saved, refreshing sender")
        return true
    }

    private fun missed(now: Long) {
        if (resolved) {
            // 찾았던 값은 그대로 둔다. 로그아웃 중일 수 있어 다음 확인을 처음 간격으로 되돌린다.
            lastFailures = failures()
            verifyDelayMs = verifyMs
            nextAttemptAtMs = now + verifyMs
            return
        }
        nextAttemptAtMs = now + retryDelayMs
        if (attempts and (attempts - 1) == 0L) {
            log("BotIdState: bot id still unresolved (attempt $attempts, next in ${retryDelayMs / 1000}s${lastError?.let { ", $it" } ?: ""})")
        }
        retryDelayMs = (retryDelayMs * 2).coerceAtMost(retryMaxMs)
    }

    @Synchronized
    fun info(): BotIdInfo = BotIdInfo(
        resolved = resolved,
        attempts = attempts,
        last_attempt_at_ms = lastAttemptAtMs,
        last_attempt_reason = lastAttemptReason,
        last_error = lastError,
        next_check_at_ms = nextAttemptAtMs.takeIf { reader != null },
        resolved_at_ms = resolvedAtMs,
        changes = changes,
        last_change_at_ms = lastChangeAtMs
    )

    fun infoJson(): JsonElement = Json.encodeToJsonElement(BotIdInfo.serializer(), info())

    companion object {
        const val SECTION = "bot_id_lookup"

        /** ID 가 바뀌었을 때 [onChange] 에 넘기는 이유 */
        const val CHANGE_REASON = "bot_id"
    }
}

/** `/ex/info` 의 `bot_id_lookup` — ID 값은 넣지 않는다 (`bot_id` 에 이미 있다). */
@Serializable
data class BotIdInfo(
    /** 봇 계정 ID 를 찾았는가. false 면 카카오톡 로그인 전이거나 봇이 보낸 메시지가 아직 DB 에 없다 */
    val resolved: Boolean,
    /** 기동 뒤 다시 찾은 횟수 */
    val attempts: Long,
    val last_attempt_at_ms: Long?,
    /** retry, db changed, decrypt failures, 또는 [BotIdWatch.recheck] 의 이유 */
    val last_attempt_reason: String?,
    val last_error: String?,
    /** 다음 확인 예정 시각. 못 찾았으면 다시 찾을 시각, 찾았으면 복호화 실패를 볼 수 있는 가장 이른 시각 */
    val next_check_at_ms: Long?,
    val resolved_at_ms: Long?,
    /** 찾은 ID 가 바뀐 횟수 (계정 바뀜) */
    val changes: Long,
    val last_change_at_ms: Long?
)
