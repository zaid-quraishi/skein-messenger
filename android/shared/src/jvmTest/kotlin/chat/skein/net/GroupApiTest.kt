package chat.skein.net

import chat.skein.AppContainer
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.request.HttpRequestData
import io.ktor.client.utils.EmptyContent
import io.ktor.content.TextContent
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The group REST surface, round-tripped against the fake [SkeinApi]. */
class GroupApiTest {

    private class Recorder {
        val calls = mutableListOf<Pair<String, String>>()
        var lastBody: String? = null

        fun record(request: HttpRequestData) {
            calls += request.method.value to request.url.encodedPathAndQuery
            lastBody = (request.body as? TextContent)?.text ?: if (request.body is EmptyContent) null else null
        }
    }

    private fun harness(response: String = "{}", status: HttpStatusCode = HttpStatusCode.OK): Pair<AppContainer, Recorder> {
        val recorder = Recorder()
        val platform = TestPlatform()
        platform.handler = { request ->
            recorder.record(request)
            respond(response, status, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
        }
        return AppContainer(platform) to recorder
    }

    private val conversationResponse = """
        {"conversation":{"id":"91","type":"group","title":"Sunday football","last_seq":1,"last_rev":1,
                         "member_count":3,"min_read_seq":0,"min_delivered_seq":0,
                         "participants":[{"user_id":"7","role":"admin","joined_at":"2024-01-01T00:00:00Z"}]},
         "users":[{"id":"7","username":"ravi_k","display_name":"Ravi"},
                  {"id":"42","username":"asha","display_name":"Asha"}]}
    """.trimIndent()

    /**
     * `201`, and the client treats it identically to the idempotent replay's `201` — a
     * different status on the retry would tell the caller which attempt committed, which is
     * the fact the creation key exists to make irrelevant.
     */
    @Test
    fun `createGroup posts the title, usernames and the client-minted creation key`() = runTest {
        val (c, recorder) = harness(conversationResponse, HttpStatusCode.Created)

        val response = c.api.createGroup("Sunday football", listOf("asha", "priya"), creationKey = "key-1")

        assertEquals("POST" to "/api/v1/conversations/groups", recorder.calls.single())
        val body = assertNotNull(SkeinJson.parseToJsonElement(assertNotNull(recorder.lastBody)).jsonObject)
        assertEquals("Sunday football", body["title"]?.jsonPrimitive?.content)
        assertEquals("key-1", body["creation_key"]?.jsonPrimitive?.content)
        assertEquals(2, assertNotNull(body["usernames"] as? kotlinx.serialization.json.JsonArray).size)

        assertEquals("91", response.conversation.id)
        assertEquals(3L, response.conversation.memberCount)
        assertEquals(0L, response.conversation.minReadSeq, "0 must survive as 0, not become null")
        assertEquals(1, response.conversation.participants.size, "a group's delta row carries only the requester")
    }

    /**
     * One target per call, answered with the new roster so the caller does not have to race
     * its own change to render it.
     */
    @Test
    fun `addParticipant posts one username and returns the updated conversation`() = runTest {
        val (c, recorder) = harness(conversationResponse)

        val response = c.api.addParticipant("91", "asha")

        assertEquals("POST" to "/api/v1/conversations/91/participants", recorder.calls.single())
        assertEquals("asha", SkeinJson.parseToJsonElement(assertNotNull(recorder.lastBody)).jsonObject["username"]?.jsonPrimitive?.content)
        assertEquals(2, response.users.size)
    }

    /**
     * Leave and remove are different routes because they have different authorisation,
     * different succession behaviour and different system messages. `/me` mirrors `PUT
     * /devices/me/push-token`.
     */
    @Test
    fun `remove and leave are distinct routes`() = runTest {
        val (c, recorder) = harness(status = HttpStatusCode.NoContent)

        c.api.removeParticipant("91", "42")
        c.api.leaveGroup("91")

        assertEquals(
            listOf(
                "DELETE" to "/api/v1/conversations/91/participants/42",
                "DELETE" to "/api/v1/conversations/91/participants/me",
            ),
            recorder.calls,
        )
    }

    @Test
    fun `role, title and avatar are single-field PUTs`() = runTest {
        val (c, recorder) = harness(status = HttpStatusCode.NoContent)

        c.api.setParticipantRole("91", "42", "admin")
        assertEquals("PUT" to "/api/v1/conversations/91/participants/42/role", recorder.calls.last())
        assertEquals("admin", SkeinJson.parseToJsonElement(assertNotNull(recorder.lastBody)).jsonObject["role"]?.jsonPrimitive?.content)

        c.api.setGroupTitle("91", "New name")
        assertEquals("PUT" to "/api/v1/conversations/91/title", recorder.calls.last())

        c.api.setGroupAvatar("91", null)
        assertEquals("PUT" to "/api/v1/conversations/91/avatar", recorder.calls.last())
    }

    /**
     * The roster is unpaginated: the 500-member cap *is* the bound. Watermarks are
     * deliberately absent, and [WireParticipant]'s defaults absorb that.
     */
    @Test
    fun `participants returns the full roster and the profiles it needs`() = runTest {
        val (c, recorder) = harness(
            """{"participants":[{"user_id":"7","role":"admin","joined_at":"2024-01-01T00:00:00Z"},
                                {"user_id":"42","role":"member","joined_at":"2024-01-02T00:00:00Z"}],
                "users":[{"id":"7","username":"ravi_k","display_name":"Ravi"},
                         {"id":"42","username":"asha","display_name":"Asha"}]}""",
        )

        val roster = c.api.participants("91")

        assertEquals("GET" to "/api/v1/conversations/91/participants", recorder.calls.single())
        assertEquals(listOf("7", "42"), roster.participants.map { it.userId })
        assertEquals(0L, roster.participants.first().lastReadSeq, "no watermarks on this endpoint, by design")
        assertEquals(2, roster.users.size)
    }

    @Test
    fun `user lookup by username and by ids hit one endpoint with different parameters`() = runTest {
        val (c, recorder) = harness("""{"user":{"id":"42","username":"asha","display_name":"Asha"}}""")
        assertEquals("42", c.api.userByUsername("asha").id)
        assertEquals("GET" to "/api/v1/users?username=asha", recorder.calls.single())

        val (c2, recorder2) = harness("""{"users":[{"id":"7"},{"id":"42"}]}""")
        assertEquals(2, c2.api.usersByIds(listOf("7", "42")).size)
        assertEquals("GET" to "/api/v1/users?ids=7%2C42", recorder2.calls.single())
    }

    /**
     * No request at all for an empty batch: the whole point of the batched lookup is to
     * replace N "Someone" renders with one call, and zero should cost zero.
     */
    @Test
    fun `usersByIds makes no request for an empty list`() = runTest {
        val (c, recorder) = harness()
        assertTrue(c.api.usersByIds(emptyList()).isEmpty())
        assertTrue(recorder.calls.isEmpty())
    }

    /**
     * None of these enters the outbox: it carries `MSG_SEND` only. Queuing a membership change
     * would replay it against a group whose state has since moved on.
     */
    @Test
    fun `group calls leave the outbox empty`() = runTest {
        val (c, _) = harness(conversationResponse, HttpStatusCode.Created)
        c.session.save(token = "t", userId = "me", deviceId = "d1")

        c.api.createGroup("Sunday football", listOf("asha"), creationKey = "key-1")
        c.api.addParticipant("91", "priya")

        assertEquals(0L, c.write.write { c.db.outboxQueries.queuedCount().executeAsOne() })
    }

    /** A non-2xx is a plain failure, not a silent success: nothing here is fire-and-forget. */
    @Test
    fun `a rejected create surfaces as a failure`() = runTest {
        val platform = TestPlatform()
        platform.handler = { respondError(HttpStatusCode.UnprocessableEntity) }
        val c = AppContainer(platform)

        assertNotNull(runCatching { c.api.createGroup("x", emptyList(), "key-1") }.exceptionOrNull())
    }

    /**
     * Sanity on the recorder itself — a DELETE carries no body, so `lastBody` is null and the
     * assertions above are reading a real value rather than a stale one.
     */
    @Test
    fun `a delete carries no body`() = runTest {
        val (c, recorder) = harness(status = HttpStatusCode.NoContent)
        c.api.leaveGroup("91")
        assertNull(recorder.lastBody)
        assertEquals(HttpMethod.Delete.value, recorder.calls.single().first)
    }
}
