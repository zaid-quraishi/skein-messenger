package chat.skein.data

import chat.skein.AppContainer
import chat.skein.net.WireAttachment
import chat.skein.net.WireMessage
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SendDerivedTest {

    private val booted = mutableListOf<AppContainer>()

    @AfterTest
    fun close() = booted.forEach { it.appScope.cancel() }

    @Test
    fun `a captioned GIF is sent with no body and the reply parent, and no forwarded marker`() = runTest {
        val platform = TestPlatform()
        platform.handler = { respondError(HttpStatusCode.ServiceUnavailable) }
        val c = AppContainer(platform).also { booted += it }
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.messages.applyServerMessages(
            "src",
            listOf(
                WireMessage(
                    id = "srv-gif",
                    senderId = "peer",
                    seq = 1,
                    rev = 1,
                    type = "media",
                    body = "lol this one",
                    createdAt = "2026-09-23T10:00:00.000Z",
                    attachment = WireAttachment(
                        id = "att-gif",
                        kind = "image",
                        mime = "image/gif",
                        size = 100,
                        width = 200,
                        height = 100,
                        animated = true,
                    ),
                ),
            ),
        )

        val sent = requireNotNull(c.messages.sendDerived("dest", "srv-gif", parent = "srv-parent"))

        val row = c.db.messageQueries.byLocalId(sent).executeAsOne()
        assertNull(row.body, "the source's caption is not copied")
        assertEquals("srv-parent", row.parent_message_id)
        assertEquals("media", row.type)
        val derive = c.db.outboxQueries.byClientIdAndOp(sent, "att.derive").executeAsOne().payload
        assertTrue("att-gif" in derive, derive)
        val send = c.db.outboxQueries.byClientIdAndOp(sent, "msg.send").executeAsOne().payload
        assertFalse("\"body\"" in send, send)
        assertTrue("\"parent_message_id\":\"srv-parent\"" in send, send)
        assertFalse("forward" in send, send)
        assertEquals(1L, c.db.attachmentQueries.byLocalId(sent).executeAsOne().animated, "it still plays")
    }
}
