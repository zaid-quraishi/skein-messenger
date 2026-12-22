package chat.skein.data

import chat.skein.AppContainer
import chat.skein.net.OpType
import chat.skein.net.WireMessage
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class EditQueuedTwiceTest {

    private suspend fun signedIn(): AppContainer =
        AppContainer(TestPlatform()).also { it.session.save(token = "t", userId = ME, deviceId = "d1") }

    /** A message of mine the server has acknowledged, so an edit is a `msg.edit` op. */
    private suspend fun AppContainer.acked(): String {
        val localId = messages.send(CID, "an aubergine risotto")
        messages.applyServerMessages(
            CID,
            listOf(
                WireMessage(
                    id = "srv-1",
                    clientId = localId,
                    senderId = ME,
                    seq = 1,
                    rev = 1,
                    type = "text",
                    body = "an aubergine risotto",
                    createdAt = AT,
                ),
            ),
        )
        return localId
    }

    private fun AppContainer.editRows(localId: String) = db.outboxQueries.byClientIdAndOp(localId, OpType.MSG_EDIT).executeAsList()

    @Test
    fun `a second edit while the first is still queued replaces it`() = runTest {
        val c = signedIn()
        val localId = c.acked()
        c.messages.edit(localId, "a courgette risotto")
        c.messages.edit(localId, "a pumpkin risotto")
        val rows = c.editRows(localId)
        assertEquals(1, rows.size, "one edit row for the message")
        assertEquals("""{"body":"a pumpkin risotto"}""", rows.single().payload, "the latest edit wins")
    }

    @Test
    fun `an edit after a refused one queues again`() = runTest {
        val c = signedIn()
        val localId = c.acked()
        c.messages.edit(localId, "a courgette risotto")
        c.editRows(localId).forEach { c.db.outboxQueries.markFailed("not_found", it.id) }
        c.messages.edit(localId, "a pumpkin risotto")
        val row = c.editRows(localId).single()
        assertEquals("queued", row.state, "the new edit is queued, not left failed")
        assertEquals("""{"body":"a pumpkin risotto"}""", row.payload)
    }

    private companion object {
        const val ME = "me"
        const val CID = "conv1"
        const val AT = "2026-08-09T10:00:00.000Z"
    }
}
