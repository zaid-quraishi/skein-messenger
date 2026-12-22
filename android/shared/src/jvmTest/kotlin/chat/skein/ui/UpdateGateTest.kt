package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.data.UpdateState
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The one rule about the version gate that is not in [chat.skein.data.AppUpdateTest]: what
 * happens to an answer already given when the next read fails.
 *
 * [chat.skein.data.AppUpdate.decide] is stateless — hand it a null policy and it says
 * `Unknown`, which is correct in isolation and wrong as a whole program.
 */
class UpdateGateTest {

    private val booted = mutableListOf<AppContainer>()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        booted.forEach { it.appScope.cancel() }
        Dispatchers.resetMain()
    }

    private fun container(platform: TestPlatform) = AppContainer(platform).also { booted += it }

    private fun MockRequestHandleScope.json(body: String) = respond(
        body,
        HttpStatusCode.OK,
        headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
    )

    @Test
    fun `a floor above this build blocks it`() = runTest {
        val platform = TestPlatform(appBuild = 4)
        platform.handler = { json("""{"protocol_version":1,"update":{"android":{"min_build":9,"download_url":"https://x/y.apk"}}}""") }
        val container = container(platform)

        container.refreshUpdateState()

        assertEquals(UpdateState.Blocked("https://x/y.apk"), container.updateState.value)
    }

    /** The case this file exists for. Once blocked, a failed read must not un-block. */
    @Test
    fun `a failed read leaves an established block standing`() = runTest {
        val platform = TestPlatform(appBuild = 4)
        platform.handler = { json("""{"protocol_version":1,"update":{"android":{"min_build":9}}}""") }
        val container = container(platform)
        container.refreshUpdateState()
        assertEquals(UpdateState.Blocked(null), container.updateState.value, "precondition")

        platform.handler = { respondError(HttpStatusCode.ServiceUnavailable) }
        container.refreshUpdateState()

        assertEquals(
            UpdateState.Blocked(null),
            container.updateState.value,
            "an unreachable server is not evidence that the floor moved, so the gate stands",
        )
    }

    /**
     * And an unreadable server never CREATES a block, which is the other half of failing open.
     */
    @Test
    fun `a server that cannot be read never blocks anybody`() = runTest {
        val platform = TestPlatform(appBuild = 4)
        platform.handler = { respondError(HttpStatusCode.ServiceUnavailable) }
        val container = container(platform)

        container.refreshUpdateState()

        assertEquals(UpdateState.Unknown, container.updateState.value)
    }

    /**
     * An install that cannot name its own build is never gated, even by a server that answers
     * perfectly. [chat.skein.platform.UNKNOWN_BUILD_NUMBER] is zero, which is below every
     * floor.
     */
    @Test
    fun `an install with no build number of its own is never gated`() = runTest {
        val platform = TestPlatform()
        platform.handler = { json("""{"protocol_version":1,"update":{"android":{"min_build":9}}}""") }
        val container = container(platform)

        container.refreshUpdateState()

        assertEquals(UpdateState.Unknown, container.updateState.value)
    }

    @Test
    fun `a build the server is happy with is told so, and it is not the same as silence`() = runTest {
        val platform = TestPlatform(appBuild = 12)
        platform.handler = { json("""{"protocol_version":1,"update":{"android":{"min_build":9,"latest_build":12}}}""") }
        val container = container(platform)

        container.refreshUpdateState()

        assertEquals(UpdateState.UpToDate, container.updateState.value)
    }
}
