package chat.skein.data

import chat.skein.AppContainer
import chat.skein.net.SocketEvent
import chat.skein.net.WireConversation
import chat.skein.net.WireParticipant
import chat.skein.net.WireUser
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Group 12's store half: the roster snapshot, the tick aggregate, the system-message log and
 * the delta's ordering. Headless on the JVM against an in-memory SQLite, through a real
 * [AppContainer] so the transaction runner and the generated queries are the real ones — the
 * arithmetic these tests pin is only worth pinning if the SQL is real.
 */
class GroupStoreTest {

    private fun container(): AppContainer = AppContainer(TestPlatform())

    private fun group(
        id: String = "g1",
        memberCount: Long? = null,
        minReadSeq: Long? = null,
        minDeliveredSeq: Long? = null,
        participants: List<WireParticipant> = emptyList(),
    ) = WireConversation(
        id = id,
        type = "group",
        title = "Sunday football",
        lastSeq = 10,
        lastRev = 10,
        memberCount = memberCount,
        minReadSeq = minReadSeq,
        minDeliveredSeq = minDeliveredSeq,
        participants = participants,
    )

    private suspend fun AppContainer.row(id: String) = write.write { db.conversationQueries.byId(id).executeAsOneOrNull() }

    private suspend fun AppContainer.roster(id: String) = write.write { db.participantQueries.byConversation(id).executeAsList() }

    /**
     * The server never puts an id in both lists, which is exactly why the order should be the
     * safe one now rather than after a future change makes it observable. Present is
     * recoverable — the next delta corrects a stale row. Deleted is not: it takes the
     * conversation's local messages with it.
     */
    @Test
    fun `an id in both removed and conversations survives as present`() = runTest {
        val c = container()
        c.conversations.applyDelta("me", emptyList(), listOf(group()), removed = listOf("g1"), nextSince = null)

        val row = assertNotNull(c.row("g1"), "the delete must be applied first, so the upsert is the surviving state")
        assertEquals("group", row.type)
    }

    /** The ordinary case is unaffected: a removal with no matching upsert still deletes. */
    @Test
    fun `a removal with no matching upsert still deletes the conversation and its messages`() = runTest {
        val c = container()
        c.conversations.applyDelta("me", emptyList(), listOf(group()), emptyList(), null)
        c.write.write { c.db.messageQueries.insertPending("m1", "g1", "me", null, "hi", 1) }

        c.conversations.applyDelta("me", emptyList(), emptyList(), removed = listOf("g1"), nextSince = null)

        assertNull(c.row("g1"))
        assertNull(c.write.write { c.db.messageQueries.byLocalId("m1").executeAsOneOrNull() })
    }

    @Test
    fun `a reordered ticks frame never lowers the aggregate`() = runTest {
        val c = container()
        c.conversations.applyDelta("me", emptyList(), listOf(group()), emptyList(), null)

        c.applier.apply(SocketEvent.TicksUpdate("g1", readSeq = 412, deliveredSeq = 447))
        c.applier.apply(SocketEvent.TicksUpdate("g1", readSeq = 300, deliveredSeq = 310))

        val row = assertNotNull(c.row("g1"))
        assertEquals(412L, row.min_read_seq, "an out-of-order hint must not regress the tick")
        assertEquals(447L, row.min_delivered_seq)
    }

    @Test
    fun `a ticks frame advances the aggregate`() = runTest {
        val c = container()
        c.conversations.applyDelta("me", emptyList(), listOf(group()), emptyList(), null)

        c.applier.apply(SocketEvent.TicksUpdate("g1", readSeq = 412, deliveredSeq = 447))

        val row = assertNotNull(c.row("g1"))
        assertEquals(412L, row.min_read_seq)
        assertEquals(447L, row.min_delivered_seq)
    }

    /**
     * The half that MAX would break. A new member joins at watermark 0, so the server's MIN
     * over current participants drops to 0 — and the client must show it, or it claims READ
     * for messages the new member has never seen.
     */
    @Test
    fun `the delta lowers the aggregate verbatim`() = runTest {
        val c = container()
        c.conversations.applyDelta("me", emptyList(), listOf(group(minReadSeq = 412, minDeliveredSeq = 447)), emptyList(), null)

        c.conversations.applyDelta("me", emptyList(), listOf(group(minReadSeq = 0, minDeliveredSeq = 5)), emptyList(), null)

        val row = assertNotNull(c.row("g1"))
        assertEquals(0L, row.min_read_seq, "a new member at watermark 0 lowers the MIN honestly")
        assertEquals(5L, row.min_delivered_seq)
    }

    /**
     * Null is not zero. An older server that does not send the aggregate must not be able to
     * wipe a correct local value — which is why the three wire fields are `Long?` rather than
     * `Long = 0`, since 0 is itself a legitimate aggregate.
     */
    @Test
    fun `a payload omitting the aggregate keeps what is already stored`() = runTest {
        val c = container()
        c.conversations.applyDelta(
            "me",
            emptyList(),
            listOf(group(memberCount = 4, minReadSeq = 412, minDeliveredSeq = 447)),
            emptyList(),
            null,
        )

        c.conversations.applyDelta("me", emptyList(), listOf(group()), emptyList(), null)

        val row = assertNotNull(c.row("g1"))
        assertEquals(4L, row.member_count)
        assertEquals(412L, row.min_read_seq)
        assertEquals(447L, row.min_delivered_seq)
    }

    @Test
    fun `applyRoster replaces the participant set rather than merging`() = runTest {
        val c = container()
        c.conversations.applyRoster(
            "g1",
            listOf(participant("7", "admin"), participant("42"), participant("55")),
            listOf(WireUser("7", "ravi", "Ravi"), WireUser("42", "asha", "Asha"), WireUser("55", "priya", "Priya")),
        )
        assertEquals(setOf("7", "42", "55"), c.roster("g1").map { it.user_id }.toSet())

        c.conversations.applyRoster("g1", listOf(participant("7", "admin"), participant("42")), emptyList())

        assertEquals(setOf("7", "42"), c.roster("g1").map { it.user_id }.toSet(), "55 left; the snapshot is the truth")
        assertEquals(2L, assertNotNull(c.row("g1")).member_count, "the header's count cannot disagree with the rows")
    }

    /**
     * The roster endpoint carries no watermarks, no `pinned` and no `muted_until`. A
     * delete-all-then-insert would have unpinned and unmuted the group and zeroed the
     * requester's own watermarks the instant it was first seen — restored only by the *next*
     * metadata delta, which this pass has already run.
     */
    @Test
    fun `applyRoster preserves the local-only columns the snapshot does not carry`() = runTest {
        val c = container()
        c.conversations.applyDelta(
            "me",
            emptyList(),
            listOf(
                // `pinned` rides TOP-LEVEL on the conversation — the wire's real shape: the
                // embedded participant row carries watermarks and role only.
                group(
                    participants = listOf(
                        WireParticipant(userId = "me", role = "admin", lastReadSeq = 120, lastDeliveredSeq = 130),
                    ),
                ).copy(pinned = true),
            ),
            emptyList(),
            null,
        )
        c.conversations.setMutedLocal("g1", "me", 9_999L)

        c.conversations.applyRoster("g1", listOf(participant("me", "admin"), participant("42")), emptyList())

        val mine = assertNotNull(c.roster("g1").firstOrNull { it.user_id == "me" })
        assertEquals(120L, mine.last_read_seq, "the roster carries no watermarks; it must not zero them")
        assertEquals(130L, mine.last_delivered_seq)
        assertEquals(1L, mine.pinned, "a pinned group must not unpin itself on first sight")
        assertEquals(9_999L, mine.muted_until, "nor start notifying again")
    }

    /** Users and participants commit together — the roster and the names it renders. */
    @Test
    fun `applyRoster commits the profiles with the roster`() = runTest {
        val c = container()
        c.conversations.applyRoster("g1", listOf(participant("7", "admin")), listOf(WireUser("7", "ravi", "Ravi")))

        assertEquals("Ravi", c.write.write { c.db.userQueries.byId("7").executeAsOneOrNull() }?.display_name)
    }

    /**
     * An empty roster means a malformed response, never an empty group: the requester is
     * always a current participant of any conversation this endpoint answers for.
     */
    @Test
    fun `an empty roster is not applied`() = runTest {
        val c = container()
        c.conversations.applyRoster("g1", listOf(participant("7", "admin")), emptyList())

        c.conversations.applyRoster("g1", emptyList(), emptyList())

        assertEquals(1, c.roster("g1").size)
    }

    @Test
    fun `a group with no local row is reported as needing its roster`() = runTest {
        val c = container()
        assertEquals(listOf("g1"), c.conversations.applyDelta("me", emptyList(), listOf(group(memberCount = 3)), emptyList(), null))
    }

    /**
     * A `msg.new` stub is typed `dm` and has `member_count` 0 — the same "this device has
     * never held the roster" condition, reached by the other path.
     */
    @Test
    fun `a stub created by msg new is reported as needing its roster`() = runTest {
        val c = container()
        c.write.write { c.db.conversationQueries.insertStubIfAbsent("g1", "dm") }

        assertEquals(listOf("g1"), c.conversations.applyDelta("me", emptyList(), listOf(group(memberCount = 3)), emptyList(), null))
    }

    @Test
    fun `a group whose roster is already held is not re-fetched`() = runTest {
        val c = container()
        c.conversations.applyDelta("me", emptyList(), listOf(group(memberCount = 3)), emptyList(), null)
        c.conversations.applyRoster("g1", listOf(participant("7", "admin"), participant("42"), participant("55")), emptyList())

        assertTrue(c.conversations.applyDelta("me", emptyList(), listOf(group(memberCount = 3)), emptyList(), null).isEmpty())
    }

    /** DMs carry their whole participant list on the delta and have no roster endpoint. */
    @Test
    fun `a dm is never reported as needing a roster`() = runTest {
        val c = container()
        val dm = WireConversation(id = "d1", type = "dm")

        assertTrue(c.conversations.applyDelta("me", emptyList(), listOf(dm), emptyList(), null).isEmpty())
    }

    private fun participant(userId: String, role: String = "member") =
        WireParticipant(userId = userId, role = role, joinedAt = "2024-01-01T00:00:00Z")
}
