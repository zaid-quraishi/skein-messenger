package chat.skein.sync

import chat.skein.AppContainer
import chat.skein.net.FrameType
import chat.skein.net.SkeinJson
import chat.skein.net.SocketEvent
import chat.skein.net.WireReaction
import chat.skein.net.decodeFrame
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The `reaction.update` apply path, driven end to end through a real [AppContainer] against
 * in-memory SQLite so the generated queries, the transaction runner and the real frame decoder
 * are all the real ones.
 *
 * The guard under test is the message's `rev` — there is no per-reaction revision — and it is
 * `>=`, not `>`: `rev` is unique per conversation and every react allocates a fresh one, so an
 * equal `rev` is provably the identical state, and re-applying it would be a delete plus N
 * inserts that changes nothing and wakes every Flow watching the table.
 */
class ReactionFrameTest {

    private fun container() = AppContainer(TestPlatform())

    /** A committed server message at [rev], holding one reaction from `u1`. */
    private suspend fun AppContainer.seed(serverId: String = "srv-9", rev: Long = 20) {
        write.write {
            db.conversationQueries.insertStubIfAbsent("conv1", "dm")
            db.messageQueries.upsertFromServer(
                localId = serverId, serverId = serverId, cid = "conv1", senderId = "peer", parentId = null,
                seq = 5, rev = rev, type = "text", body = "hi", createdAt = 1_000,
                localCreatedAt = 1_000, editedAt = null, deletedAt = null,
            )
            db.reactionQueries.upsertOne(serverId, "u1", "👍")
        }
    }

    private fun AppContainer.reactions(localId: String = "srv-9") = db.reactionQueries.forMessage(localId).executeAsList()

    private fun frame(messageId: String, rev: Long, reactions: List<WireReaction>) =
        SocketEvent.ReactionUpdate("conv1", messageId, rev, reactions)

    // --- the stale-frame guard ---------------------------------------------

    @Test
    fun `a frame below the stored rev leaves the local rows untouched`() = runTest {
        val c = container()
        c.seed(rev = 20)

        c.applier.apply(frame("srv-9", rev = 19, reactions = listOf(WireReaction("u2", "😂"))))

        val rows = c.reactions()
        assertEquals(1, rows.size, "a reordered frame must not make a displayed reaction regress")
        assertEquals("u1", rows.single().user_id)
        assertEquals("👍", rows.single().emoji)
        assertEquals(20L, c.db.messageQueries.byLocalId("srv-9").executeAsOne().rev, "and the rev does not move backwards")
    }

    @Test
    fun `a frame at the stored rev is a no-op`() = runTest {
        val c = container()
        c.seed(rev = 20)

        // Deliberately a DIFFERENT list at the same rev: if the guard were `>` this would be
        // applied, and the assertion below is what tells the two guards apart.
        c.applier.apply(frame("srv-9", rev = 20, reactions = listOf(WireReaction("u2", "😂"))))

        val rows = c.reactions()
        assertEquals(1, rows.size, "an equal rev is provably the identical state — `>=`, not `>`")
        assertEquals("u1", rows.single().user_id)
    }

    @Test
    fun `a frame above the stored rev replaces the list wholesale`() = runTest {
        val c = container()
        c.seed(rev = 20)

        c.applier.apply(
            frame("srv-9", rev = 21, reactions = listOf(WireReaction("u2", "😂"), WireReaction("u3", "🙏"))),
        )

        val rows = c.reactions()
        assertEquals(2, rows.size, "the frame carries the COMPLETE list, so applying it is a replace, not a merge")
        assertEquals(setOf("u2", "u3"), rows.map { it.user_id }.toSet())
        assertTrue(rows.none { it.user_id == "u1" }, "the row absent from the list is removed, not retained")
        assertEquals(21L, c.db.messageQueries.byLocalId("srv-9").executeAsOne().rev, "and the message's rev advances")
    }

    /**
     * An empty list is not a missing case — it is what a cleared reaction looks like, and the
     * replace handles it with no branch of its own.
     */
    @Test
    fun `a frame carrying an empty list clears the message's reactions`() = runTest {
        val c = container()
        c.seed(rev = 20)

        c.applier.apply(frame("srv-9", rev = 21, reactions = emptyList()))

        assertTrue(c.reactions().isEmpty())
    }

    // --- an unknown message is dropped, not stubbed -------------------------

    /**
     * A frame for a message this device has never seen means the message itself has not
     * arrived. The next delta brings both, because the row carries its own reactions;
     * inserting a stub message to hang a reaction on would be inventing history out of a
     * best-effort frame.
     */
    @Test
    fun `a frame naming a message the device does not hold inserts nothing`() = runTest {
        val c = container()
        c.seed(rev = 20)

        c.applier.apply(frame("srv-unknown", rev = 99, reactions = listOf(WireReaction("u2", "😂"))))

        assertTrue(c.reactions("srv-unknown").isEmpty(), "no reaction row is created")
        assertNull(
            c.db.messageQueries.byServerId("srv-unknown").executeAsOneOrNull(),
            "and no stub message is invented to hang it on",
        )
        assertEquals(1, c.reactions().size, "the message the device DOES hold is untouched")
    }

    // --- the three things the handler deliberately does not do --------------

    /**
     * A reaction is not a message. It moves no preview, no `sort_at` and no unread count —
     * `applyNew`, a watermark write and the notifier are all deliberately absent from the
     * handler, and this pins the two of them that leave observable state.
     */
    @Test
    fun `applying a frame moves no conversation counter`() = runTest {
        val c = container()
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.seed(rev = 20)
        val before = c.write.write { c.db.conversationQueries.byId("conv1").executeAsOne() }

        c.applier.apply(frame("srv-9", rev = 21, reactions = listOf(WireReaction("u2", "😂"))))

        val after = c.write.write { c.db.conversationQueries.byId("conv1").executeAsOne() }
        assertEquals(before.last_seq, after.last_seq)
        assertEquals(before.sort_at, after.sort_at, "no reorder of the chat list")
        assertEquals(before.last_message_preview, after.last_message_preview, "no preview change")
        assertEquals(before.local_read_seq, after.local_read_seq, "a reaction occupies no seq, so it can move no watermark")
    }

    // --- a frame that fails to decode is discarded whole --------------------

    /**
     * Through the real decoder (`decodeFrame`, the seam `SkeinSocket.dispatch` delegates to),
     * because the property under test is that the dispatcher never hands `EventApplier` a
     * partially-populated event. `d.str("reactions")` would have returned null on a JsonArray
     * and quietly produced an empty list — a clear — which is why the array is decoded through
     * the serializer and why a rejection has to be whole.
     */
    @Test
    fun `a frame that fails to decode is discarded whole and leaves prior rows intact`() = runTest {
        val c = container()
        c.seed(rev = 20)

        // An entry missing its `emoji`: the list serializer throws on it, so there is no event
        // at all — not an event carrying the one well-formed entry.
        val malformed = payload("""{"message_id":"srv-9","rev":99,"reactions":[{"user_id":"u2","emoji":"😂"},{"user_id":"u3"}]}""")
        assertNull(decodeFrame(FrameType.REACTION_UPDATE, malformed, "conv1"), "the whole frame is discarded")

        // The other discard paths on this arm, for the same reason: never half an event.
        assertNull(decodeFrame(FrameType.REACTION_UPDATE, payload("""{"rev":99,"reactions":[]}"""), "conv1"), "no message_id")
        assertNull(decodeFrame(FrameType.REACTION_UPDATE, payload("""{"message_id":"srv-9","reactions":[]}"""), "conv1"), "no rev")
        assertNull(decodeFrame(FrameType.REACTION_UPDATE, payload("""{"message_id":"srv-9","rev":99}"""), "conv1"), "no reactions")

        val rows = c.reactions()
        assertEquals(1, rows.size, "nothing was applied, so the prior list stands")
        assertEquals("u1", rows.single().user_id)
        assertEquals(20L, c.db.messageQueries.byLocalId("srv-9").executeAsOne().rev, "and the rev did not advance past a lost frame")
    }

    /**
     * The one line that decides whether any of the above ever runs in production.
     * `SkeinSocket.dispatch()` opens with `if (pusherEvent !in FrameType.KNOWN) return`, so a
     * type declared but not registered is discarded before anything looks at it — the feature
     * would pass every test in this file and work nowhere live.
     */
    @Test
    fun `reaction update is in the known frame vocabulary`() {
        assertTrue(FrameType.REACTION_UPDATE in FrameType.KNOWN)
        assertEquals("reaction.update", FrameType.REACTION_UPDATE)
    }

    /** A well-formed frame decodes to the event the applier expects, array and all. */
    @Test
    fun `a well-formed frame decodes through the real dispatcher path`() {
        val decoded = decodeFrame(
            FrameType.REACTION_UPDATE,
            payload("""{"message_id":8812,"rev":63,"reactions":[{"user_id":7,"emoji":"👍"}]}"""),
            "91",
        )
        val event = decoded as SocketEvent.ReactionUpdate
        assertEquals("91", event.conversationId)
        assertEquals("8812", event.messageId, "a bare JSON number id decodes into a String (isLenient)")
        assertEquals(63L, event.rev)
        assertEquals(listOf(WireReaction("7", "👍")), event.reactions)
    }

    /**
     * Tombstone-clears-reactions falls out of replace-with-the-wire-list on every message-row
     * path. A `msg.delete` frame is not a message row, so it carries no list to replace with —
     * which is why this is the one path with an explicit, unconditional delete.
     */
    @Test
    fun `a msg delete frame removes the rows for its message`() = runTest {
        val c = container()
        c.seed(rev = 20)
        c.write.write { c.db.reactionQueries.upsertOne("srv-9", "u2", "😂") }
        // A second, untouched message: the delete must be scoped to the one it names.
        c.write.write {
            c.db.messageQueries.upsertFromServer(
                localId = "srv-10", serverId = "srv-10", cid = "conv1", senderId = "peer", parentId = null,
                seq = 6, rev = 21, type = "text", body = "other", createdAt = 1_000,
                localCreatedAt = 1_000, editedAt = null, deletedAt = null,
            )
            c.db.reactionQueries.upsertOne("srv-10", "u1", "🙏")
        }

        c.applier.apply(SocketEvent.MsgDelete("conv1", "srv-9", seq = 5, rev = 30, deletedAt = null))

        assertTrue(c.reactions("srv-9").isEmpty(), "a tombstone holds no reactions in any ordering")
        assertEquals(1, c.reactions("srv-10").size, "and only the named message's rows go")
    }

    /**
     * The `deleteForMessage` hazard, stated as a test rather than only as a comment in
     * `Reaction.sq`: a pending message has `server_id IS NULL`, and SQLDelight rewrites `=` to
     * `IS` for a null argument — so a nullable expression at that call site would match every
     * unacknowledged row in the store. The one caller passes a frame's `message_id`, which is
     * non-null by its type, and this proves the pending row survives an unrelated tombstone.
     */
    @Test
    fun `deleting one message does not drop the reactions of every pending row`() = runTest {
        val c = container()
        c.seed(rev = 20)
        c.write.write {
            c.db.messageQueries.insertPending("pending-1", "conv1", "me", null, "not yet acked", 2_000)
            c.db.reactionQueries.upsertOne("pending-1", "u1", "❤️")
        }

        c.applier.apply(SocketEvent.MsgDelete("conv1", "srv-9", seq = 5, rev = 30, deletedAt = null))

        assertEquals(1, c.reactions("pending-1").size, "server_id IS NULL must never be the predicate that matches")
    }

    private fun payload(json: String): JsonObject = SkeinJson.parseToJsonElement(json).jsonObject
}
