package chat.skein.data

import chat.skein.AppContainer
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class SendTrimTest {

    private val booted = mutableListOf<AppContainer>()

    @AfterTest
    fun close() = booted.forEach { it.appScope.cancel() }

    private suspend fun container(): AppContainer {
        val platform = TestPlatform()
        platform.handler = { respondError(HttpStatusCode.ServiceUnavailable) }
        return AppContainer(platform).also {
            booted += it
            it.session.save(token = "t", userId = "me", deviceId = "d1")
        }
    }

    private fun AppContainer.body(localId: String): String? = db.messageQueries.byLocalId(localId).executeAsOne().body

    @Test
    fun `a trailing newline and a leading space are trimmed, interior lines kept`() = runTest {
        val c = container()
        assertEquals("hi", c.body(c.messages.send("c1", "hi\n")))
        assertEquals("hi", c.body(c.messages.send("c1", " hi")))
        assertEquals("first\n\nsecond", c.body(c.messages.send("c1", "\n first\n\nsecond \n")))
    }
}
