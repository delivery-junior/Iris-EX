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
import java.util.concurrent.ScheduledThreadPoolExecutor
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
    webhook = JsonWebhook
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

    /** 한 번 읽고 비교한다. 첫 번째(또는 [reset] 뒤) 읽기는 기준만 잡는다. @return 보낼 프레임들 */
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
        baseline = current
        if (before == null) return emptyList()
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
        return frames
    }

    /** 복호화한 닉네임. 비었거나 복호화하지 못하면 null — 암호문을 이름으로 내보내지 않는다. */
    private fun plain(nick: StoredNick): String? {
        val cipher = nick.cipher?.takeIf { it.isNotEmpty() } ?: return null
        return runCatching { decrypt(nick.enc, cipher) }.getOrNull()?.takeIf { it.isNotEmpty() }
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
 * @param env 환경변수 — `IRIS_MEMBER_EVENTS_MS`(읽는 간격)
 * @param stateFile 켜짐 상태를 저장할 파일. null 이면 저장하지 못한다(다시 시작하면 꺼짐)
 * @param endpoint webhook 주소 (`Configurable.webServerEndpoint`). 비었으면 보내지 않는다
 * @param webhook (주소, JSON) 을 POST 한다
 */
open class MemberEventsControl(
    env: (String) -> String?,
    private val stateFile: () -> File?,
    private val endpoint: () -> String,
    private val ticker: Ticker,
    private val webhook: (String, String) -> Unit
) {
    val intervalMs: Long = parseInterval(env("IRIS_MEMBER_EVENTS_MS"))

    @Volatile
    private var watch: MemberWatch? = null

    @Volatile
    private var broadcast: (String) -> Unit = {}

    @Volatile
    private var running: Runnable? = null
    private var enabledValue: Boolean? = null

    @Volatile
    var events: Long = 0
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
        ExInfoSections.register("member_events") { info() }
        apply()
    }

    /** `POST /config/memberevents` — 상태를 저장하고 바로 적용한다. @return 저장했으면 true */
    @Synchronized
    fun setEnabled(value: Boolean): Boolean {
        enabledValue = value
        val saved = writeState(value)
        apply()
        return saved
    }

    @Synchronized
    fun stop() {
        running?.run()
        running = null
    }

    /** 켜져 있고 시작됐으면 주기 실행, 아니면 멈춤. 켤 때마다 직전 값을 잊고 새로 기준을 잡는다. */
    private fun apply() {
        stop()
        val current = watch
        if (!enabled || current == null) return
        current.reset()
        running = ticker(intervalMs, Runnable { tick(current) })
    }

    /** 한 번 읽고 바뀐 것을 내보낸다. 실패해도 다음 주기에 다시 읽는다. */
    internal fun tick(current: MemberWatch) {
        val frames = try {
            current.scan().also { lastError = null }
        } catch (e: Exception) {
            lastError = e.javaClass.simpleName
            System.err.println("MemberEvents: scan failed: ${e.javaClass.simpleName}")
            emptyList()
        }
        lastScanAtMs = System.currentTimeMillis()
        if (frames.isEmpty()) return
        events += frames.size
        println("MemberEvents: ${frames.size} profile change(s)")
        val url = endpoint()
        for (frame in frames) {
            runCatching { broadcast(frame) }
            if (url.isNotEmpty()) {
                runCatching { webhook(url, frame) }.onFailure {
                    System.err.println("MemberEvents: webhook failed: ${it.javaClass.simpleName}")
                }
            }
        }
    }

    fun info(): JsonElement = buildJsonObject {
        put("enabled", enabled)
        put("running", running != null)
        put("interval_ms", intervalMs)
        put("tracked", watch.let { if (it == null) 0 else it.tracked })
        put("events", events)
        put("last_scan_at_ms", lastScanAtMs.takeIf { it > 0 })
        put("error", lastError)
    }

    private fun readState(): Boolean = runCatching {
        val file = stateFile()
        file != null && file.isFile && file.readText().trim() == "on"
    }.getOrDefault(false)

    private fun writeState(value: Boolean): Boolean = runCatching {
        val file = stateFile()
        if (file != null) {
            if (value) file.writeText("on\n") else file.delete()
        }
        file != null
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
