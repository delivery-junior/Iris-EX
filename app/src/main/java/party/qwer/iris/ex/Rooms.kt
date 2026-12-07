package party.qwer.iris.ex

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import party.qwer.iris.Configurable
import party.qwer.iris.model.CommonErrorResponse

/** upstream `KakaoDB.executeQuery(sql, args)` 의 모양 — 행마다 열 이름 → 문자열 값. */
typealias RoomQuery = (String, Array<String?>?) -> List<Map<String, String?>>

/** upstream `KakaoDB.getChatInfo(chatId, userId)` 의 모양 — `[0]` 이 방 이름. */
typealias RoomChatInfo = (Long, Long) -> Array<String?>

/**
 * 방 목록·멤버 역할 (#9) — upstream `/rooms`, `/room/{id}/members` 에 선택 항목을 더한다.
 *
 * upstream 의 두 핸들러에는 한 줄씩만 들어간다(docs/UPSTREAM.md):
 *  - `GET /rooms` 첫 줄: [respondAll] — `?all=true` 일 때만 이쪽이 응답하고, 아니면 upstream 이 그대로 응답한다.
 *  - `GET /room/{id}/members` 의 `val members = …`: [withRoles] 로 감싼다 — `?roles=true` 일 때만 `role` 을 붙인다.
 *
 * DB 는 upstream 의 `KakaoDB` 메서드를 함수로 받아 읽는다(단위 테스트에서는 가짜를 넣는다).
 * 방 이름·닉네임은 응답에만 담고 로그에 남기지 않는다.
 */
object Rooms {
    const val DEFAULT_LIMIT = 30
    const val MAX_LIMIT = 100

    internal const val PAGE_SQL =
        "SELECT id, type, active_member_ids, last_updated_at FROM chat_rooms ORDER BY id LIMIT ?"
    internal const val PAGE_AFTER_SQL =
        "SELECT id, type, active_member_ids, last_updated_at FROM chat_rooms WHERE id > ? ORDER BY id LIMIT ?"
    internal const val LINK_SQL = "SELECT link_id FROM chat_rooms WHERE id = ?"
    internal const val ROLE_SQL =
        "SELECT user_id, link_member_type FROM db2.open_chat_member WHERE link_id = ? ORDER BY _id"

    /** `open_chat_member.link_member_type` → 역할. node-iris `User.getType()`·irispy-client 와 같은 대응. */
    fun roleOf(code: String?): String? = when (code?.trim()) {
        null, "" -> null
        "1" -> "HOST"
        "2" -> "NORMAL"
        "4" -> "MANAGER"
        "8" -> "BOT"
        else -> "UNKNOWN"
    }

    /** 선택 항목 켜기: `true` 또는 `1`. 그 밖의 값과 없는 값은 꺼짐(기존 동작). */
    fun flag(value: String?): Boolean = value == "true" || value == "1"

    /**
     * `GET /rooms?all=true` — 조용한 방까지 포함한 `chat_rooms` 전체를 방 ID 순으로 페이지로 준다.
     * `all` 이 꺼져 있으면 아무것도 하지 않고 false — upstream 핸들러가 기존대로 응답한다.
     */
    suspend fun respondAll(
        call: ApplicationCall,
        query: RoomQuery,
        chatInfo: RoomChatInfo,
        botId: () -> Long = { Configurable.botId }
    ): Boolean {
        val params = call.request.queryParameters
        if (!flag(params["all"])) return false
        val cursor = params["cursor"]
        if (cursor != null && cursor.toLongOrNull() == null) {
            call.respond(HttpStatusCode.BadRequest, CommonErrorResponse(message = "invalid cursor"))
            return true
        }
        val limit = (params["limit"]?.toIntOrNull() ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
        call.respond(page(cursor, limit, query, chatInfo, botId()))
        return true
    }

    /** [respondAll] 의 본문. 실패하면 빈 목록과 `error` — upstream `/rooms` 처럼 200 으로 답한다. */
    fun page(cursor: String?, limit: Int, query: RoomQuery, chatInfo: RoomChatInfo, botId: Long): ExRoomPage {
        val rows = try {
            if (cursor == null) query(PAGE_SQL, arrayOf((limit + 1).toString()))
            else query(PAGE_AFTER_SQL, arrayOf(cursor, (limit + 1).toString()))
        } catch (e: Exception) {
            System.err.println("Rooms: room list query failed: ${e.javaClass.simpleName}")
            return ExRoomPage(rooms = emptyList(), next_cursor = null, has_more = false, error = "room list query failed")
        }
        val hasMore = rows.size > limit
        val rooms = rows.take(limit).mapNotNull { room(it, chatInfo, botId) }
        return ExRoomPage(
            rooms = rooms,
            next_cursor = if (hasMore) rows[limit - 1]["id"] else null,
            has_more = hasMore
        )
    }

    private fun room(row: Map<String, String?>, chatInfo: RoomChatInfo, botId: Long): ExRoom? {
        val id = row["id"]?.toLongOrNull() ?: return null
        val members = memberIds(row["active_member_ids"])
        // upstream getRecentRooms 와 같은 이름 해석: 봇이 아닌 첫 멤버를 넘기면 1:1 방은 상대 이름이 된다.
        val representative = members?.firstOrNull { it != botId } ?: botId
        val name = runCatching { chatInfo(id, representative)[0] }.getOrNull()
        return ExRoom(
            id = id.toString(),
            name = name,
            updated_at = row["last_updated_at"],
            type = row["type"],
            member_count = members?.size
        )
    }

    /** `chat_rooms.active_member_ids`(JSON 숫자 배열). 비었거나 읽을 수 없으면 null. */
    internal fun memberIds(json: String?): List<Long>? {
        if (json.isNullOrBlank()) return null
        val array = runCatching { Json.parseToJsonElement(json) as? JsonArray }.getOrNull() ?: return null
        return array.mapNotNull { runCatching { it.jsonPrimitive.longOrNull }.getOrNull() }
    }

    /**
     * `GET /room/{id}/members?roles=true` — upstream 이 만든 멤버 목록에 `role` 을 붙인다.
     * `roles` 가 꺼져 있으면 받은 목록을 그대로 돌려준다(응답이 바뀌지 않는다).
     * 오픈채팅이 아니거나 그 사람의 행이 없으면 `role: null`.
     */
    fun withRoles(
        roles: String?,
        chatId: Long,
        members: List<Map<String, Any?>>,
        query: RoomQuery
    ): List<Map<String, Any?>> {
        if (!flag(roles)) return members
        val codes = roleCodes(chatId, query)
        return members.map { member -> member + ("role" to roleOf(codes[member["user_id"]?.toString()])) }
    }

    /** user_id → link_member_type. 오픈채팅이 아니거나 읽지 못하면 빈 map. 같은 사람이 여러 줄이면 마지막(_id 가 큰) 줄. */
    private fun roleCodes(chatId: Long, query: RoomQuery): Map<String, String?> = try {
        val linkId = query(LINK_SQL, arrayOf(chatId.toString())).firstOrNull()?.get("link_id")
        if (linkId.isNullOrEmpty()) emptyMap()
        else query(ROLE_SQL, arrayOf(linkId)).mapNotNull { row -> row["user_id"]?.let { it to row["link_member_type"] } }.toMap()
    } catch (e: Exception) {
        System.err.println("Rooms: member role query failed: ${e.javaClass.simpleName}")
        emptyMap()
    }
}

@Serializable
data class ExRoomPage(
    val rooms: List<ExRoom>,
    /** 다음 페이지를 읽을 때 `cursor` 로 그대로 넘기는 값. 마지막 페이지면 null. */
    val next_cursor: String?,
    val has_more: Boolean,
    val error: String? = null
)

@Serializable
data class ExRoom(
    val id: String,
    val name: String?,
    val updated_at: String?,
    /** `chat_rooms.type` 그대로 (`MultiChat`, `DirectChat`, `OM` …) — docs/API.md 의 표 */
    val type: String?,
    /** `chat_rooms.active_member_ids` 의 길이. 읽을 수 없으면 null */
    val member_count: Int?
)
