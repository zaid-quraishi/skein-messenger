package chat.skein.data

import chat.skein.AppContainer
import chat.skein.net.WireConversation
import chat.skein.net.WireParticipant
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * The requester's own pin and mute across the conversation delta.
 *
 * The regression this fences produced no error anywhere: the serialiser has always emitted
 * `pinned`/`muted_until` as TOP-LEVEL conversation fields, the client modelled them inside
 * `participants[]` (where they were never sent), and the embedded model's defaults meant every
 * delta redelivery silently unpinned and unmuted — the wire said `pinned: true` and the device
 * wrote `0`. Nothing read what was sent; what was read was never sent.
 */
class ApplyDeltaSettingsTest {

    private fun conversation(pinned: Boolean = false, mutedUntil: String? = null) = WireConversation(
        id = CID,
        type = "dm",
        lastSeq = 1,
        lastRev = 1,
        lastMessageAt = "2026-08-09T10:00:00.000Z",
        pinned = pinned,
        mutedUntil = mutedUntil,
        participants = listOf(
            WireParticipant(userId = ME, lastReadSeq = 1),
            WireParticipant(userId = PEER),
        ),
    )

    private fun container() = AppContainer(TestPlatform())

    private fun AppContainer.mine() = db.participantQueries.mine(CID, ME).executeAsOneOrNull()

    private fun AppContainer.peers() = db.participantQueries.mine(CID, PEER).executeAsOneOrNull()

    @Test
    fun `a top-level pin lands on the self row and only the self row`() = runTest {
        val c = container()
        c.conversations.applyDelta(
            ME,
            emptyList(),
            listOf(conversation(pinned = true, mutedUntil = "2100-01-01T00:00:00.000Z")),
            emptyList(),
            null,
        )

        assertEquals(1L, assertNotNull(c.mine()).pinned, "the wire said pinned: true; the self row must hold it")
        assertNotNull(assertNotNull(c.mine()).muted_until, "the wire's mute must land beside it")
        assertEquals(
            0L,
            assertNotNull(c.peers()).pinned,
            "a DM peer's pin is their own private state and is not on this wire; their row must stay untouched",
        )
    }

    /**
     * THE regression: a redelivered conversation must not wipe a pin it says nothing about
     * wrongly.
     */
    @Test
    fun `a delta redelivery preserves the pin the wire still asserts`() = runTest {
        val c = container()
        c.conversations.applyDelta(ME, emptyList(), listOf(conversation(pinned = true)), emptyList(), null)
        // The same conversation again — a new message bumped it into the next delta page.
        c.conversations.applyDelta(ME, emptyList(), listOf(conversation(pinned = true)), emptyList(), null)

        assertEquals(1L, assertNotNull(c.mine()).pinned, "redelivery unpinned the conversation — the embedded-default wipe is back")
    }

    /** The delta is authoritative in both directions: an unpin made elsewhere arrives too. */
    @Test
    fun `a top-level unpin clears the local pin`() = runTest {
        val c = container()
        c.conversations.applyDelta(ME, emptyList(), listOf(conversation(pinned = true)), emptyList(), null)
        c.conversations.applyDelta(ME, emptyList(), listOf(conversation(pinned = false)), emptyList(), null)

        assertEquals(0L, assertNotNull(c.mine()).pinned, "the other device unpinned; this one must follow the delta")
    }

    private companion object {
        const val ME = "me"
        const val PEER = "peer"
        const val CID = "conv1"
    }
}
