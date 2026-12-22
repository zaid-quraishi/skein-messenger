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

/** `POST /problem-reports`, request shape and the one rule that matters. */
class ProblemReportApiTest {

    /** Every key the server refuses, lower-cased — its own list, restated once. */
    private val forbidden = setOf("body", "preview", "text", "message", "content")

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
                """{"report_id":8123}""",
                HttpStatusCode.Created,
                headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }
        return AppContainer(platform) to recorder
    }

    /** Every key in the tree, at every depth, so a nested one cannot hide. */
    private fun keysOf(element: JsonElement): List<String> = when (element) {
        is JsonObject -> element.keys.toList() + element.values.flatMap { keysOf(it) }
        is JsonArray -> element.flatMap { keysOf(it) }
        else -> emptyList()
    }

    @Test
    fun `problemReport posts the note, the build and the entries, and answers the report id`() = runTest {
        val (c, recorder) = harness()

        val id = c.api.problemReport(
            note = "the send button did nothing",
            entries = listOf(ProblemReportEntry(level = "info", event = "problem.report", at = 1_700_000_000_000L)),
            appVersion = "1.4.2",
            platform = "android",
            osVersion = "15",
        )

        assertEquals(8123L, id, "the id is what support greps and the user quotes")
        assertEquals(listOf("POST" to "/api/v1/problem-reports"), recorder.calls)

        val body = SkeinJson.parseToJsonElement(assertNotNull(recorder.lastBody)).jsonObject
        assertEquals("the send button did nothing", body["note"]?.jsonPrimitive?.content)
        assertEquals("1.4.2", body["app_version"]?.jsonPrimitive?.content)
        assertEquals("android", body["platform"]?.jsonPrimitive?.content)
        assertEquals("15", body["os_version"]?.jsonPrimitive?.content)

        val entries = assertNotNull(body["entries"] as? JsonArray, "entries is required and may not be empty")
        assertEquals(1, entries.size)
        assertContentEquals(
            listOf("level", "event", "at"),
            entries.single().jsonObject.keys.toList(),
            "an entry is exactly these three fields — none of them content",
        )
    }

    @Test
    fun `no key anywhere in a problem report is one the server refuses`() = runTest {
        val (c, recorder) = harness()

        c.api.problemReport(
            note = "the message body had no preview text",
            entries = listOf(
                ProblemReportEntry(level = "warn", event = "socket.reconnect", at = 1L),
                ProblemReportEntry(level = "info", event = "problem.report", at = 2L),
            ),
            appVersion = "1.4.2",
            platform = "android",
            osVersion = "15",
        )

        val keys = keysOf(SkeinJson.parseToJsonElement(assertNotNull(recorder.lastBody))).map { it.lowercase() }
        assertTrue(keys.isNotEmpty(), "the body parsed to something")
        assertTrue(
            keys.none { it in forbidden },
            "a report may carry no body, preview, text, message or content key — found ${keys.filter { it in forbidden }}",
        )
    }

    /**
     * The caps are the server's, restated in [SkeinApi.problemReport] so a long value cannot
     * lose the whole report to a 422 over a field nobody reads carefully. This is the test
     * that says the truncation is deliberate rather than incidental — and `note`'s 500 is the
     * one a user can actually reach.
     */
    @Test
    fun `problemReport truncates to the server's own caps rather than losing the report`() = runTest {
        val (c, recorder) = harness()

        c.api.problemReport(
            note = "n".repeat(900),
            entries = listOf(ProblemReportEntry(level = "info", event = "problem.report", at = 1L)),
            appVersion = "v".repeat(64),
            platform = "p".repeat(64),
            osVersion = "o".repeat(64),
        )

        val body = SkeinJson.parseToJsonElement(assertNotNull(recorder.lastBody)).jsonObject
        assertEquals(500, body["note"]?.jsonPrimitive?.content?.length, "ProblemReportController's max:500")
        assertEquals(32, body["app_version"]?.jsonPrimitive?.content?.length, "max:32")
        assertEquals(16, body["platform"]?.jsonPrimitive?.content?.length, "max:16")
        assertEquals(32, body["os_version"]?.jsonPrimitive?.content?.length, "max:32")
    }

    /**
     * `explicitNulls = false` is why the three optional strings are nullable rather than
     * defaulted to a word meaning "we didn't say": a null note is an absent key, which is what
     * `nullable` on the server means, and not the string `"null"`.
     */
    @Test
    fun `a report with no note omits the key rather than sending null`() = runTest {
        val (c, recorder) = harness()

        c.api.problemReport(
            note = null,
            entries = listOf(ProblemReportEntry(level = "info", event = "problem.report", at = 1L)),
            appVersion = "1.4.2",
            platform = "android",
            osVersion = "15",
        )

        val body = SkeinJson.parseToJsonElement(assertNotNull(recorder.lastBody)).jsonObject
        assertTrue("note" !in body.keys, "absent, not null: ${body.keys}")
    }
}
