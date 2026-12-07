package party.qwer.iris.ex

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import party.qwer.iris.Configurable
import party.qwer.iris.WorkDirs
import party.qwer.iris.model.ApiResponse
import java.io.File
import android.database.SQLException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 멤버 프로필(닉네임) 변경 이벤트 (#8).
 *
 * 켜져 있는 동안 [MemberEventsControl.intervalMs] 마다 `db2.open_chat_member` 의 닉네임 열을 읽어 직전 값과 비교하고,
 * 바뀐 사람마다 `/ws`(와 webhook)에 `{"event":"member_profile_changed", …}` 프레임을 보낸다.
 * 기본은 꺼짐 — 꺼져 있으면 질의도 프레임도 없다.
 *
 * 비교는 DB 에 저장된 암호문 그대로 한다(카카오톡의 닉네임 암호화는 같은 값이면 같은 암호문). 바뀐 줄만
 * 복호화하므로 한 번 읽는 비용은 테이블 크기만큼의 행 읽기 하나다. 닉네임은 프레임에만 담고 로그에 남기지 않는다.
 *
 * 데몬은 [MemberEvents] 하나만 쓴다. Main 의 연결 지점이 DB 읽기·복호화·브로드캐스트를 넘겨 [MemberEventsControl.start] 한다.
 */
object MemberEvents : MemberEventsControl(
    env = System::getenv,
    stateFile = { MemberEventsControl.stateFileIn(WorkDirs.sub("")) },
    endpoint = { Configurable.webServerEndpoint },
    ticker = DaemonTicker("Iris-MemberEvents"),
    webhook = JsonWebhook,
    deliver = BoundedWorker("Iris-MemberEvents-Webhook", MemberEventsControl.WEBHOOK_QUEUE)
)

/** 한 사람의 닉네임 열 — 복호화하지 않은 값. */
internal data class StoredNick(val enc: Int, val cipher: String?)

/** 닉네임 열을 읽고 비교해 바뀐 것을 프레임으로 만든다. 상태는 직전 값(baseline) 하나. */
class MemberWatch(
    private val query: RoomQuery,
    private val chatInfo: RoomChatInfo,
    private val decrypt: (Int, String) -> String,
    private val clock: () -> Long
) {
    private var baseline: Map<Pair<String, String>, StoredNick>? = null

    /** 지금 기억하는 사람 수 (`/ex/info`). */
    @get:Synchronized
    val tracked: Int get() = baseline?.size ?: 0

    /** 직전 값을 잊는다 — 다음 [scan] 은 기준만 잡고 프레임을 만들지 않는다. */
    @Synchronized
    fun reset() {
        baseline = null
    }

    /**
     * 한 번 읽고 비교한다. 첫 번째(또는 [reset] 뒤) 읽기는 기준만 잡는다. @return 보낼 프레임들
     *
     * 프레임을 모두 만든 뒤에만 직전 값을 바꾼다 — 방 조회가 실패해 예외가 나면 직전 값이 그대로 남아,
     * 다음 읽기에서 같은 변경을 다시 찾는다.
     */
    @Synchronized
    fun scan(): List<String> {
        val current = LinkedHashMap<Pair<String, String>, StoredNick>()
        for (row in query(MEMBER_SQL, null)) {
            val link = row["link_id"]
            val user = row["user_id"]
            if (link.isNullOrEmpty() || user.isNullOrEmpty()) continue
            // 같은 사람의 줄이 여러 개면 _id 가 큰(나중) 줄이 남는다.
            current[link to user] = StoredNick(row["enc"]?.toIntOrNull() ?: 0, row["nickname"])
        }
        val before = baseline
        if (before == null) {
            baseline = current
            return emptyList()
        }
        val now = clock()
        val frames = ArrayList<String>()
        for ((key, nick) in current) {
            val old = before[key]
            if (old == null || old == nick) continue
            val from = plain(old)
            val to = plain(nick)
            if (from == null || to == null || from == to) continue
            frames += framesFor(key.first, key.second, from, to, now)
        }
        baseline = current
        return frames
    }

    /**
     * 복호화한 닉네임. 비었거나 복호화하지 못하면 null — 암호문을 이름으로 내보내지 않는다.
     *
     * upstream `KakaoDecrypt.decrypt` 는 실패해도 예외 대신 입력을 그대로 돌려준다(pass-through). 그래서
     * `enc` 가 0 이 아닌데 결과가 입력과 같으면 실패로 본다. 예외도 실패다.
     */
    private fun plain(nick: StoredNick): String? {
        val cipher = nick.cipher?.takeIf { it.isNotEmpty() } ?: return null
        val text = try {
            decrypt(nick.enc, cipher)
        } catch (e: Exception) {
            return null
        }
        return text.takeIf { it.isNotEmpty() && (nick.enc == 0 || it != cipher) }
    }

    /** 오픈채팅 링크 하나에 연결된 방마다 프레임 하나. */
    private fun framesFor(linkId: String, userId: String, from: String, to: String, now: Long): List<String> =
        query(CHATS_SQL, arrayOf(linkId)).mapNotNull { it["id"]?.toLongOrNull() }.map { chatId ->
            frame(
                room = runCatching { chatInfo(chatId, userId.toLong())[0] }.getOrNull(),
                chatId = chatId.toString(),
                userId = userId,
                from = from,
                to = to,
                detectedAtMs = now
            )
        }

    companion object {
        internal const val MEMBER_SQL =
            "SELECT link_id, user_id, nickname, enc FROM db2.open_chat_member WHERE link_id > 0 ORDER BY _id"
        internal const val CHATS_SQL = "SELECT id FROM chat_rooms WHERE link_id = ?"
        const val EVENT = "member_profile_changed"

        fun frame(room: String?, chatId: String, userId: String, from: String, to: String, detectedAtMs: Long): String =
            buildJsonObject {
                put("event", EVENT)
                put("room", room)
                put("chat_id", chatId)
                put("user_id", userId)
                putJsonObject("changes") {
                    putJsonObject("nickname") {
                        put("from", from)
                        put("to", to)
                    }
                }
                put("detected_at_ms", detectedAtMs)
            }.toString()
    }
}

/** (간격 ms, 할 일) 을 반복 실행하고, 실행하면 멈추는 손잡이를 돌려준다. */
typealias Ticker = (Long, Runnable) -> Runnable

/**
 * 크기를 제한한 작업 큐 하나와 데몬 스레드 하나. 큐가 가득 차면 받지 않고 false 를 돌려준다 —
 * 느리거나 닿지 않는 webhook 이 감지 스레드를 막지 못하게 한다.
 */
class BoundedWorker(threadName: String, capacity: Int) : (Runnable) -> Boolean {
    private val executor = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(capacity),
        { task -> Thread(task, threadName).apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy()
    )

    override fun invoke(task: Runnable): Boolean = try {
        executor.execute(task)
        true
    } catch (e: RejectedExecutionException) {
        false
    }
}

/** 실제 [Ticker] — 데몬 스레드 하나. 스레드는 처음 예약할 때 만들어진다. */
class DaemonTicker(private val threadName: String) : Ticker {
    private val executor by lazy {
        ScheduledThreadPoolExecutor(1) { task -> Thread(task, threadName).apply { isDaemon = true } }
            .apply { removeOnCancelPolicy = true }
    }

    override fun invoke(intervalMs: Long, task: Runnable): Runnable {
        val scheduled = executor.scheduleWithFixedDelay(task, 0, intervalMs, TimeUnit.MILLISECONDS)
        return Runnable { scheduled.cancel(false) }
    }
}

/**
 * 켜고 끄기, 상태 파일, 주기 실행, 내보내기.
 *
 * 켜고 끌 때마다 세대([generation])를 올린다. 감지·전송은 시작할 때의 세대를 들고 다니다가 내보내기 직전에
 * 지금 세대와 같은지 본다 — 끈 뒤에는 진행 중이던 감지가 `/ws` 로 프레임을 보내지 않는다. `/ws` 전송은
 * 같은 잠금 안에서 확인과 함께 한다(브로드캐스트는 막히지 않는다). webhook 은 따로 큐에 넣어 보내고, 보내기
 * 직전에 세대를 확인한다(이미 보내는 중인 요청 하나는 끝까지 간다).
 *
 * @param env 환경변수 — `IRIS_MEMBER_EVENTS_MS`(읽는 간격)
 * @param stateFile 켜짐 상태를 저장할 파일. null 이면 저장하지 못한다(다시 시작하면 꺼짐)
 * @param endpoint webhook 주소 (`Configurable.webServerEndpoint`). 비었으면 보내지 않는다
 * @param webhook (주소, JSON) 을 POST 한다
 * @param deliver webhook 보내기를 감지 스레드 밖에서 실행한다. 받지 못하면(큐가 가득 참) false
 */
open class MemberEventsControl(
    env: (String) -> String?,
    private val stateFile: () -> File?,
    private val endpoint: () -> String,
    private val ticker: Ticker,
    private val webhook: (String, String) -> Unit,
    private val deliver: (Runnable) -> Boolean
) {
    val intervalMs: Long = parseInterval(env("IRIS_MEMBER_EVENTS_MS"))

    @Volatile
    private var watch: MemberWatch? = null

    @Volatile
    private var broadcast: (String) -> Unit = {}

    @Volatile
    private var running: Runnable? = null

    @Volatile
    private var shutDown = false

    private var enabledValue: Boolean? = null

    /** 켜고 끌 때마다 오른다. 다른 세대의 감지·전송은 내보내지 않는다. */
    @Volatile
    var generation: Long = 0
        private set

    @Volatile
    var events: Long = 0
        private set

    @Volatile
    var webhookDrops: Long = 0
        private set

    @Volatile
    var lastScanAtMs: Long = 0
        private set

    @Volatile
    var lastError: String? = null
        private set

    /** 켜져 있는가. 처음 물을 때 상태 파일에서 읽는다. */
    @get:Synchronized
    val enabled: Boolean
        get() = enabledValue ?: readState().also { enabledValue = it }

    /** 데몬이 한 번 부른다 (Main 의 연결 지점). 켜져 있으면 바로 읽기 시작한다. */
    @Synchronized
    fun start(
        query: RoomQuery,
        chatInfo: RoomChatInfo,
        decrypt: (Int, String) -> String,
        broadcast: (String) -> Unit,
        clock: () -> Long = System::currentTimeMillis
    ) {
        watch = MemberWatch(query, chatInfo, decrypt, clock)
        this.broadcast = broadcast
        shutDown = false
        ExInfoSections.register("member_events") { info() }
        apply()
    }

    /**
     * `POST /config/memberevents` — 상태를 저장하고, 바뀌었을 때만 다시 시작한다(같은 값이면 기준을 버리지 않는다).
     * @return 저장했으면 true
     */
    @Synchronized
    fun setEnabled(value: Boolean): Boolean {
        val changed = enabled != value
        enabledValue = value
        val saved = writeState(value)
        if (changed) apply()
        return saved
    }

    /** 데몬을 멈출 때 (Main 의 작업자 중지·종료 훅). 다시 [start] 하기 전에는 켜도 돌지 않는다. */
    @Synchronized
    fun shutdown() {
        shutDown = true
        cancel()
    }

    private fun cancel() {
        generation++
        running?.run()
        running = null
    }

    /** 켜져 있고 시작됐으면 주기 실행, 아니면 멈춤. 다시 걸 때마다 직전 값을 잊고 새로 기준을 잡는다. */
    private fun apply() {
        cancel()
        val current = watch
        if (!enabled || current == null || shutDown) return
        current.reset()
        val gen = generation
        running = ticker(intervalMs, Runnable { tick(current, gen) })
    }

    /** 한 번 읽고 바뀐 것을 내보낸다. 실패해도 다음 주기에 다시 읽는다. */
    internal fun tick(current: MemberWatch, gen: Long) {
        val frames = try {
            current.scan().also { lastError = null }
        } catch (e: SQLException) {
            failed("db", e)
        } catch (e: IllegalStateException) {
            // 닫힌 연결 등 — 다음 주기에 다시 읽는다.
            failed("db", e)
        } catch (e: RuntimeException) {
            // 예상하지 못한 오류. 주기 실행이 멈추지 않도록 잡되 따로 표시한다.
            failed("unexpected", e)
        }
        lastScanAtMs = System.currentTimeMillis()
        if (frames.isEmpty()) return
        val sent = synchronized(this) {
            if (gen != generation) return
            for (frame in frames) runCatching { broadcast(frame) }
            events += frames.size
            frames.size
        }
        println("MemberEvents: $sent profile change(s)")
        val url = endpoint()
        if (url.isEmpty()) return
        for (frame in frames) {
            if (!deliver(Runnable { post(url, frame, gen) })) webhookDrops++
        }
    }

    private fun failed(kind: String, e: Exception): List<String> {
        lastError = "$kind: ${e.javaClass.simpleName}"
        System.err.println("MemberEvents: scan failed ($lastError)")
        return emptyList()
    }

    private fun post(url: String, frame: String, gen: Long) {
        if (gen != generation) return
        runCatching { webhook(url, frame) }.onFailure {
            System.err.println("MemberEvents: webhook failed: ${it.javaClass.simpleName}")
        }
    }

    fun info(): JsonElement = buildJsonObject {
        put("enabled", enabled)
        put("running", running != null)
        put("interval_ms", intervalMs)
        put("tracked", watch.let { if (it == null) 0 else it.tracked })
        put("events", events)
        put("webhook_drops", webhookDrops)
        put("last_scan_at_ms", lastScanAtMs.takeIf { it > 0 })
        put("error", lastError)
    }

    private fun readState(): Boolean = runCatching {
        val file = stateFile()
        file != null && file.isFile && file.readText().trim() == "on"
    }.getOrDefault(false)

    /** 켜면 파일에 `on`, 끄면 파일을 지운다. 지우지 못해 파일이 남으면 저장하지 못한 것이다. */
    private fun writeState(value: Boolean): Boolean = runCatching {
        val file = stateFile()
        if (file != null) {
            if (value) file.writeText("on\n") else file.delete()
        }
        file != null && file.exists() == value
    }.getOrElse {
        System.err.println("MemberEvents: could not save state: ${it.javaClass.simpleName}")
        false
    }

    fun routes(route: Route) {
        // upstream 의 `POST /config/{name}` 보다 고정 경로가 먼저 골라진다.
        route.post("/config/memberevents") {
            val value = runCatching {
                (Json.parseToJsonElement(call.receiveText()) as JsonObject)["enable"] as JsonPrimitive
            }.getOrNull()?.booleanOrNull
            if (value == null) {
                call.respond(HttpStatusCode.BadRequest, ApiResponse(success = false, message = "missing or invalid value"))
                return@post
            }
            val saved = setEnabled(value)
            call.respond(ApiResponse(success = true, message = if (saved) "success" else "applied (not saved)"))
        }
    }

    companion object {
        const val DEFAULT_INTERVAL_MS = 3000L
        const val MIN_INTERVAL_MS = 500L

        /** webhook 큐에 쌓아 둘 수 있는 프레임 수. 넘치면 버리고 `webhook_drops` 에 센다. */
        const val WEBHOOK_QUEUE = 100
        internal const val STATE_FILE = "member_events"

        /** `IRIS_MEMBER_EVENTS_MS` — 500ms 미만이거나 숫자가 아니면 기본값. */
        fun parseInterval(value: String?): Long =
            value?.trim()?.toLongOrNull()?.takeIf { it >= MIN_INTERVAL_MS } ?: DEFAULT_INTERVAL_MS

        internal fun stateFileIn(dir: File?): File? = if (dir == null) null else File(dir, STATE_FILE)
    }
}

/** webhook — upstream 과 같은 모양의 JSON POST. 응답 본문은 읽지 않는다. */
object JsonWebhook : (String, String) -> Unit {
    private val http by lazy { OkHttpClient() }
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    override fun invoke(url: String, body: String) {
        http.newCall(Request.Builder().url(url).post(body.toRequestBody(jsonType)).build()).execute().close()
    }
}
