package chat.skein.ui

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [LinkInbox]'s three properties, and the first one is the bug. */
class LinkInboxTest {

    @Test
    fun `a link offered before anything is collecting is still delivered`() = runTest {
        val inbox = LinkInbox<String>()

        inbox.offer("asha")

        assertEquals("asha", inbox.pending.filterNotNull().first())
    }

    /** The other half: a read link is gone, so a rotation re-collecting sees nothing to do. */
    @Test
    fun `clearing is what stops a second collector from re-navigating`() {
        val inbox = LinkInbox<String>()

        inbox.offer("asha")
        assertEquals("asha", inbox.pending.value)

        inbox.clear()
        assertNull(inbox.pending.value, "a link acted on must not be delivered again")
    }

    /**
     * Conflation must not swallow a repeat: tapping the same link twice is two navigations.
     */
    @Test
    fun `the same link tapped twice arrives twice`() = runTest {
        val inbox = LinkInbox<String>()

        inbox.offer("asha")
        assertEquals("asha", inbox.pending.filterNotNull().first())
        inbox.clear()
        inbox.offer("asha")

        assertEquals("asha", inbox.pending.filterNotNull().first())
    }

    @Test
    fun `the shape this replaced drops a link offered before anything collects`() = runTest {
        val dropped = MutableSharedFlow<String>(extraBufferCapacity = 4, onBufferOverflow = BufferOverflow.DROP_OLDEST)

        assertTrue(dropped.tryEmit("asha"), "tryEmit reports success, which is exactly the trap")

        assertNull(withTimeoutOrNull(GONE_MS) { dropped.first() }, "a replay-0 emission with no collector is gone")
    }

    /** The SESSION gate, and the property is not taken and not cleared. */
    @Test
    fun `a link is not taken and not cleared until a session exists`() {
        val inbox = LinkInbox<String>()
        inbox.offer("asha")

        assertNull(inbox.claim(sessionExists = false), "no session, so nothing may be acted on")
        assertEquals("asha", inbox.pending.value, "and the link must survive to be acted on later")

        assertEquals("asha", inbox.claim(sessionExists = true), "the link the reader signed in for")
        assertNull(inbox.pending.value, "taking it clears it, so a rotation does not re-navigate")
        assertNull(inbox.claim(sessionExists = true), "delivered exactly once")
    }

    /** An empty inbox has nothing to give, session or no session. */
    @Test
    fun `claiming an empty inbox is not an event`() {
        assertNull(LinkInbox<String>().claim(sessionExists = true))
        assertNull(LinkInbox<Unit>().claim(sessionExists = true))
    }

    /**
     * The pairing warning's shape: it carries nothing, and `null` still means "none pending".
     */
    @Test
    fun `a payload-free inbox still distinguishes pending from empty`() {
        val inbox = LinkInbox<Unit>()

        assertNull(inbox.pending.value)
        inbox.offer(Unit)
        assertEquals(Unit, inbox.pending.value)
        inbox.clear()
        assertNull(inbox.pending.value)
    }

    private companion object {
        /** Virtual time under `runTest`, so this costs nothing and is deterministic. */
        const val GONE_MS = 250L
    }
}
