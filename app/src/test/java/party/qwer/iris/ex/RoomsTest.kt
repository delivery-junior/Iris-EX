package party.qwer.iris.ex

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import party.qwer.iris.Configurable

/**
 * #9 — `GET /rooms?all=true` 와 `GET /room/{id}/members?roles=true`.
 *
 * DB 는 SQL 문과 인자를 받아 미리 정한 행을 돌려주는 가짜다. 이름·ID 는 모두 가짜 값.
 */
class RoomsTest {
    private val bot = 9000000001L

    /** chat_rooms 를 흉내 낸다 — id 순 정렬, `id > ?`, `LIMIT ?` 를 SQL 과 같은 뜻으로 적용. */
    private class FakeRooms(private val rows: List<Map<String, String?>>) {
        val calls = mutableListOf<Pair<String, List<String?>>>()
        val query: RoomQuery = { sql, args ->
            val a = args!!.toList()
            calls += sql to a
            val sorted = rows.sortedBy { it["id"]!!.toLong() }
            when (sql) {
                Rooms.PAGE_SQL -> sorted.take(a[0]!!.toInt())
                Rooms.PAGE_AFTER_SQL -> sorted.filter { it["id"]!!.toLong() > a[0]!!.toLong() }.take(a[1]!!.toInt())
                else -> error("unexpected sql")
            }
        }
    }

    private fun room(id: Long, type: String, members: String?, updated: String? = "1796551234") =
        mapOf("id" to id.toString(), "type" to type, "active_member_ids" to members, "last_updated_at" to updated)

    private val names: RoomChatInfo = { chatId, rep -> arrayOf("room-$chatId-for-$rep", "sender") }

    @Test
    fun pagesWalkEveryRoomInIdOrderAndStop() {
        val fake = FakeRooms(
            listOf(
                room(3, "OM", "[9000000101,9000000102]"),
                room(1, "MultiChat", "[9000000001,9000000101,9000000102]", updated = null),
                room(2, "DirectChat", "[9000000101]"),
            )
        )
        val first = Rooms.page(null, 2, fake.query, names, bot)
        assertEquals(listOf("1", "2"), first.rooms.map { it.id })
        assertTrue(first.has_more)
        assertEquals("2", first.next_cursor)
        assertNull(first.error)
        // 봇이 아닌 첫 멤버로 이름을 푼다 (upstream getRecentRooms 와 같음)
        assertEquals("room-1-for-9000000101", first.rooms[0].name)
        assertEquals("MultiChat", first.rooms[0].type)
        assertEquals(3, first.rooms[0].member_count)
        assertNull(first.rooms[0].updated_at)
        assertEquals("1796551234", first.rooms[1].updated_at)
        assertEquals(Rooms.PAGE_SQL to listOf<String?>("3"), fake.calls[0])

        val second = Rooms.page(first.next_cursor, 2, fake.query, names, bot)
        assertEquals(listOf("3"), second.rooms.map { it.id })
        assertFalse(second.has_more)
        assertNull(second.next_cursor)
        assertEquals(Rooms.PAGE_AFTER_SQL to listOf<String?>("2", "3"), fake.calls[1])
    }

    @Test
    fun roomsWithoutUsableMembersFallBackToTheBot() {
        val fake = FakeRooms(
            listOf(
                room(1, "MemoChat", null),
                room(2, "MultiChat", "not json"),
                room(3, "MultiChat", "[9000000001]"),
                room(4, "MultiChat", "{\"a\":1}"),
                room(5, "MultiChat", "[\"x\", {\"a\":1}, 9000000103]"),
            )
        )
        val page = Rooms.page(null, 10, fake.query, names, bot)
        assertEquals(
            listOf("room-1-for-$bot", "room-2-for-$bot", "room-3-for-$bot", "room-4-for-$bot", "room-5-for-9000000103"),
            page.rooms.map { it.name }
        )
        assertEquals(listOf(null, null, 1, null, 1), page.rooms.map { it.member_count })
    }

    @Test
    fun badRowsAndNameFailuresDoNotBreakThePage() {
        val rows = listOf(
            mapOf("id" to null, "type" to "MultiChat"),
            mapOf("id" to "not-a-number", "type" to "MultiChat"),
            room(7, "OD", "[9000000101]"),
        )
        val page = Rooms.page(null, 10, { _, _ -> rows }, { _, _ -> error("decrypt failed") }, bot)
        assertEquals(1, page.rooms.size)
        assertEquals("7", page.rooms[0].id)
        assertNull(page.rooms[0].name)
        assertEquals("OD", page.rooms[0].type)
    }

    @Test
    fun aFailedQueryAnswersWithAnEmptyListAndAnError() {
        val page = Rooms.page(null, 10, { _, _ -> throw IllegalStateException("no such table") }, names, bot)
        assertEquals(emptyList<ExRoom>(), page.rooms)
        assertFalse(page.has_more)
        assertNull(page.next_cursor)
        assertEquals("room list query failed", page.error)
    }

    @Test
    fun flagAcceptsTrueAndOneOnly() {
        assertTrue(Rooms.flag("true"))
        assertTrue(Rooms.flag("1"))
        assertFalse(Rooms.flag(null))
        assertFalse(Rooms.flag("false"))
        assertFalse(Rooms.flag("yes"))
    }

    @Test
    fun linkMemberTypeMapsToRoles() {
        assertEquals("HOST", Rooms.roleOf("1"))
        assertEquals("NORMAL", Rooms.roleOf("2"))
        assertEquals("MANAGER", Rooms.roleOf(" 4 "))
        assertEquals("BOT", Rooms.roleOf("8"))
        assertEquals("UNKNOWN", Rooms.roleOf("16"))
        assertNull(Rooms.roleOf(null))
        assertNull(Rooms.roleOf(""))
    }

    @Test
    fun memberIdsReadsOnlyNumbers() {
        assertNull(Rooms.memberIds(null))
        assertNull(Rooms.memberIds(" "))
        assertNull(Rooms.memberIds("[1,"))
        assertEquals(listOf(1L, 2L), Rooms.memberIds("[1, \"2\", \"x\", null, [3]]"))
    }

    // ── /room/{id}/members?roles=true ───────────────────────────

    private val members = listOf<Map<String, Any?>>(
        mapOf("user_id" to 9000000101L, "nickname" to "가짜사용자1", "profile_image_url" to null, "privilege" to 0),
        mapOf("user_id" to 9000000102L, "nickname" to "가짜사용자2"),
        mapOf("user_id" to 9000000103L, "nickname" to "Fake User 3"),
        mapOf("nickname" to "no id"),
    )

    @Test
    fun withoutRolesTheListIsReturnedUntouched() {
        val query: RoomQuery = { _, _ -> error("must not query") }
        assertSame(members, Rooms.withRoles(null, 1, members, query))
        assertSame(members, Rooms.withRoles("false", 1, members, query))
    }

    @Test
    fun openChatMembersGetTheirRole() {
        val calls = mutableListOf<Pair<String, List<String?>>>()
        val query: RoomQuery = { sql, args ->
            calls += sql to args!!.toList()
            when (sql) {
                Rooms.LINK_SQL -> listOf(mapOf("link_id" to "700000001"))
                Rooms.ROLE_SQL -> listOf(
                    mapOf("user_id" to "9000000101", "link_member_type" to "2"),
                    // 같은 사람의 나중 줄(_id 가 큰 쪽)이 이긴다
                    mapOf("user_id" to "9000000101", "link_member_type" to "1"),
                    mapOf("user_id" to "9000000102", "link_member_type" to "4"),
                    mapOf("user_id" to null, "link_member_type" to "8"),
                )
                else -> error("unexpected sql")
            }
        }
        val out = Rooms.withRoles("true", 18014398509486226L, members, query)
        assertEquals(listOf("HOST", "MANAGER", null, null), out.map { it["role"] })
        assertTrue(out.all { it.containsKey("role") })
        // 기존 키는 그대로
        assertEquals("가짜사용자1", out[0]["nickname"])
        assertEquals(0, out[0]["privilege"])
        assertEquals(Rooms.LINK_SQL to listOf<String?>("18014398509486226"), calls[0])
        assertEquals(Rooms.ROLE_SQL to listOf<String?>("700000001"), calls[1])
    }

    @Test
    fun nonOpenChatsHaveNullRoles() {
        val noLink: RoomQuery = { sql, _ -> if (sql == Rooms.LINK_SQL) listOf(mapOf("link_id" to null)) else error("no") }
        assertEquals(listOf(null, null, null, null), Rooms.withRoles("1", 1, members, noLink).map { it["role"] })
        val emptyLink: RoomQuery = { sql, _ -> if (sql == Rooms.LINK_SQL) listOf(mapOf("link_id" to "")) else error("no") }
        assertEquals(listOf(null, null, null, null), Rooms.withRoles("1", 1, members, emptyLink).map { it["role"] })
        val noRoom: RoomQuery = { _, _ -> emptyList() }
        assertEquals(listOf(null, null, null, null), Rooms.withRoles("1", 1, members, noRoom).map { it["role"] })
    }

    @Test
    fun aFailedRoleQueryLeavesRolesNull() {
        val broken: RoomQuery = { sql, _ ->
            if (sql == Rooms.LINK_SQL) listOf(mapOf("link_id" to "700000001")) else throw IllegalStateException("no such column")
        }
        val out = Rooms.withRoles("true", 1, members, broken)
        assertEquals(listOf(null, null, null, null), out.map { it["role"] })
    }

    // ── HTTP: upstream 핸들러 앞에 붙는 모양 그대로 ─────────────────

    private fun withRoomsRoute(fake: FakeRooms, block: suspend (io.ktor.client.HttpClient) -> Unit) = testApplication {
        application {
            install(ContentNegotiation) { json() }
            routing {
                get("/rooms") {
                    if (Rooms.respondAll(call, fake.query, names) { bot }) return@get
                    call.respondText("upstream")
                }
            }
        }
        block(client)
    }

    private suspend fun io.ktor.client.HttpClient.json(path: String): JsonObject =
        Json.parseToJsonElement(get(path).bodyAsText()).jsonObject

    @Test
    fun withoutAllTheUpstreamHandlerAnswers() {
        val fake = FakeRooms(listOf(room(1, "MultiChat", "[]")))
        withRoomsRoute(fake) { client ->
            assertEquals("upstream", client.get("/rooms").bodyAsText())
            assertEquals("upstream", client.get("/rooms?limit=5").bodyAsText())
            assertEquals("upstream", client.get("/rooms?all=false").bodyAsText())
        }
        assertEquals(0, fake.calls.size)
    }

    @Test
    fun allPagesThroughHttp() {
        val fake = FakeRooms((1L..35L).map { room(it, "MultiChat", "[9000000101]") })
        withRoomsRoute(fake) { client ->
            val first = client.json("/rooms?all=true")
            assertEquals(30, first["rooms"]!!.jsonArray.size)
            assertEquals("true", first["has_more"]!!.jsonPrimitive.content)
            assertEquals("30", first["next_cursor"]!!.jsonPrimitive.content)
            val room = first["rooms"]!!.jsonArray[0].jsonObject
            assertEquals(setOf("id", "name", "updated_at", "type", "member_count"), room.keys)
            assertEquals("1", room["id"]!!.jsonPrimitive.content)

            val last = client.json("/rooms?all=1&cursor=30&limit=50")
            assertEquals(5, last["rooms"]!!.jsonArray.size)
            assertEquals("false", last["has_more"]!!.jsonPrimitive.content)
            assertEquals(JsonNull, last["next_cursor"])

            assertEquals(1, client.json("/rooms?all=true&limit=0")["rooms"]!!.jsonArray.size)
            assertEquals(30, client.json("/rooms?all=true&limit=abc")["rooms"]!!.jsonArray.size)
            assertEquals(35, client.json("/rooms?all=true&limit=1000")["rooms"]!!.jsonArray.size)

            val bad = client.get("/rooms?all=true&cursor=abc")
            assertEquals(HttpStatusCode.BadRequest, bad.status)
            assertEquals("invalid cursor", Json.parseToJsonElement(bad.bodyAsText()).jsonObject["message"]!!.jsonPrimitive.content)
        }
        assertEquals(listOf<String?>("101"), fake.calls.last { it.first == Rooms.PAGE_SQL }.second)
    }

    @Test
    fun defaultBotIdIsTheConfiguredOne() {
        var seen: Long? = null
        val fake = FakeRooms(listOf(room(1, "MemoChat", null)))
        testApplication {
            application {
                install(ContentNegotiation) { json() }
                routing {
                    get("/rooms") {
                        Rooms.respondAll(call, fake.query, { _, rep -> seen = rep; arrayOf("x") })
                    }
                }
            }
            assertEquals(HttpStatusCode.OK, client.get("/rooms?all=true").status)
        }
        assertEquals(Configurable.botId, seen)
    }
}
