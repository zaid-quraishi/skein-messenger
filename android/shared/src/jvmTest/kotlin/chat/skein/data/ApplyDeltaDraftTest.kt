package chat.skein.data

import chat.skein.AppContainer
import chat.skein.net.WireConversation
import chat.skein.platform.TestPlatform
import chat.skein.ui.ConversationViewModel
import chat.skein.ui.TestScreens
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The cross-device draft's apply path, through a real [AppContainer], a real SQLite and the
 * real `applyDelta` transaction — the half [DraftSyncTest] deliberately cannot reach.
 */
class ApplyDeltaDraftTest {

    /**
     * Only the last case opens a screen, but `viewModelScope` is `Main.immediate` and a JVM
     * has no main dispatcher — see [TestScreens] for what a dropped ViewModel does to the
     * tests that run after it.
     */
    private val screens = TestScreens()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        Dispatchers.resetMain()
    }

    @Test
    fun `a draft from another handset lands on the row with its stamp`() = runTest {
        val c = signedIn()

        c.deliver(wire("91", draft = "half a thought", at = LAPTOP_AT))

        assertEquals("half a thought", c.row("91").draft)
        assertEquals(Timestamps.parseMillis(LAPTOP_AT), c.row("91").draft_updated_at)
    }

    /**
     * Newest wins, in both directions — and this is the case that catches the two stamps being
     * read the wrong way round, because an inverted comparison passes the first test above and
     * fails only here.
     */
    @Test
    fun `an older stamp is refused and a newer one is taken`() = runTest {
        val c = signedIn()
        c.deliver(wire("91", draft = "half a thought", at = LAPTOP_AT))

        c.deliver(wire("91", draft = "an older redelivery", at = EARLIER_AT))
        assertEquals("half a thought", c.row("91").draft, "a redelivered older draft cannot undo the newer one")
        assertEquals(Timestamps.parseMillis(LAPTOP_AT), c.row("91").draft_updated_at, "and cannot move the stamp back")

        c.deliver(wire("91", draft = "and then some", at = LATER_AT))
        assertEquals("and then some", c.row("91").draft)
        assertEquals(Timestamps.parseMillis(LATER_AT), c.row("91").draft_updated_at)
    }

    /**
     * The clear, and the draft it must not clear.
     *
     * Conversation 91 has been through the server; 92 holds a draft this device typed and
     * never managed to push. The SAME delta — one with no draft on either row, which is what a
     * page carrying an ordinary new message looks like — must empty the first and leave the
     * second exactly where it is. BOTH rows carry a stamp, so it is the sync BIT doing the
     * work: a rule that read the stamp instead would pass the left half of this test and
     * destroy 92.
     */
    @Test
    fun `silence empties the row the server was told about, and only that one`() = runTest {
        val c = signedIn()
        c.deliver(wire("91", draft = "half a thought", at = LAPTOP_AT), wire("92"))
        c.conversations.setDraft("92", "typed here, never sent")

        c.deliver(wire("91"), wire("92"))

        assertNull(c.row("91").draft, "the send emptied it, here or on another handset")
        assertNull(c.row("91").draft_updated_at, "and the stamp goes with the text rather than staying as a tombstone")
        assertEquals(0L, c.row("91").draft_synced)
        assertEquals(
            "typed here, never sent",
            c.row("92").draft,
            "a draft the server was never told about is not one its silence may delete",
        )
    }

    /**
     * Focus, at the level where it is actually consulted: it is registered on the repository,
     * so the sync engine's transaction can honour it without the screen having to defend
     * itself, and it refuses the CLEAR as well as the apply.
     */
    @Test
    fun `focus refuses the apply and the clear alike, and lets go when another conversation claims it`() = runTest {
        val c = signedIn()
        c.deliver(wire("91", draft = "half a thought", at = LAPTOP_AT))
        c.conversations.composerFocus("91", focused = true)

        c.deliver(wire("91", draft = "from the laptop", at = LATER_AT))
        assertEquals("half a thought", c.row("91").draft, "a newer draft does not land under the user's thumb")

        c.deliver(wire("91"))
        assertEquals("half a thought", c.row("91").draft, "and neither does a clear, on the same rule")

        // Focus is singular: another conversation claiming it releases this one, exactly as
        // the navigation transition does, and the next delta is free to land.
        c.conversations.composerFocus("92", focused = true)
        c.deliver(wire("91", draft = "from the laptop", at = LATER_AT))
        assertEquals("from the laptop", c.row("91").draft)

        c.deliver(wire("91"))
        assertNull(c.row("91").draft, "and once nothing is focused here, the send's clear lands")
    }

    /**
     * The three local writes, each owning exactly what it knows.
     *
     * The stamp is minted beside the TEXT — the cross-client contract with
     * `web/src/ui/drafts.ts`, without which a phone and a browser debouncing differently would
     * order each other's keystrokes by whose wait was longer.
     */
    @Test
    fun `the save stamps and unsyncs, and the acknowledgement does neither`() = runTest {
        val c = signedIn()
        c.deliver(wire("91", draft = "from the laptop", at = LAPTOP_AT))
        assertEquals(1L, c.row("91").draft_synced, "an applied draft is one the server demonstrably has")

        c.conversations.setDraft("91", "typed over it")
        val stamped = c.row("91")
        assertEquals(0L, stamped.draft_synced, "a keystroke means the server no longer holds what is here")
        assertNotNull(stamped.draft_updated_at)
        assertNotEquals(
            Timestamps.parseMillis(LAPTOP_AT),
            stamped.draft_updated_at,
            "the save minted its own stamp rather than inheriting the served one",
        )

        c.conversations.markDraftSynced("91", synced = true, pushedAt = assertNotNull(stamped.draft_updated_at))
        assertEquals(1L, c.row("91").draft_synced)

        c.clock.advanceBy(1)
        c.conversations.setDraft("91", "typed over it again")
        c.conversations.markDraftSynced("91", synced = false, pushedAt = assertNotNull(c.row("91").draft_updated_at))

        assertEquals(0L, c.row("91").draft_synced, "an empty push tells the server to hold none, and says so here")
        assertEquals("typed over it again", c.row("91").draft, "an acknowledgement never writes the text back")
    }

    /**
     * The acknowledgement belongs to the draft that was PUSHED, and the row can move while the
     * request is on the wire.
     *
     * `draft_synced` is not a decoration: it is the whole gate on the clear arm, so a 1 written
     * onto text the server has never been told about turns the very next delta that serves no
     * draft — the peer replying is enough — into a deletion of a sentence the user typed and
     * never sent.
     */
    @Test
    fun `an acknowledgement for a draft the user has typed over is not applied`() = runTest {
        val c = signedIn()
        c.deliver(wire("91"))

        c.conversations.setDraft("91", "see you at six")
        val pushed = assertNotNull(c.conversations.draftToPush("91"))

        // The keystroke that lands while the PUT is in flight. The clock moves because the
        // stamp IS the draft's identity — two saves in the same millisecond are one draft.
        c.clock.advanceBy(1)
        c.conversations.setDraft("91", "see you at six, at the usual place")

        c.conversations.markDraftSynced("91", synced = true, pushedAt = pushed.updatedAt)

        assertEquals(0L, c.row("91").draft_synced, "the server was told about the OLD text, not this")

        // The harm, where the user would feel it: a delta carrying no draft for this row.
        c.deliver(wire("91"))

        assertEquals("see you at six, at the usual place", c.row("91").draft, "and so the silence deletes nothing")
    }

    /** A save that changes nothing mints nothing — the guard on `setDraft`'s own `WHERE`. */
    @Test
    fun `re-saving the text the row already holds neither restamps nor unsyncs it`() = runTest {
        val c = signedIn()
        c.deliver(wire("91", draft = "from the laptop", at = LAPTOP_AT))

        c.clock.advanceBy(1_000)
        c.conversations.setDraft("91", "from the laptop")

        assertEquals(
            Timestamps.parseMillis(LAPTOP_AT),
            c.row("91").draft_updated_at,
            "the laptop's stamp stands: this device typed nothing",
        )
        assertEquals(1L, c.row("91").draft_synced, "and the server still demonstrably holds it")
    }

    @Test
    fun `a push the server refused is not marked synced, and the silence that follows deletes nothing`() = runTest {
        val refused = signedIn(stored = false)
        refused.deliver(wire("91"))
        refused.conversations.setDraft("91", "be there in ten")

        screens.open(ConversationViewModel(refused, "91")).pushDraft().join()

        assertEquals(0L, refused.row("91").draft_synced, "the server kept nothing, so nothing is synced")

        refused.deliver(wire("91"))

        assertEquals("be there in ten", refused.row("91").draft, "and its silence may not delete what it never held")

        val accepted = signedIn(stored = true)
        accepted.deliver(wire("91"))
        accepted.conversations.setDraft("91", "be there in ten")

        screens.open(ConversationViewModel(accepted, "91")).pushDraft().join()

        assertEquals(1L, accepted.row("91").draft_synced, "an accepted push IS a sync, or the feature is off")

        accepted.deliver(wire("91"))

        assertNull(accepted.row("91").draft, "and the send's clear lands on the row the server was told about")
    }

    /**
     * The virtual clock behind [ConversationRepository.setDraft]'s stamp, so a test can put
     * two saves in two different milliseconds — which is what makes them two drafts.
     */
    private val AppContainer.clock get() = (platform as TestPlatform).clock

    /**
     * [stored] is the draft endpoint's answer — `{"stored": …}` on `/draft`, `{}` everywhere
     * else, which is what every other call these screens make is content with.
     */
    private suspend fun signedIn(stored: Boolean? = null): AppContainer {
        val platform = TestPlatform()
        platform.handler = { request ->
            val draftCall = stored != null && request.url.encodedPath.endsWith("/draft")
            val body = if (draftCall) "{\"stored\":$stored}" else "{}"
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
        }
        return AppContainer(platform).also { it.session.save(token = "t", userId = ME, deviceId = "d1") }
    }

    private fun wire(id: String, draft: String? = null, at: String? = null) = WireConversation(
        id = id,
        type = "dm",
        lastSeq = 1,
        lastRev = 1,
        draft = draft,
        draftUpdatedAt = at,
    )

    /** One delta page, applied the way `SyncEngine` applies one. */
    private suspend fun AppContainer.deliver(vararg rows: WireConversation) =
        conversations.applyDelta(ME, emptyList(), rows.toList(), emptyList(), null)

    private suspend fun AppContainer.row(id: String) = write.write { db.conversationQueries.byId(id).executeAsOne() }

    private companion object {
        const val ME = "me"

        const val EARLIER_AT = "2026-09-04T09:30:15.100Z"
        const val LAPTOP_AT = "2026-09-04T09:30:15.250Z"
        const val LATER_AT = "2026-09-04T09:30:16.000Z"
    }
}
