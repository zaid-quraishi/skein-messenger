package chat.skein.net

import chat.skein.AppContainer
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class BearerOriginTest {

    private val seen = mutableListOf<Pair<io.ktor.http.Url, String?>>()

    private suspend fun container(): AppContainer {
        val platform = TestPlatform()
        platform.handler = { request ->
            seen += request.url to request.headers[HttpHeaders.Authorization]
            respond("", HttpStatusCode.OK)
        }
        return AppContainer(platform).also { it.session.save(token = "secret-token", userId = "1", deviceId = "d1") }
    }

    @Test
    fun `the API origin gets the bearer token`() = runTest {
        val c = container()
        val api = "${c.endpoints.baseUrl}/api/v1/avatars/ab/x"
        c.http.get(api)
        assertEquals(listOf("Bearer secret-token"), seen.map { it.second })
    }

    @Test
    fun `any other origin never does`() = runTest {
        val c = container()
        val base = io.ktor.http.Url(c.endpoints.baseUrl)
        val foreign = listOf(
            "https://attacker.example/a.png",
            "${base.protocol.name}://${base.host}:${base.port + 1}/api/v1/x",
            "https://${base.host}:${base.port}/api/v1/x".takeIf { base.protocol.name != "https" }
                ?: "http://${base.host}:${base.port}/api/v1/x",
            "${base.protocol.name}://${base.host}.attacker.example:${base.port}/a.png",
        )
        foreign.forEach { c.http.get(it) }
        assertEquals(foreign.size, seen.size)
        seen.forEach { (url, auth) -> assertNull(auth, "bearer token sent to $url") }
    }

    /**
     * The client follows redirects, and the token is attached before the first hop, so a
     * redirect off the API is the other way the token could leave. It must not travel to the
     * new origin, and a redirect that arrives AT the API from outside must not pick it up on
     * the way.
     */
    @Test
    fun `a redirect never carries the token to another origin`() = runTest {
        val platform = TestPlatform()
        val api = SkeinEndpoints().baseUrl
        val scheme = io.ktor.http.Url(api).protocol.name
        platform.handler = { request ->
            seen += request.url to request.headers[HttpHeaders.Authorization]
            when (request.url.encodedPath) {
                "/out" -> respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://attacker.example/a.png"))
                "/in" -> respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "$api/api/v1/me"))
                else -> respond("", HttpStatusCode.OK)
            }
        }
        val c = AppContainer(platform).also { it.session.save(token = "secret-token", userId = "1", deviceId = "d1") }

        c.http.get("$api/out")
        assertEquals("attacker.example", seen.last().first.host, "the redirect was followed, so this test sees both hops")
        assertEquals(listOf("Bearer secret-token", null), seen.map { it.second }, "API to a foreign host")

        seen.clear()
        c.http.get("$scheme://attacker.example/in")
        assertEquals(listOf<String?>(null, null), seen.map { it.second }, "a foreign host to the API")
    }
}
