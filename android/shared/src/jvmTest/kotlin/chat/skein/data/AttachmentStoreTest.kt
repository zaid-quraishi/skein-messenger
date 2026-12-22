package chat.skein.data

import chat.skein.AppContainer
import chat.skein.net.SocketEvent
import chat.skein.net.WireAttachment
import chat.skein.net.WireMessage
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AttachmentStoreTest {

    private fun container(): AppContainer = AppContainer(TestPlatform())

    private fun wire(
        id: String = "att-1",
        kind: String = AttachmentKind.IMAGE,
        mime: String = "image/webp",
        size: Long = 1_000,
        width: Long? = 800,
        height: Long? = 600,
        durationMs: Long? = null,
        blurhash: String? = "LKO2?U%2Tw=w",
        filename: String? = null,
        evicted: Boolean = false,
    ) = WireAttachment(id, kind, mime, size, width, height, durationMs, blurhash, filename, evicted)

    private fun message(
        id: String = "srv-1",
        clientId: String? = null,
        attachment: WireAttachment? = wire(),
        type: String = MessageType.MEDIA,
        rev: Long = 1,
        seq: Long = 1,
    ) = WireMessage(
        id = id,
        clientId = clientId,
        senderId = "peer",
        seq = seq,
        rev = rev,
        type = type,
        body = null,
        createdAt = "2026-08-09T10:00:00.000Z",
        attachment = attachment,
    )

    /**
     * A reordered frame must never make a displayed state regress — the same rule `setRead`
     * and `setDelivered` obey. Un-evicting a photo whose original the server has already
     * unlinked renders a tap that can only answer `410` again, and the user reads that as the
     * app losing the photograph twice.
     */
    @Test
    fun `evicted never regresses under a reordered upsert`() = runTest {
        val c = container()

        c.messages.applyServerMessages("conv1", listOf(message(attachment = wire(evicted = true))))
        assertEquals(1L, c.db.attachmentQueries.byServerId("att-1").executeAsOne().evicted)

        // A stale frame, minted before the eviction, is redelivered.
        c.messages.applyServerMessages("conv1", listOf(message(attachment = wire(evicted = false), rev = 2)))

        assertEquals(1L, c.db.attachmentQueries.byServerId("att-1").executeAsOne().evicted, "MAX(evicted, incoming), always")
    }

    /** The first sighting still sets it, so monotonicity is not "never changes". */
    @Test
    fun `an eviction arriving after a live row is applied`() = runTest {
        val c = container()
        c.messages.applyServerMessages("conv1", listOf(message()))
        assertEquals(0L, c.db.attachmentQueries.byServerId("att-1").executeAsOne().evicted)

        c.messages.applyServerMessages("conv1", listOf(message(attachment = wire(evicted = true), rev = 2)))
        assertEquals(1L, c.db.attachmentQueries.byServerId("att-1").executeAsOne().evicted)
    }

    /**
     * The server re-encodes the original — orient, bound to 2048, re-encode at quality 82 —
     * and derives the kind from the bytes rather than the declaration. Its numbers are what
     * every recipient sees, so a sender rendering from its own pre-upload guesses is a sender
     * whose bubble reflows the moment the row comes back through sync.
     */
    @Test
    fun `applyUploadResult overwrites the client's own size, dimensions and mime`() = runTest {
        val c = container()
        c.write.write {
            c.db.attachmentQueries.insertLocal(
                localId = "cid-1", kind = "image", mime = "image/jpeg", size = 4_000_000,
                width = 4032, height = 3024, durationMs = null, blurhash = "client-guess",
                localPath = "/outbox/cid-1", thumbPath = "/outbox/cid-1.t", animated = 0, borderless = 0,
            )
        }

        c.write.write {
            c.db.attachmentQueries.applyUploadResult(
                serverId = "att-9", kind = "image", mime = "image/webp", size = 210_000,
                width = 2048, height = 1536, durationMs = null, blurhash = "LKO2?U%2Tw=w",
                filename = null, evicted = 0, animated = 0, borderless = 0, localId = "cid-1",
            )
        }

        val row = c.db.attachmentQueries.byLocalId("cid-1").executeAsOne()
        assertEquals("att-9", row.server_id)
        assertEquals(210_000L, row.size)
        assertEquals(2048L, row.width)
        assertEquals("image/webp", row.mime)
        assertEquals("LKO2?U%2Tw=w", row.blurhash)
        assertEquals("/outbox/cid-1", row.local_path, "the staged file is ours and the server has no opinion on it")
    }

    /** A redelivery must not make this device re-download bytes it is already holding. */
    @Test
    fun `an inbound upsert does not clear a local path this device already holds`() = runTest {
        val c = container()
        c.messages.applyServerMessages("conv1", listOf(message()))
        c.write.write { c.db.attachmentQueries.setLocalPath("/cache/att-1", "srv-1") }

        c.messages.applyServerMessages("conv1", listOf(message(rev = 2)))

        assertEquals("/cache/att-1", c.db.attachmentQueries.byLocalId("srv-1").executeAsOne().local_path)
    }

    /** `/sync`. The batch's single transaction carries the attachment with its message. */
    @Test
    fun `a sync batch lands the attachment beside its message`() = runTest {
        val c = container()
        c.messages.applyServerMessages("conv1", listOf(message()))

        assertNotNull(c.db.messageQueries.byLocalId("srv-1").executeAsOneOrNull())
        val row = assertNotNull(c.db.attachmentQueries.byLocalId("srv-1").executeAsOneOrNull())
        assertEquals("att-1", row.server_id)
        assertEquals("image/webp", row.mime)
    }

    /** The socket. Same merge rule, same transaction, no second code path. */
    @Test
    fun `a msg_new frame lands the attachment beside its message`() = runTest {
        val c = container()
        c.session.save("t", "me", "d1")
        // The conversation is already known and the frame is contiguous, so neither the
        // first-sight metadata fetch nor the gap repair fires — this test is about the
        // applier's write path, not about what it triggers afterwards.
        c.write.write { c.db.conversationQueries.insertStubIfAbsent("conv1", "dm") }

        c.applier.apply(SocketEvent.MsgNew("conv1", message(id = "srv-2", seq = 1)))

        val row = assertNotNull(c.db.attachmentQueries.byLocalId("srv-2").executeAsOneOrNull())
        assertEquals("att-1", row.server_id)
    }

    /**
     * A text row carries no attachment key at all — never `"attachment": null` — so nothing is
     * written for one, and the store has no empty sibling rows to skip when rendering.
     */
    @Test
    fun `a text row writes no attachment row`() = runTest {
        val c = container()
        c.messages.applyServerMessages("conv1", listOf(message(id = "srv-3", type = MessageType.TEXT, attachment = null)))

        assertNotNull(c.db.messageQueries.byLocalId("srv-3").executeAsOneOrNull())
        assertNull(c.db.attachmentQueries.byLocalId("srv-3").executeAsOneOrNull())
    }

    /**
     * The atomicity claim, tested by breaking it: a batch whose second message is invalid
     * rolls the whole transaction back, so neither the first message NOR its attachment is
     * visible. A media bubble with nothing to render is the state this rules out.
     */
    @Test
    fun `a message and its attachment commit together or not at all`() = runTest {
        val c = container()
        // Two rows claiming one (conversation_id, seq) — the partial unique index refuses the
        // second, and the batch is one transaction.
        val doomed = listOf(message(id = "srv-4", seq = 7), message(id = "srv-5", seq = 7))

        val failed = runCatching { c.messages.applyServerMessages("conv1", doomed) }.isFailure

        assertTrue(failed, "the second row must violate message_conv_seq")
        assertNull(c.db.messageQueries.byLocalId("srv-4").executeAsOneOrNull(), "the first message rolled back")
        assertNull(c.db.attachmentQueries.byLocalId("srv-4").executeAsOneOrNull(), "and so did its attachment")
    }

    /**
     * Held beats evicted, deliberately: a device holding the original renders it whether or
     * not the server has since reclaimed its own copy.
     */
    @Test
    fun `download state is derived from local_path and evicted, in that order`() = runTest {
        val c = container()
        c.messages.applyServerMessages("conv1", listOf(message()))

        assertEquals(AttachmentState.FETCHABLE, c.db.attachmentQueries.byLocalId("srv-1").executeAsOne().state())

        c.write.write { c.db.attachmentQueries.setEvicted("srv-1") }
        assertEquals(AttachmentState.EVICTED, c.db.attachmentQueries.byLocalId("srv-1").executeAsOne().state())

        c.write.write { c.db.attachmentQueries.setLocalPath("/cache/att-1", "srv-1") }
        assertEquals(AttachmentState.HELD, c.db.attachmentQueries.byLocalId("srv-1").executeAsOne().state())
    }
}
