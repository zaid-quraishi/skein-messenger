package chat.skein.ui

import chat.skein.resources.Res
import chat.skein.resources.action_pin
import chat.skein.resources.action_star
import chat.skein.resources.action_unpin
import chat.skein.resources.action_unstar
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SelectionActionsTest {

    private fun actions(vararg selected: Bubble, group: Boolean = false, canPin: Boolean = true, pinned: Set<String> = emptySet()) =
        selectionActions(selected.toList(), isGroup = group, canPin = canPin, pinnedIds = pinned)

    private val mine = fixtureBubble(id = "a", body = "mine", mine = true)
    private val theirs = fixtureBubble(id = "b", body = "theirs")

    @Test
    fun `Reply is not offered where the user cannot reply`() {
        assertTrue(selectionActions(listOf(theirs), isGroup = true, canPin = false, pinnedIds = emptySet()).reply)
        assertFalse(selectionActions(listOf(theirs), isGroup = true, canPin = false, pinnedIds = emptySet(), canReply = false).reply)
    }

    // --- Edit, from BubbleMenuTest ----------------------------------------------------------

    @Test
    fun `Edit is offered on my plain text and never on a frameless message or a card type`() {
        assertTrue(actions(mine).edit)
        assertFalse(
            actions(mine.copy(type = "media", attachment = fixturePhoto().copy(borderless = true))).edit,
            "EditMessage.php 404s a borderless target",
        )
        assertTrue(actions(mine.copy(type = "media", attachment = fixturePhoto())).edit, "an ordinary framed photo's caption")
        assertFalse(actions(mine.copy(type = "voice")).edit)
        assertFalse(actions(mine.copy(type = "sticker")).edit)
        assertFalse(actions(theirs).edit, "never on someone else's")
        assertFalse(actions(mine, mine.copy(localId = "c")).edit, "one at a time")
    }

    // --- Star, from StarMenuTest -------------------------------------------------------------

    @Test
    fun `Star or Unstar by the local mark, from resources, Unstar only when every one is starred`() {
        assertEquals(Res.string.action_star, actions(theirs).star)
        assertEquals(Res.string.action_unstar, actions(theirs.copy(starred = true)).star)
        assertEquals(Res.string.action_star, actions(theirs.copy(starred = true), mine).star, "mixed: Star")
        assertEquals(Res.string.action_unstar, actions(theirs.copy(starred = true), mine.copy(starred = true)).star)
    }

    @Test
    fun `nothing is offered on a pending message or a tombstone`() {
        val pending = mine.copy(seq = null, serverId = null, sendState = SendState.Queued)
        val gone = theirs.copy(deleted = true)
        for (b in listOf(pending, gone)) {
            val a = actions(b)
            assertNull(a.star)
            assertFalse(a.reply || a.copy || a.forward || a.report)
        }
    }

    // --- the multi-select rules --------------------------------------------------------------

    @Test
    fun `Copy many only when every body is there`() {
        assertTrue(actions(mine, theirs).copy)
        assertFalse(actions(mine, theirs.copy(body = null, type = "media", attachment = fixturePhoto())).copy)
        assertFalse(actions(theirs.copy(body = "")).copy)
    }

    @Test
    fun `Delete many only when every message is mine`() {
        assertTrue(actions(mine, mine.copy(localId = "c")).delete)
        assertFalse(actions(mine, theirs).delete)
        assertFalse(actions(theirs).delete)
    }

    @Test
    fun `Forward only when every one is forwardable`() {
        assertTrue(actions(mine, theirs).forward)
        assertFalse(actions(mine, theirs.copy(system = true, senderId = null)).forward, "a system row is about one conversation")
    }

    @Test
    fun `Info only for one of mine in a group`() {
        assertTrue(actions(mine, group = true).info)
        assertFalse(actions(mine).info, "a DM's ticks say it")
        assertFalse(actions(theirs, group = true).info)
        assertFalse(actions(mine, mine.copy(localId = "c"), group = true).info)
    }

    @Test
    fun `Report never on mine`() {
        assertTrue(actions(theirs).report)
        assertFalse(actions(mine).report)
        assertFalse(actions(theirs.copy(system = true, senderId = null)).report, "a system row has nobody to report")
        assertFalse(actions(theirs, fixtureBubble(id = "d")).report, "one at a time")
    }

    @Test
    fun `Reply only on one`() {
        assertTrue(actions(theirs).reply)
        assertFalse(actions(theirs, mine).reply)
    }

    @Test
    fun `a parent with replies offers View thread with its count, and every message Reply in thread`() {
        val parent = theirs.copy(replyCount = 2)
        assertEquals(ThreadCount(2, atLeast = false), actions(parent).viewThread)
        assertTrue(actions(parent).replyInThread)
        assertNull(actions(theirs).viewThread, "no replies: nothing to view")
        assertTrue(actions(theirs).replyInThread, "but a thread can always be started")
        assertNull(actions(parent, mine).viewThread, "one at a time")
        assertFalse(actions(parent, mine).replyInThread)
        assertFalse(actions(theirs.copy(system = true, senderId = null)).replyInThread, "a system row has no thread")
    }

    @Test
    fun `a partially synced chat names the count as a lower bound`() {
        val parent = theirs.copy(replyCount = 2)
        assertEquals(
            ThreadCount(2, atLeast = true),
            selectionActions(listOf(parent), isGroup = false, canPin = true, pinnedIds = emptySet(), partiallySynced = true).viewThread,
        )
    }

    @Test
    fun `Pin by the admin gate, labelled by the pin table`() {
        assertEquals(Res.string.action_pin, actions(theirs).pin)
        assertEquals(Res.string.action_unpin, actions(theirs, pinned = setOf("b")).pin)
        assertNull(actions(theirs, canPin = false).pin, "a group non-admin cannot pin")
        assertNull(actions(theirs, mine).pin)
    }
}
