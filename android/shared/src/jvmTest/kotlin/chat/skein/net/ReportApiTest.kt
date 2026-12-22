package chat.skein.net

import chat.skein.AppContainer
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.content.TextContent
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * `POST /reports` — the payload's shape, which is the whole of what this client can get wrong
 * about reporting.
 */
class ReportApiTest {

    /** The keys a report may never carry, lower-cased — `Scrub::FORBIDDEN`'s content half. */
    private val forbidden = setOf("body", "preview", "text", "content")

    private class Recorder {
        val calls = mutableListOf<Pair<String, String>>()
        var lastBody: String? = null

        fun record(request: HttpRequestData) {
            calls += request.method.value to request.url.encodedPathAndQuery
            lastBody = (request.body as? TextContent)?.text
        }
    }

    private fun harness(): Pair<AppContainer, Recorder> {
        val recorder = Recorder()
        val platform = TestPlatform()
        platform.handler = { request ->
            recorder.record(request)
            respond(
                """{"report_id":4471}""",
                HttpStatusCode.Created,
                headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }
        return AppContainer(platform) to recorder
    }

    private fun keysOf(element: JsonElement): List<String> = when (element) {
        is JsonObject -> element.keys.toList() + element.values.flatMap { keysOf(it) }
        is JsonArray -> element.flatMap { keysOf(it) }
        else -> emptyList()
    }

    /**
     * A message report carries FIVE keys and they are all ids, a word from the closed set, and
     * the reporter's own sentence. `assertContentEquals` on the whole key list rather than
     * five `assertTrue`s: a sixth key added later fails this, which is the point.
     */
    @Test
    fun `a message report carries ids and a reason and nothing else`() = runTest {
        val (c, recorder) = harness()

        val id = c.api.report(
            reportedUserId = "77",
            reason = "harassment",
            conversationId = "12",
            messageId = "4471",
            note = "kept it up after I asked them to stop",
        )

        assertEquals(4471L, id, "the id the operator resolves — ProblemReportResponse's key, one shape for both")
        assertEquals(listOf("POST" to "/api/v1/reports"), recorder.calls)

        val body = SkeinJson.parseToJsonElement(assertNotNull(recorder.lastBody)).jsonObject
        assertContentEquals(
            listOf("reported_user_id", "reason", "conversation_id", "message_id", "note"),
            body.keys.toList(),
            "the whole payload — ids, a reason, and the reporter's own words",
        )
        assertEquals("77", body["reported_user_id"]?.jsonPrimitive?.content)
        assertEquals("harassment", body["reason"]?.jsonPrimitive?.content)
        assertEquals("12", body["conversation_id"]?.jsonPrimitive?.content)
        assertEquals("4471", body["message_id"]?.jsonPrimitive?.content)
    }

    /**
     * The rule stated on the wire rather than on the type: nothing anywhere in the tree is a
     * key that could carry message content.
     *
     * The note deliberately contains three of the four forbidden words as *text*, because that
     * is the realistic case — somebody describing what happened — and it must not trip this.
     */
    @Test
    fun `no key anywhere in a report could carry a message body`() = runTest {
        val (c, recorder) = harness()

        c.api.report(
            reportedUserId = "77",
            reason = "spam",
            conversationId = "12",
            messageId = "4471",
            note = "the body of the text had no preview",
        )

        val keys = keysOf(SkeinJson.parseToJsonElement(assertNotNull(recorder.lastBody))).map { it.lowercase() }
        assertTrue(keys.isNotEmpty(), "the body parsed to something")
        assertTrue(
            keys.none { it in forbidden },
            "a report may carry no body, preview, text or content key — found ${keys.filter { it in forbidden }}",
        )
    }

    /**
     * Reporting a PERSON rather than a message omits both optional ids, and omits them rather
     * than sending nulls: `explicitNulls = false`, so an absent key is what the server's
     * `nullable` means.
     *
     * A blank note goes the same way. The reporter opened the field and typed nothing, which
     * is the same thing as not opening it — and an empty string stored in a `note` column
     * would be a second way of saying null for an operator to have to read past.
     */
    @Test
    fun `a report naming only a person omits the message id, and a blank note omits the note`() = runTest {
        val (c, recorder) = harness()

        c.api.report(reportedUserId = "77", reason = "other", conversationId = "12", messageId = null, note = "   ")

        val body = SkeinJson.parseToJsonElement(assertNotNull(recorder.lastBody)).jsonObject
        assertContentEquals(listOf("reported_user_id", "reason", "conversation_id"), body.keys.toList())
    }

    /**
     * A message id with no conversation beside it is dropped rather than sent.
     *
     * The server verifies the message against the conversation the caller named, so an id with
     * no conversation names nothing verifiable and answers `422 required_with` — a refusal
     * about the caller's own payload. Dropping it here is not a second validator: it is this
     * method declining to construct a request that is meaningless by its own contract, and
     * what the caller gets instead is the report about the person, which is what they can
     * have.
     */
    @Test
    fun `a message id with no conversation is not sent`() = runTest {
        val (c, recorder) = harness()

        c.api.report(reportedUserId = "77", reason = "spam", conversationId = null, messageId = "4471", note = null)

        val body = SkeinJson.parseToJsonElement(assertNotNull(recorder.lastBody)).jsonObject
        assertContentEquals(listOf("reported_user_id", "reason"), body.keys.toList())
    }

    /**
     * The closed set is the SERVER's, in the server's own words.
     *
     * `reports_reason_check` enforces exactly these three in the schema, so a client that
     * translated them, title-cased them or reordered a picker into sending a display label
     * would have every report refused by a `23514` that nobody would connect to a translation.
     * The picker draws [chat.skein.ui] labels from these values and sends the values.
     */
    @Test
    fun `the reason set is the server's own three words`() {
        assertContentEquals(listOf("spam", "harassment", "other"), REPORT_REASONS)
        assertEquals(500, REPORT_NOTE_MAX, "FileReport's own bound on the note")
    }
}
