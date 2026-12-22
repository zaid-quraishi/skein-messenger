package chat.skein.ui

import chat.skein.net.WireAttachment
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class RecentGifsTest {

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
    fun `newest first, one per GIF, and only live animated framed ones`() = runTest {
        val c = harness.container(
            listOf(
                gif(1),
                gif(2, size = 300, sender = HARNESS_ME),
                gif(3), // the same GIF as seq 1, later: it wins the pair
                gif(4, animated = false),
                gif(5, borderless = true),
                gif(6).copy(deletedAt = "2026-09-23T10:30:00.000Z", attachment = null),
            ),
        )
        // An upload still in flight has no server id to derive from.
        c.write.write {
            c.db.messageQueries.insertPendingMedia("pending-gif", HARNESS_CID, HARNESS_ME, null, "media", null, 9_999_999_999_999)
            c.db.attachmentQueries.insertLocal("pending-gif", "image", "image/gif", 999, 200, 100, null, null, null, null, 1, 0)
        }
        assertEquals(listOf("srv-3", "mine-2"), c.panelRecents.gifs().first().map { it.local_id })
    }
}
