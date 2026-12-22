package chat.skein.net

import chat.skein.AppContainer
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class NullClearBodyTest {

    private val booted = mutableListOf<AppContainer>()
    private val bodies = ConcurrentLinkedQueue<String>()

    @AfterTest
    fun tearDown() = booted.forEach { it.appScope.cancel() }

    private fun api(): SkeinApi {
        val platform = TestPlatform()
        platform.handler = { request ->
            bodies += "${request.url.encodedPath} " +
                (request.body as? OutgoingContent.ByteArrayContent)?.bytes()?.decodeToString().orEmpty()
            respond("", HttpStatusCode.NoContent)
        }
        return AppContainer(platform).also { booted += it }.api
    }

    @Test
    fun `unmute sends muted_until as an explicit null`() = runTest {
        api().setMuted("91", null)
        assertEquals("/api/v1/conversations/91/muted {\"muted_until\":null}", bodies.single())
    }

    @Test
    fun `turning the timer off sends seconds as an explicit null`() = runTest {
        api().setDisappearTimer("91", null)
        assertEquals("/api/v1/conversations/91/disappear {\"seconds\":null}", bodies.single())
    }

    /**
     * The same class, the same validation: `push_token` and a group's `avatar_url` are
     * `present|nullable` too — a device with no push token, and a removed group photo.
     */
    @Test
    fun `clearing the push token and the group photo sends explicit nulls`() = runTest {
        val api = api()
        api.registerPushToken(null)
        api.setGroupAvatar("91", null)
        assertEquals(
            listOf(
                "/api/v1/devices/me/push-token {\"push_token\":null}",
                "/api/v1/conversations/91/avatar {\"avatar_url\":null}",
            ),
            bodies.toList(),
        )
    }

    @Test
    fun `a mute and a timer still send their values`() = runTest {
        val api = api()
        api.setMuted("91", "2026-09-30T15:27:40Z")
        api.setDisappearTimer("91", 86_400)
        assertEquals(
            listOf(
                "/api/v1/conversations/91/muted {\"muted_until\":\"2026-09-30T15:27:40Z\"}",
                "/api/v1/conversations/91/disappear {\"seconds\":86400}",
            ),
            bodies.toList(),
        )
    }
}
