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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * `PUT /conversations/{id}/draft` on the wire, and it exists for exactly one property: the
 * `draft` key is present when a draft is cleared.
 *
 * `SkeinJson` sets `explicitNulls = false`, so a `@Serializable` request class with a nullable
 * `draft` encodes a clear as `{"updated_at": …}` — and `ConversationController::setDraft`
 * validates `draft` as `present|nullable|string`, where `present` requires the KEY and not
 * merely a null value.
 */
class DraftApiTest {

    private class Recorder {
        val calls = mutableListOf<Pair<String, String>>()
        val bodies = mutableListOf<String>()

        fun record(request: HttpRequestData) {
            calls += request.method.value to request.url.encodedPathAndQuery
            (request.body as? TextContent)?.let { bodies += it.text }
        }
    }

    private fun harness(answer: () -> Pair<String, HttpStatusCode> = { NO_BODY }): Pair<AppContainer, Recorder> {
        val recorder = Recorder()
        val platform = TestPlatform()
        platform.handler = { request ->
            recorder.record(request)
            val (body, status) = answer()
            if (body.isEmpty()) {
                respond(body, status)
            } else {
                respond(body, status, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
            }
        }
        return AppContainer(platform) to recorder
    }

    @Test
    fun `a clear sends the draft key with an explicit null, and a draft sends the text`() = runTest {
        val (c, recorder) = harness()

        c.api.setDraft("91", null, AT)
        c.api.setDraft("91", "half a sentence", AT)

        assertEquals(
            listOf("PUT" to "/api/v1/conversations/91/draft", "PUT" to "/api/v1/conversations/91/draft"),
            recorder.calls,
        )
        assertEquals(
            listOf(
                """{"draft":null,"updated_at":"$AT"}""",
                """{"draft":"half a sentence","updated_at":"$AT"}""",
            ),
            recorder.bodies.toList(),
            "the key must be PRESENT on the wire, not omitted — the server validates `present`",
        )
        assertNotNull(recorder.bodies.firstOrNull())
    }

    @Test
    fun `the stored bit is the answer, and a body this client cannot read is not a store`() = runTest {
        // The third is what a server built before the bit answers. Read as NOT stored, which
        // costs a cross-device sync until the next keystroke and destroys nothing; read the
        // other way it would mark a draft synced on every server that never kept one.
        val answers = ArrayDeque(listOf(STORED, REFUSED, NO_BODY))
        val (c, _) = harness { answers.removeFirst() }

        assertEquals(true, c.api.setDraft("91", "half a sentence", AT))
        assertEquals(false, c.api.setDraft("91", "half a sentence", AT))
        assertEquals(false, c.api.setDraft("91", "half a sentence", AT))
    }

    private companion object {
        /**
         * A CLIENT clock in the shape `Timestamps.formatIso` produces; the server compares it
         * against the stamp it has stored and never against its own `now()`.
         */
        const val AT = "2026-09-04T09:30:15.250Z"

        /**
         * The two answers `ConversationController::setDraft` gives, and the one a server built
         * before the `stored` bit gives.
         */
        val STORED = """{"stored":true}""" to HttpStatusCode.OK
        val REFUSED = """{"stored":false}""" to HttpStatusCode.OK
        val NO_BODY = "" to HttpStatusCode.NoContent
    }
}
