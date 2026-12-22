package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.db.MessagePage
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GroupBubbleTest {

    private val names = mapOf("me" to "Me", "ravi" to "Ravi", "asha" to "Asha")

    private suspend fun AppContainer.seed(cid: String, type: String, senderId: String?, body: String, seq: Long): MessagePage {
        write.write {
            db.conversationQueries.insertStubIfAbsent(cid, type)
            db.messageQueries.upsertFromServer(
                localId = "srv-$cid-$seq",
                serverId = "srv-$cid-$seq",
                cid = cid,
                senderId = senderId,
                parentId = null,
                seq = seq,
                rev = seq,
                type = if (senderId == null) "system" else "text",
                body = body,
                createdAt = 1,
                localCreatedAt = 1,
                editedAt = null,
                deletedAt = null,
            )
        }
        return write.write { db.messageQueries.messagePage(cid, Long.MAX_VALUE, 10).executeAsList() }.first { it.seq == seq }
    }

    /**
     * A group bubble renders the sender name; a DM bubble does not — one other person, and
     * they are already the header.
     */
    @Test
    fun `a group bubble names the sender and a dm bubble does not`() = runTest {
        val c = AppContainer(TestPlatform())
        val group = c.seed("g1", "group", "ravi", "hello", 1)
        val dm = c.seed("d1", "dm", "ravi", "hello", 1)

        assertEquals("Ravi", group.toBubble(null, me = "me", isGroup = true) { names[it] }.senderName)
        assertNull(dm.toBubble(null, me = "me", isGroup = false) { names[it] }.senderName)
    }

    /** My own message needs no attribution in either kind of conversation. */
    @Test
    fun `my own group message is not labelled with my name`() = runTest {
        val c = AppContainer(TestPlatform())
        val mine = c.seed("g1", "group", "me", "hello", 1)

        val bubble = mine.toBubble(null, me = "me", isGroup = true) { names[it] }
        assertTrue(bubble.mine)
        assertNull(bubble.senderName)
    }

    /**
     * An author this device holds no profile for renders no name, not "Someone": the screen
     * has already fired a batched `GET /users?ids=` for exactly this id, and a name that
     * appears a moment later beats a placeholder that never corrects itself. The id is still
     * on the bubble, which is what the screen derives that request from.
     */
    @Test
    fun `an unresolved sender renders no name and is still identified for the batch fetch`() = runTest {
        val c = AppContainer(TestPlatform())
        val row = c.seed("g1", "group", "departed", "hello", 1)

        val bubble = row.toBubble(null, me = "me", isGroup = true) { names[it] }
        assertNull(bubble.senderName)
        assertEquals("departed", bubble.senderId)
    }

    /**
     * A system row is an event, not a message: no author to resolve, no side to align to, no
     * tick. `sender_id IS NULL` is the storage-level definition the server enforces, so the
     * flag is derived from the null rather than from `type`.
     */
    @Test
    fun `a system row renders no sender name and takes no side`() = runTest {
        val c = AppContainer(TestPlatform())
        val row = c.seed("g1", "group", null, """{"k":"member_added","a":"ravi","t":["asha"]}""", 2)

        val bubble = row.toBubble(TickWatermarks(9, 9), me = "me", isGroup = true) { names[it] }
        assertTrue(bubble.system)
        assertNull(bubble.senderId)
        assertNull(bubble.senderName)
        assertTrue(!bubble.mine, "a null author is neither mine nor theirs")
        assertEquals(Tick.None, bubble.tick, "an event carries no receipt")
        assertEquals("Ravi added Asha", bubble.systemText)
    }

    @Test
    fun `an unknown system kind still produces a row carrying the placeholder`() = runTest {
        val c = AppContainer(TestPlatform())
        val row = c.seed("g1", "group", null, """{"k":"member_approved","a":"ravi"}""", 3)

        val bubble = row.toBubble(null, me = "me", isGroup = true) { names[it] }
        assertTrue(bubble.system)
        assertEquals(EVENT_PLACEHOLDER, bubble.systemText)
    }

    /**
     * An ordinary message never carries an event line, whichever kind of conversation it is in
     * — the two renderers are mutually exclusive by construction.
     */
    @Test
    fun `an ordinary message carries no system text`() = runTest {
        val c = AppContainer(TestPlatform())
        val row = c.seed("g1", "group", "ravi", "hello", 1)

        assertNull(row.toBubble(null, me = "me", isGroup = true) { names[it] }.systemText)
    }

    @Test
    fun `a group message from a deleted sender is flagged, so the composable can localise it`() = runTest {
        val c = AppContainer(TestPlatform())
        val row = c.seed("g1", "group", "ravi", "hello", 1)
        val deleted = mapOf("ravi" to true)

        val bubble = row.toBubble(null, me = "me", isGroup = true, senderDeleted = { deleted[it] == true }) { names[it] }

        assertTrue(bubble.senderDeleted, "the mapping must carry the flag; today Bubble has no such field")
    }

    /** The falsifying control: an ordinary (not deleted) sender must not be flagged. */
    @Test
    fun `an ordinary sender is not flagged as deleted`() = runTest {
        val c = AppContainer(TestPlatform())
        val row = c.seed("g1", "group", "ravi", "hello", 1)

        val bubble = row.toBubble(null, me = "me", isGroup = true, senderDeleted = { false }) { names[it] }

        assertTrue(!bubble.senderDeleted)
    }
}
