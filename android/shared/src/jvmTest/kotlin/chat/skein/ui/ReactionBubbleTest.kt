package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.data.AttachmentKind
import chat.skein.db.MessagePage
import chat.skein.format.Markdown
import chat.skein.net.WireAttachment
import chat.skein.net.WireMessage
import chat.skein.net.WireReaction
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReactionBubbleTest {

    /**
     * Ended in [removeMain] rather than dropped — see [TestScreens] for what dropping costs.
     */
    private val screens = TestScreens()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        Dispatchers.resetMain()
    }

    // --- seeding ---------------------------------------------------------------

    private suspend fun signedIn(): AppContainer =
        AppContainer(TestPlatform()).also { it.session.save(token = "t", userId = ME, deviceId = "d1") }

    private suspend fun AppContainer.seed(
        id: String,
        seq: Long,
        body: String? = "the answer",
        parent: String? = null,
        sender: String = "peer",
        reactions: List<WireReaction>? = null,
        attachment: WireAttachment? = null,
        type: String = "text",
        deletedAt: String? = null,
    ) = messages.applyServerMessages(
        CID,
        listOf(
            WireMessage(
                id = id, senderId = sender, parentMessageId = parent, seq = seq, rev = seq,
                type = type, body = body, createdAt = "2026-08-09T10:00:00.000Z",
                deletedAt = deletedAt, attachment = attachment, reactions = reactions,
            ),
        ),
    )

    private fun AppContainer.page(): Map<String, MessagePage> =
        db.messageQueries.messagePage(CID, Long.MAX_VALUE, PAGE).executeAsList().associateBy { it.local_id }

    private fun AppContainer.bubble(id: String, isGroup: Boolean = false, name: (String) -> String? = { null }) =
        page().getValue(id).toBubble(null, me = ME, isGroup = isGroup, name = name)

    /**
     * The ViewModel's own state, once its `combine` has produced [predicate]. A collector is
     * launched because `stateIn(WhileSubscribed)` starts nothing until somebody subscribes,
     * and real dispatchers are used rather than a `TestDispatcher` for the reason
     * `CreateGroupViewModelTest` records: half this flow resumes on dispatchers a virtual
     * clock does not govern, so `advanceUntilIdle` would return while it was still in flight.
     */
    private suspend fun ConversationViewModel.awaitState(predicate: (ConversationUi) -> Boolean): ConversationUi =
        withContext(Dispatchers.Default) {
            val collector = launch { state.collect { } }
            try {
                withTimeout(AWAIT_TIMEOUT_MS) {
                    while (!predicate(state.value)) delay(POLL_MS)
                    state.value
                }
            } finally {
                collector.cancel()
            }
        }

    /**
     * One chip per distinct emoji, carrying how many people used it, outlined when this
     * device's user is one of them — and every part of that derived, never stored. There is no
     * count column, no `mine` flag and no denormalised chip string, because a stored
     * derivation is two mechanisms for one truth and needs a rule for when they disagree.
     *
     * `mine` following the local user id is what makes the same rows render correctly on two
     * devices of two different people with nothing per-recipient on the wire.
     */
    @Test
    fun `chips group by emoji with a count, and mine follows the local user id`() = runTest {
        val c = signedIn()
        c.seed(
            "m-1",
            seq = 1,
            reactions = listOf(WireReaction(ME, "👍"), WireReaction("u2", "👍"), WireReaction("u3", "😂")),
        )

        val bubble = screens.open(ConversationViewModel(c, CID)).awaitState { it.bubbles.isNotEmpty() }.bubbles.single()

        assertEquals(2, bubble.reactions.size, "one chip per DISTINCT emoji, not one per reaction")
        assertEquals(ReactionChip("👍", 2, mine = true), bubble.reactions[0], "most-reacted first")
        assertEquals(ReactionChip("😂", 1, mine = false), bubble.reactions[1])
    }

    /**
     * Chips are a second query bucketed onto the bubbles by `local_id`, not a join, so "which
     * message does this chip belong to" is a step that exists and can be wrong. A message with
     * none renders none — an empty list, not a placeholder row.
     */
    @Test
    fun `chips land on the message that carries them, and a message with none carries none`() = runTest {
        val c = signedIn()
        c.seed("m-1", seq = 1, reactions = listOf(WireReaction("u2", "👍")))
        c.seed("m-2", seq = 2)
        c.seed("m-3", seq = 3, reactions = listOf(WireReaction("u2", "🙏"), WireReaction("u3", "🙏")))

        val bubbles = screens.open(ConversationViewModel(c, CID)).awaitState { it.bubbles.size == 3 }.bubbles.associateBy { it.localId }

        assertEquals(listOf(ReactionChip("👍", 1, mine = false)), bubbles.getValue("m-1").reactions)
        assertEquals(emptyList(), bubbles.getValue("m-2").reactions, "nothing to draw, so nothing is drawn")
        assertEquals(listOf(ReactionChip("🙏", 2, mine = false)), bubbles.getValue("m-3").reactions)
    }

    /**
     * Reacting introduces no new message state. The permitted states remain pending, sent,
     * delivered, read and failed with the transitions unchanged — `sendState` and `tick` do
     * not consult `reactions`, exactly as they do not consult `attachment`. A chip is a
     * decoration on a message's own state and never a state of its own.
     */
    @Test
    fun `chips change neither the send state nor the tick`() = runTest {
        val c = signedIn()
        c.seed("m-1", seq = 1, sender = ME, reactions = listOf(WireReaction("u2", "👍")))

        val withPeer = c.page().getValue("m-1").toBubble(TickWatermarks(readSeq = 1, deliveredSeq = 1), me = ME)
        val withoutPeer = c.bubble("m-1")

        assertEquals(SendState.Sent, withPeer.sendState)
        assertEquals(Tick.Read, withPeer.tick, "the tick still comes from the watermarks and from nothing else")
        assertEquals(SendState.Sent, withoutPeer.sendState)
        assertEquals(Tick.None, withoutPeer.tick)
    }

    /**
     * Hidden, not disabled, on a pending bubble and on a tombstone — the member-list screen's
     * rule for admin actions: an affordance that cannot work should not be drawn.
     *
     * Both are refusals `MessageRepository.react` makes anyway (a message with no `server_id`
     * cannot be named on the wire; a tombstone holds no reactions), so this is the affordance
     * and that is the belt. Hiding it also removes the only route by which Reply, Edit or
     * Delete could name a message the wire has no name for — which is why the rule is one
     * boolean covering the whole menu rather than four per-item checks.
     */
    @Test
    fun `the menu is absent on a pending bubble and on a tombstone`() = runTest {
        val c = signedIn()
        c.seed("acked", seq = 1)
        c.seed("gone", seq = 2, body = null, deletedAt = "2026-08-09T11:00:00.000Z")
        c.write.write { c.db.messageQueries.insertPending("pending", CID, ME, null, "not yet acked", 5_000) }

        val acked = c.bubble("acked")
        assertTrue(acked.menuable(), "an acknowledged, live message is the only case the menu can act on")
        assertNotNull(acked.serverId, "and it has the one name the wire accepts")

        val pending = c.bubble("pending")
        assertNull(pending.seq, "seq IS NULL is the definition of pending")
        assertFalse(pending.menuable(), "no seq, no server id, nothing any menu item could name")

        val tombstone = c.bubble("gone")
        assertTrue(tombstone.deleted)
        assertFalse(tombstone.menuable(), "a tombstone holds no reactions, no body to edit and nothing to quote")
    }

    @Test
    fun `a reply bubble renders its quote from the parent row`() = runTest {
        val c = signedIn()
        c.seed("root", seq = 1, body = "shall we say seven", sender = "u2")
        c.seed("reply", seq = 2, body = "yes", parent = "root")

        val reply = c.bubble("reply", isGroup = true, name = { if (it == "u2") "Ada" else null })

        val quote = assertNotNull(reply.quote, "a reply draws a quotation")
        assertEquals("root", quote.messageId)
        assertEquals("u2", quote.senderId)
        assertEquals("Ada", quote.senderName, "resolved under the group-only rule the bubble's own name follows")
        assertEquals("shall we say seven", quoteText(quote))
        assertFalse(quote.deleted)
        assertNull(c.bubble("root").quote, "a top-level message quotes nothing")
    }

    @Test
    fun `a DM quote names its author`() = runTest {
        val c = signedIn()
        c.seed("root", seq = 1, body = "shall we say seven", sender = "u2")
        c.seed("reply", seq = 2, body = "yes", parent = "root", sender = ME)
        val quote = assertNotNull(c.bubble("reply", isGroup = false, name = { if (it == "u2") "Ada" else null }).quote)
        assertEquals("Ada", quote.senderName)
        assertFalse(quote.mine)
    }

    @Test
    fun `a quote of my own message is mine`() = runTest {
        val c = signedIn()
        c.seed("root", seq = 1, body = "my plan", sender = ME)
        c.seed("reply", seq = 2, body = "agreed", parent = "root")
        val quote = assertNotNull(c.bubble("reply").quote)
        assertTrue(quote.mine, "the block reads \"You\"")
        assertEquals("root", quote.parentLocalId)
    }

    @Test
    fun `a photo parent carries its thumbnail path`() = runTest {
        val c = signedIn()
        c.seed(
            "photo",
            seq = 1,
            body = null,
            type = "media",
            attachment = WireAttachment(
                id = "att-1",
                kind = AttachmentKind.IMAGE,
                mime = "image/jpeg",
                size = 10,
                width = 100,
                height = 80,
            ),
        )
        c.write.write { c.db.attachmentQueries.setThumbPath("/cache/thumb-1", "photo") }
        c.seed("reply", seq = 2, body = "nice", parent = "photo")
        val quote = assertNotNull(c.bubble("reply").quote)
        assertEquals("/cache/thumb-1", quote.thumbPath)
        assertEquals("photo", quote.parentLocalId)
    }

    /**
     * A quoted photo reads as its kind, and a captioned one as the server's own preview
     * grammar — the same sentence the chat-list row for that message already prints.
     */
    @Test
    fun `a quoted attachment reads as its kind, with the caption after it`() = runTest {
        val c = signedIn()
        c.seed(
            "photo",
            seq = 1,
            body = "dinner",
            type = "media",
            attachment = WireAttachment(
                id = "att-1",
                kind = AttachmentKind.IMAGE,
                mime = "image/webp",
                size = 10,
                width = 100,
                height = 80,
            ),
        )
        c.seed("reply", seq = 2, body = "looks good", parent = "photo")

        assertEquals("Photo · dinner", quoteText(assertNotNull(c.bubble("reply").quote)))
    }

    /** `quoteText` hands back the markers, and that is deliberate. */
    @Test
    fun `a quoted body keeps its markers so each surface can decide what to do with them`() = runTest {
        val c = signedIn()
        c.seed("root", seq = 1, body = "*dinner* at 2*3", sender = "u2")
        c.seed("reply", seq = 2, body = "yes", parent = "root")

        val quote = quoteText(assertNotNull(c.bubble("reply").quote))
        assertEquals("*dinner* at 2*3", quote, "the styled surface needs the markers to style anything")
        assertEquals("dinner at 2*3", Markdown.plain(quote), "the stripped one keeps the unpaired marker")
    }

    /**
     * The one place a deletion must not leak. A snapshot taken at compose time would keep
     * showing content the parent's author destroyed, inside every reply, forever — so the
     * marker is answered *before* the body is ever consulted, and no path through `quoteText`
     * can print a destroyed body even if one were somehow still in the column.
     */
    @Test
    fun `a tombstoned parent renders the deletion marker and no part of the destroyed body`() = runTest {
        val c = signedIn()
        c.seed("root", seq = 1, body = "something regrettable")
        c.seed("reply", seq = 2, body = "quite", parent = "root")
        c.write.write { c.db.messageQueries.applyDelete(9_999, 5, "root") }

        val quote = assertNotNull(c.bubble("reply").quote, "a tombstoned parent is still a valid parent")
        assertTrue(quote.deleted)
        assertNull(quote.body, "the server nulls the body and the join reads it live")
        assertEquals(MESSAGE_DELETED, quoteText(quote))
        assertFalse(quoteText(quote).contains("regrettable"), "no part of it, by any route")
    }

    /**
     * A parent this device does not hold renders a neutral placeholder that fills in when the
     * row arrives, and issues no fetch of its own — there is no "fetch one message by id"
     * endpoint. It is a transient rather than a steady state, because local history is
     * contiguous from `seq = 1` by construction, so the only window it covers is between the
     * batch carrying the reply and the batch carrying its parent.
     *
     * `type` is the witness for "the join found no row at all": it is `NOT NULL` on the table,
     * so a null cannot mean anything else. Keying on `body` would confuse an unsynced parent
     * with a photograph sent without a caption.
     */
    @Test
    fun `a parent the device does not hold renders the placeholder, and fills in when it arrives`() = runTest {
        val c = signedIn()
        c.seed("reply", seq = 2, body = "yes", parent = "not-here-yet")

        val pending = assertNotNull(c.bubble("reply").quote, "the chip is drawn during the window, not withheld")
        assertEquals("not-here-yet", pending.messageId)
        assertNull(pending.type, "every joined column is null while the parent is missing")
        assertEquals(QUOTE_UNAVAILABLE, quoteText(pending))

        // The batch carrying the parent lands; nothing is written to the reply.
        c.seed("not-here-yet", seq = 1, body = "shall we say seven")

        assertEquals("shall we say seven", quoteText(assertNotNull(c.bubble("reply").quote)), "the live join fills it in")
    }

    private companion object {
        const val CID = "conv1"
        const val ME = "me"
        const val PAGE = 50L
        const val AWAIT_TIMEOUT_MS = 5_000L
        const val POLL_MS = 5L
    }
}
