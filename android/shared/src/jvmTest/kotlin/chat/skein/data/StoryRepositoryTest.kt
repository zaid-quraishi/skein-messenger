package chat.skein.data

import chat.skein.AppContainer
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The status surface's client half, driven through a real [AppContainer] and a scripted
 * transport — the story analog of the sticker cache's guarantees, plus the request shapes the
 * live pass exercises.
 */
class StoryRepositoryTest {

    private class Script {
        val requests = mutableListOf<String>()
    }

    private fun harness(script: Script): AppContainer {
        val platform = TestPlatform()
        platform.handler = { request ->
            script.requests += "${request.method.value} ${request.url.encodedPath}"
            when {
                request.url.encodedPath.endsWith("/stories") && request.method == HttpMethod.Get -> respond(
                    """{"mine":[{"id":1,"kind":"text","body":"hi","palette":2,"viewed":true,"view_count":0}],"peers":[]}""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                request.method == HttpMethod.Delete -> respond(
                    "",
                    HttpStatusCode.NoContent,
                    headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                request.method == HttpMethod.Post -> respond(
                    "",
                    HttpStatusCode.NoContent,
                    headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                else -> respondError(HttpStatusCode.NotImplemented)
            }
        }
        return AppContainer(platform)
    }

    private suspend fun AppContainer.signedIn(): AppContainer {
        session.save(token = "t", userId = "1", deviceId = "d1")
        return this
    }

    @Test
    fun `delete issues the DELETE and refreshes the snapshot`() = runTest {
        val script = Script()
        val c = harness(script).signedIn()

        assertTrue(c.stories.delete(3L), "a 204 is a success")
        assertEquals(
            listOf("DELETE /api/v1/stories/3", "GET /api/v1/stories"),
            script.requests,
            "the delete fires, then the snapshot refreshes",
        )
        assertEquals(1, c.stories.snapshot.value?.mine?.size)
    }

    @Test
    fun `view issues the idempotent POST and settles the ring locally`() = runTest {
        val script = Script()
        val c = harness(script).signedIn()
        c.stories.refresh()
        script.requests.clear()

        val story = chat.skein.net.WireStory(id = 9, kind = "text")
        c.stories.view(story)

        assertEquals(listOf("POST /api/v1/stories/9/view"), script.requests)
    }
}
