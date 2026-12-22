package chat.skein.ui

import chat.skein.data.PanelRecents
import chat.skein.net.WireAttachment
import chat.skein.net.WireMessage
import chat.skein.net.WireSticker
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class PanelRecentsLockTest {

    private val harness = ChatScreenHarness()

    @AfterTest
    fun close() = harness.booted.forEach { it.appScope.cancel() }

    private fun gif(seq: Long, size: Long = 100, animated: Boolean = true, borderless: Boolean = false, sender: String? = "peer") = wire(
        seq,
        body = null,
        type = "media",
        sender = sender,
        attachment = WireAttachment(
            id = "att-$seq",
            kind = "image",
            mime = "image/gif",
            size = size,
            width = 200,
            height = 100,
            animated = animated,
            borderless = borderless,
        ),
    )

    @Test
    fun `locked chats, requests and the decoy keep their GIFs and stickers out of the panel`() = runTest {
        val c = harness.container(listOf(gif(1), sticker(2)))
        c.messages.applyServerMessages("locked", listOf(gif(3).copy(id = "srv-l3"), sticker(4).copy(id = "srv-l4")))
        c.messages.applyServerMessages("request", listOf(gif(5).copy(id = "srv-r5")))
        c.write.write {
            c.db.conversationQueries.upsertConversation(
                id = "request", type = "dm", title = null, avatarUrl = null, lastSeq = 5, lastRev = 5,
                lastMessageAt = 1_000, preview = null, senderId = "stranger", memberCount = 2, minReadSeq = 0,
                minDeliveredSeq = 0, folderId = null, archivedAt = null, disappearSeconds = null, membersCanSend = 1,
                membersCanEditInfo = 0, request = 1, pending = 0,
            )
        }
        val locked = MutableStateFlow(setOf("locked"))
        val decoy = MutableStateFlow(false)
        val recents = PanelRecents(c.db, locked, decoy) { HARNESS_ME }

        assertEquals(listOf("srv-1"), recents.gifs().first().map { it.local_id })
        assertEquals(listOf("s2"), recents.stickers().first().map { it.sticker_id })

        decoy.value = true
        assertEquals(emptyList(), recents.gifs().first())
        assertEquals(emptyList(), recents.stickers().first())
    }

    private fun sticker(seq: Long): WireMessage = wire(seq, body = null, sender = HARNESS_ME, type = "sticker")
        .copy(sticker = WireSticker(id = "s$seq", width = 512, height = 512, emoji = "😀"))
}
