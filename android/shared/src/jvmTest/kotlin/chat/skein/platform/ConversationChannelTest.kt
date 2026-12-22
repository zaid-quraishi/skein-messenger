package chat.skein.platform

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A conversation's own notification channel: its identifier, and the routing it takes part in.
 */
class ConversationChannelTest {

    /**
     * The whole of the collision argument, asserted rather than assumed.
     *
     * A conversation identifier that derived one of the three category ids would not fail
     * loudly — it would silently re-point a category at a conversation on the devices that
     * already have users on them. The prefix is what makes that unrepresentable, and the
     * pathological ids below are the ones somebody would reach for to try.
     */
    @Test
    fun `a conversation channel id collides with none of the three category ids`() {
        val categories = listOf(NotificationChannels.DIRECT, NotificationChannels.GROUPS, NotificationChannels.SILENT)
        val ids = listOf("c1", "messages", "groups", "silent", "conv:messages", "", "01J8ZQ")

        ids.forEach { cid ->
            val derived = NotificationChannels.conversationChannelId(cid)
            assertFalse(derived in categories, "conversation id '$cid' derived a category channel id")
            assertTrue(derived.startsWith("conv:"), "the prefix is the collision argument")
        }
    }

    /**
     * The three ids are asserted as literal strings, exactly as `NotificationChannelTest`
     * asserts `messages` — repeated here rather than referenced because this is the change
     * that adds channels beside them, and comparing a constant to itself would pass after a
     * rename. A rename is invisible in development (a fresh install shows whatever definition
     * it is given) and permanent in production (Android ignores a redefinition of an existing
     * channel id, so every existing customisation is silently abandoned). This fails the build
     * rather than a user's phone.
     */
    @Test
    fun `introducing conversation channels leaves the category ids untouched`() {
        assertEquals("messages", NotificationChannels.DIRECT)
        assertEquals("groups", NotificationChannels.GROUPS)
        assertEquals("silent", NotificationChannels.SILENT)
        assertEquals(listOf("messages", "groups", "silent"), NotificationChannels.ALL.map { it.id })
    }

    /**
     * A customised conversation posts to its own channel; an uncustomised one to its
     * category's.
     */
    @Test
    fun `forConversation returns the conversation channel when it has one and the category otherwise`() {
        assertEquals("conv:c1", NotificationChannels.forConversation("c1", "dm", hasOwnChannel = true))
        assertEquals("conv:c2", NotificationChannels.forConversation("c2", "group", hasOwnChannel = true))
        assertEquals("messages", NotificationChannels.forConversation("c1", "dm", hasOwnChannel = false))
        assertEquals("groups", NotificationChannels.forConversation("c2", "group", hasOwnChannel = false))
    }

    /** The uncustomised case is not a new path — it is the old one. */
    @Test
    fun `a conversation with no channel routes exactly as it does today`() {
        listOf("dm", "group", "channel", "").forEach { type ->
            assertEquals(
                NotificationChannels.forType(type),
                NotificationChannels.forConversation("c1", type, hasOwnChannel = false),
            )
        }
    }

    /**
     * A disabled conversation channel must post nothing rather than fall back.
     *
     * `hasOwnChannel` is existence, never enabledness: a channel the user switched off still
     * exists, so this routes to it and Android drops the post — which is the required outcome.
     */
    @Test
    fun `a disabled conversation channel does not fall back to the category channel`() {
        // The channel exists; the user disabled it. Both arms of the routing decision see only
        // that it exists, so both send the notification to the channel that will swallow it.
        assertEquals("conv:c1", NotificationChannels.forConversation("c1", "dm", hasOwnChannel = true))
        assertTrue(
            NotificationChannels.forConversation("c1", "dm", hasOwnChannel = true) != NotificationChannels.DIRECT,
            "a disabled conversation channel must not be routed round",
        )
    }
}
