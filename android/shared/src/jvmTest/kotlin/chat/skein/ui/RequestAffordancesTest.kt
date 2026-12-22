package chat.skein.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RequestAffordancesTest {

    /**
     * An ordinary accepted DM: everything on, nothing said. This is the control, and it is the
     * configuration in which a wrong gate is invisible.
     */
    @Test
    fun `an ordinary DM draws no notice and withholds nothing`() {
        val ui = requestAffordances(request = false, pending = false, isGroup = false, hasPeer = true)

        assertEquals(RequestAffordances(banner = false, pendingNote = false, attachments = true, calls = true), ui)
    }

    /**
     * The RECIPIENT's side: the banner, no paperclip, no call.
     *
     * The composer itself is not in this table and that is deliberate — it stays live, because
     * a reply is the natural accept and the server folds the acceptance into the send
     * transaction. Withholding it would leave the only way to accept a request being a button.
     */
    @Test
    fun `a request draws the banner and withholds the attachment and the call`() {
        val ui = requestAffordances(request = true, pending = false, isGroup = false, hasPeer = true)

        assertTrue(ui.banner, "who is asking, and the two answers")
        assertFalse(ui.pendingNote, "the recipient is not waiting on anybody")
        assertFalse(ui.attachments, "a stranger does not get media out of somebody who has not said yes")
        assertFalse(ui.calls, "and cannot be rung either")
    }

    /**
     * The REQUESTER's side, and the asymmetry is the assertion.
     *
     * `PlaceCall` refuses in both directions with the blocked party's bytes, so a call button
     * here could only fail — this screen does not draw affordances that can only fail.
     * Attachments are the opposite case: the server takes them, so hiding the paperclip would
     * be a refusal this client invented, and the message would go nowhere with nothing
     * explaining why.
     */
    @Test
    fun `a pending request says so, keeps the attachment, and loses the call`() {
        val ui = requestAffordances(request = false, pending = true, isGroup = false, hasPeer = true)

        assertFalse(ui.banner, "there is nothing here for the requester to accept")
        assertTrue(ui.pendingNote, "their own message will sit on one tick, and this is why")
        assertTrue(ui.attachments, "the server accepts media from either side — inventing a refusal loses messages")
        assertFalse(ui.calls, "but PlaceCall refuses BOTH parties, so the button could only fail")
    }

    @Test
    fun `a group and Saved Messages are untouched, and still uncallable`() {
        val group = requestAffordances(request = false, pending = false, isGroup = true, hasPeer = false)
        assertEquals(RequestAffordances(banner = false, pendingNote = false, attachments = true, calls = false), group)

        val saved = requestAffordances(request = false, pending = false, isGroup = false, hasPeer = false)
        assertFalse(saved.calls, "Saved Messages has no peer to call")
        assertTrue(saved.attachments, "and is otherwise an ordinary conversation")
    }

    /**
     * Both keys at once cannot happen — the serialiser tests `request` first and emits at most
     * one — and the decision is written so that it could not be drawn even if it did.
     *
     * A banner asking the reader to accept, above a line telling them to wait, is a screen
     * with no correct reading, and "the server will never send that" is not a reason for a
     * client to have no answer for it.
     */
    @Test
    fun `both at once still draws exactly one notice`() {
        val ui = requestAffordances(request = true, pending = true, isGroup = false, hasPeer = true)

        assertTrue(ui.banner)
        assertFalse(ui.pendingNote, "the reader is asked to decide, not told to wait")
    }

    @Test
    fun `a blocked request draws no banner and still offers nothing else`() {
        val ui = requestAffordances(request = true, pending = false, isGroup = false, hasPeer = true, blocked = true)

        assertFalse(ui.banner, "an Accept beside a BlockedComposer is a control the server would honour")
        assertFalse(ui.attachments, "blocking is not accepting")
        assertFalse(ui.calls, "and PlaceCall refuses a blocked pair with the request's own bytes")
        assertFalse(ui.pendingNote, "nothing here is waiting on the other person")
    }

    /**
     * The control beside it: blocking an ORDINARY conversation was never about this table, and
     * must not start hiding something it did not hide before.
     */
    @Test
    fun `blocking an ordinary DM changes nothing in this table`() {
        val ui = requestAffordances(request = false, pending = false, isGroup = false, hasPeer = true, blocked = true)

        assertEquals(RequestAffordances(banner = false, pendingNote = false, attachments = true, calls = true), ui)
    }
}
