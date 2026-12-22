package chat.skein.data

import chat.skein.AppContainer
import chat.skein.net.SkeinJson
import chat.skein.net.WireMessage
import chat.skein.net.WireReaction
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The group-7 store rules, through a real [AppContainer] against in-memory SQLite so the
 * generated queries and the transaction runner are the real ones — merge rules are only worth
 * pinning if the SQL is real. Later groups extend this file.
 */
class ReactionStoreTest {

    private fun container(): AppContainer = AppContainer(TestPlatform())

    private fun wire(
        id: String = "srv-9",
        clientId: String? = null,
        parent: String? = null,
        seq: Long = 5,
        rev: Long = 7,
        reactions: List<WireReaction>? = null,
    ) = WireMessage(
        id = id,
        clientId = clientId,
        senderId = "me",
        parentMessageId = parent,
        seq = seq,
        rev = rev,
        type = "text",
        body = "the answer",
        createdAt = "2026-08-09T10:00:00.000Z",
        reactions = reactions,
    )

    private fun AppContainer.rowsFor(localId: String = "srv-9") =
        db.reactionQueries.forMessage(localId).executeAsList().map { it.user_id to it.emoji }.toSet()

    /**
     * A reply composed on this device carries its parent from the moment the user taps Send —
     * that is what makes the quote render in the same frame — and the row it writes is the row
     * the acknowledgement lands on, because `local_id` never changes.
     */
    @Test
    fun `an acknowledgement naming no parent cannot erase a pending reply's`() = runTest {
        val c = container()
        c.write.write {
            c.db.messageQueries.upsertFromServer(
                localId = "c-1", serverId = null, cid = "conv1", senderId = "me", parentId = "srv-root",
                seq = null, rev = null, type = "text", body = "the answer", createdAt = null,
                localCreatedAt = 1_000, editedAt = null, deletedAt = null,
            )
        }

        c.messages.applyServerMessages("conv1", listOf(wire(clientId = "c-1", parent = null)))

        val row = c.db.messageQueries.byLocalId("c-1").executeAsOne()
        assertEquals(5L, row.seq, "the ack still promotes the row in place")
        assertEquals("srv-9", row.server_id)
        assertEquals("srv-root", row.parent_message_id, "the server cannot invent a parent, so it cannot unset one either")
    }

    /**
     * The other direction: a redelivery that names a *different* parent is not a correction,
     * because there is no operation on either side that moves an edge. `EditMessage` discards
     * a `parent_message_id` it is handed, and a message is never moved between conversations.
     */
    @Test
    fun `a redelivery carrying a different parent cannot rewrite an existing one`() = runTest {
        val c = container()

        c.messages.applyServerMessages("conv1", listOf(wire(parent = "srv-root")))
        val inserted = c.db.messageQueries.byLocalId("srv-9").executeAsOne()
        assertEquals("srv-root", inserted.parent_message_id, "the INSERT half does write it")

        c.messages.applyServerMessages("conv1", listOf(wire(parent = "srv-other", rev = 9)))

        val row = c.db.messageQueries.byLocalId("srv-9").executeAsOne()
        assertEquals(9L, row.rev, "the update fired")
        assertEquals("srv-root", row.parent_message_id, "and left the edge alone")
    }

    /**
     * The gate exists because a stale `msg.new` redelivered after a `reaction.update` would
     * otherwise wipe a newer list.
     */
    @Test
    fun `the reaction writes are gated on the rev the message upsert settled`() = runTest {
        val c = container()
        c.messages.applyServerMessages("conv1", listOf(wire(rev = 7)))

        // At the settled rev: applies.
        c.write.write { c.db.reactionQueries.insertIfCurrent("srv-9", "u1", "👍", 7) }
        assertEquals("👍", c.db.reactionQueries.forMessage("srv-9").executeAsOne().emoji)

        // Below it: neither statement does anything, so the newer list survives intact.
        c.write.write {
            c.db.reactionQueries.deleteAllIfCurrent("srv-9", 6)
            c.db.reactionQueries.insertIfCurrent("srv-9", "u2", "😂", 6)
        }
        assertEquals("👍", c.db.reactionQueries.forMessage("srv-9").executeAsOne().emoji, "a stale frame writes nothing")

        // A rev-less frame has no standing either: `settled <= NULL` is NULL, which is falsy.
        c.write.write { c.db.reactionQueries.insertIfCurrent("srv-9", "u3", "🙏", null) }
        assertEquals(1, c.db.reactionQueries.forMessage("srv-9").executeAsList().size)

        // Above it: the replace goes through wholesale — the list is the complete truth.
        c.write.write {
            c.db.reactionQueries.deleteAllIfCurrent("srv-9", 9)
            c.db.reactionQueries.insertIfCurrent("srv-9", "u2", "❤️", 9)
        }
        val rows = c.db.reactionQueries.forMessage("srv-9").executeAsList()
        assertEquals(1, rows.size, "the row absent from the list is removed, not retained")
        assertEquals("u2", rows.single().user_id)
    }

    /**
     * `reactionPage` executed, not merely compiled. It groups and counts in SQL, orders `c
     * DESC, emoji`, and derives `mine` from `MAX(user_id = :me)` — none of which any other
     * test reaches, and a query that parses at build time can still be wrong at run time.
     */
    @Test
    fun `reactionPage groups counts and marks mine without materialising a single row`() = runTest {
        val c = container()
        c.messages.applyServerMessages("conv1", listOf(wire(id = "srv-1", seq = 1, rev = 1)))
        c.write.write {
            c.db.reactionQueries.upsertOne("srv-1", "me", "👍")
            c.db.reactionQueries.upsertOne("srv-1", "u2", "👍")
            c.db.reactionQueries.upsertOne("srv-1", "u3", "😂")
        }

        val page = c.db.reactionQueries.reactionPage("me", "conv1", Long.MAX_VALUE, 50).executeAsList()

        assertEquals(2, page.size, "one row per DISTINCT emoji, not per reaction")
        assertEquals("👍", page[0].emoji, "ordered by count descending")
        assertEquals(2L, page[0].c)
        assertEquals(true, page[0].mine, "MAX(user_id = :me) is 1 when any row in the group is mine")
        assertEquals("😂", page[1].emoji)
        assertEquals(1L, page[1].c)
        assertEquals(false, page[1].mine)
    }

    /**
     * `threadPage` is the root plus its direct replies, ascending — and a reply-to-a-reply is
     * deliberately absent, because it has its own thread screen rather than being flattened
     * into its grandparent's.
     */
    @Test
    fun `threadPage is the root plus direct replies ascending and the count excludes tombstones`() = runTest {
        val c = container()
        c.messages.applyServerMessages(
            "conv1",
            listOf(
                wire(id = "root", seq = 1, rev = 1),
                wire(id = "r2", parent = "root", seq = 3, rev = 3),
                wire(id = "r1", parent = "root", seq = 2, rev = 2),
                // A reply to a reply: in the main flow with its own quote, NOT in root's
                // thread.
                wire(id = "deep", parent = "r2", seq = 4, rev = 4),
            ),
        )
        c.write.write { c.db.messageQueries.applyDelete(9_999, 5, "r2") }

        val thread = c.db.messageQueries.threadPage("conv1", "root").executeAsList()
        assertEquals(listOf("root", "r1", "r2"), thread.map { it.local_id }, "root first, then direct replies by seq")

        val page = c.db.messageQueries.messagePage("conv1", Long.MAX_VALUE, 50).executeAsList().associateBy { it.local_id }
        assertEquals(1L, page.getValue("root").reply_count, "the tombstoned reply is not one the user can read")

        assertEquals("root", page.getValue("r1").parent_id)
        assertEquals("the answer", page.getValue("r1").parent_body)
        assertEquals("r2", page.getValue("deep").parent_id)
        assertEquals(9_999L, page.getValue("deep").parent_deleted_at)
        assertNull(page.getValue("deep").parent_body, "the destroyed body cannot survive inside a quote")
        assertNull(page.getValue("root").parent_id, "a top-level message quotes nothing")
    }

    /** The one-per-user rule is the primary key, on both sides. */
    @Test
    fun `a re-react replaces rather than accumulating and a second user coexists`() = runTest {
        val c = container()
        c.write.write {
            c.db.reactionQueries.upsertOne("m-1", "u1", "👍")
            c.db.reactionQueries.upsertOne("m-1", "u2", "👍")
            c.db.reactionQueries.upsertOne("m-1", "u1", "😢")
        }

        val rows = c.db.reactionQueries.forMessage("m-1").executeAsList()
        assertEquals(2, rows.size)
        assertEquals("😢", rows.single { it.user_id == "u1" }.emoji)

        // Clearing one leaves the other, which is the whole of "two users hold two rows".
        c.write.write { c.db.reactionQueries.dropMine("m-1", "u1") }
        assertEquals("u2", c.db.reactionQueries.forMessage("m-1").executeAsOne().user_id)
    }

    // The path here is `applyServerMessages` → `upsertFromServerInTransaction`, which is where
    // a sync batch, a `msg.new` frame and an ack all funnel through. It is deliberately NOT
    // `ReactionFrameTest`'s path: that file drives `reaction.update`, a frame with no message
    // row and its own `>=` guard read from the row it looks up, and the two are gated by
    // different code even though they agree about the answer.

    /**
     * The wire list is the complete truth, so applying it is a replace and never a merge. A
     * row absent from an arriving list is one the server does not hold — someone cleared it
     * from another device, or it was never there — and retaining it would leave this device
     * showing a reaction nobody has, correctable by nothing, because the next list would omit
     * it too.
     */
    @Test
    fun `an arriving list replaces the local rows wholesale`() = runTest {
        val c = container()
        c.messages.applyServerMessages(
            "conv1",
            listOf(wire(rev = 7, reactions = listOf(WireReaction("u1", "👍"), WireReaction("u2", "❤️")))),
        )
        assertEquals(setOf("u1" to "👍", "u2" to "❤️"), c.rowsFor())

        c.messages.applyServerMessages("conv1", listOf(wire(rev = 8, reactions = listOf(WireReaction("u2", "😂")))))

        assertEquals(setOf("u2" to "😂"), c.rowsFor(), "u1 is absent from the list, so it is removed rather than retained")
    }

    /**
     * Absent and `[]` are the same state, and both mean "replace with nothing" — which is what
     * `reactions.orEmpty()` at the one call site says, and it is not a defensive null check.
     * It is also what clears a tombstone's reactions with no tombstone-specific branch
     * anywhere on this path.
     */
    @Test
    fun `a row carrying no reactions key clears the local rows, exactly as an empty list does`() = runTest {
        val c = container()
        c.messages.applyServerMessages("conv1", listOf(wire(rev = 7, reactions = listOf(WireReaction("u1", "👍")))))

        c.messages.applyServerMessages("conv1", listOf(wire(rev = 8, reactions = null)))
        assertEquals(emptySet(), c.rowsFor(), "an absent key is not 'leave it alone', it is 'the server holds none'")

        c.messages.applyServerMessages("conv1", listOf(wire(rev = 9, reactions = listOf(WireReaction("u1", "👍")))))
        c.messages.applyServerMessages("conv1", listOf(wire(rev = 10, reactions = emptyList())))
        assertEquals(emptySet(), c.rowsFor(), "and an explicit [] reaches exactly the same place")
    }

    /**
     * Idempotence is the merge rule's own promise — *"applying the same batch twice leaves the
     * store byte-identical to applying it once"* — and a redelivery is the ordinary case, not
     * an edge one: `/sync` re-serves from a cursor, the socket re-delivers on resubscribe, and
     * an ack can arrive for a row a batch has already carried.
     */
    @Test
    fun `applying the same list twice is indistinguishable from applying it once`() = runTest {
        val c = container()
        val batch = listOf(wire(rev = 8, reactions = listOf(WireReaction("u1", "👍"), WireReaction("u2", "👍"))))

        c.messages.applyServerMessages("conv1", batch)
        val once = c.rowsFor()
        c.messages.applyServerMessages("conv1", batch)

        assertEquals(once, c.rowsFor())
        assertEquals(setOf("u1" to "👍", "u2" to "👍"), c.rowsFor())
        assertEquals(2, c.db.reactionQueries.forMessage("srv-9").executeAsList().size, "a redelivery accumulates nothing")
        assertEquals(8L, c.db.messageQueries.byLocalId("srv-9").executeAsOne().rev)
    }

    @Test
    fun `a stale row's list is a no-op while a newer row's applies`() = runTest {
        val c = container()
        c.messages.applyServerMessages("conv1", listOf(wire(rev = 7, reactions = listOf(WireReaction("u1", "👍")))))

        c.messages.applyServerMessages("conv1", listOf(wire(rev = 5, reactions = listOf(WireReaction("u2", "😂")))))
        assertEquals(setOf("u1" to "👍"), c.rowsFor(), "a redelivered older row has no standing to overwrite anything")
        assertEquals(7L, c.db.messageQueries.byLocalId("srv-9").executeAsOne().rev, "and the rev does not move backwards")

        c.messages.applyServerMessages("conv1", listOf(wire(rev = 9, reactions = listOf(WireReaction("u2", "😂")))))
        assertEquals(setOf("u2" to "😂"), c.rowsFor(), "a newer row replaces wholesale")
        assertEquals(9L, c.db.messageQueries.byLocalId("srv-9").executeAsOne().rev)
    }

    /**
     * A message and its reactions commit together or not at all. Two transactions would admit
     * a message on screen whose chips arrive a frame later, or — the direction that actually
     * bites — chips that survive a message write that was rolled back.
     *
     * Asserted by killing the transaction between the two writes, which is the only way to
     * observe atomicity from outside: if the reaction write had a commit of its own, its rows
     * would be sitting there afterwards attached to a message that does not exist.
     */
    @Test
    fun `a message and its reactions commit in one transaction`() = runTest {
        val c = container()

        val outcome = runCatching {
            c.write.transaction {
                c.messages.upsertFromServerInTransaction(
                    wire(id = "srv-tx", rev = 3).toLocal("conv1"),
                    reactions = listOf(WireReaction("u1", "👍")),
                )
                error("killed after both writes, before the commit")
            }
        }

        assertTrue(outcome.isFailure, "the arrangement must actually abort the transaction")
        assertNull(c.db.messageQueries.byLocalId("srv-tx").executeAsOneOrNull(), "no message")
        assertEquals(emptySet(), c.rowsFor("srv-tx"), "and no orphaned chips for a message that does not exist")
    }

    /**
     * `mine` is derived from the local user id and travels on no wire. A reaction this user
     * made on another device arrives as the same `{user_id, emoji}` pair as anyone else's —
     * there is no `mine` flag on [WireReaction], and there is nothing for the server to get
     * wrong per-recipient — and it renders as theirs because `reactionPage` compares
     * `r.user_id` against `:me` at read time.
     *
     * The encode assertion is the fence on "no flag transmitted": a field added to
     * [WireReaction] later would start being sent, and this is what notices.
     */
    @Test
    fun `my own reaction from another device renders as mine, with no flag on the wire`() = runTest {
        val c = container()
        c.messages.applyServerMessages(
            "conv1",
            listOf(wire(id = "srv-1", seq = 1, rev = 1, reactions = listOf(WireReaction("me", "👍"), WireReaction("u2", "😂")))),
        )

        val page = c.db.reactionQueries.reactionPage("me", "conv1", Long.MAX_VALUE, 50).executeAsList().associateBy { it.emoji }
        assertEquals(true, page.getValue("👍").mine, "the row carries my user id, which is the whole of 'mine'")
        assertEquals(false, page.getValue("😂").mine)
        // And the same rows read as somebody ELSE's device: identical storage, different
        // `:me`.
        val theirs = c.db.reactionQueries.reactionPage("u2", "conv1", Long.MAX_VALUE, 50).executeAsList().associateBy { it.emoji }
        assertEquals(false, theirs.getValue("👍").mine, "nothing stored says whose it is — only the comparison does")
        assertEquals(true, theirs.getValue("😂").mine)

        assertEquals(
            """{"user_id":"me","emoji":"👍"}""",
            SkeinJson.encodeToString(WireReaction.serializer(), WireReaction("me", "👍")),
            "two keys, and no 'mine' among them",
        )
    }
}
