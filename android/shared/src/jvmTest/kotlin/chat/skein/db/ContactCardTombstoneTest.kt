package chat.skein.db

import chat.skein.AppContainer
import chat.skein.net.WireContact
import chat.skein.net.WireMessage
import chat.skein.platform.TestPlatform
import chat.skein.ui.toBubble
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertTrue

class ContactCardTombstoneTest {

    private fun container(): AppContainer = AppContainer(TestPlatform())

    @Test
    fun `a contact card for a never-before-seen deleted subject renders as deleted`() = runTest {
        val c = container()
        val wire = WireMessage(
            id = "srv-1",
            senderId = "peer",
            seq = 1,
            rev = 1,
            type = "contact",
            body = null,
            createdAt = "2026-08-12T10:00:00.000Z",
            contact = WireContact(userId = "C", username = "asha", displayName = "Asha", deleted = true),
        )
        c.messages.applyServerMessages("conv1", listOf(wire))

        val row = c.db.messageQueries.messagePage("conv1", Long.MAX_VALUE, 50).executeAsList().single()
        val bubble = row.toBubble(peer = null, me = "me")

        assertTrue(
            bubble.contact?.deleted == true,
            "a contact card whose subject arrives deleted, with no local user row for it, must render as deleted",
        )
    }
}
