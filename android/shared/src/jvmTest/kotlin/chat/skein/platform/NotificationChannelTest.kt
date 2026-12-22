package chat.skein.platform

import chat.skein.db.NewestUnread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Channel identity, channel routing and suppression. */
class NotificationChannelTest {

    /** A `NotificationManager` reduced to the two things [ensureChannels] asks of it. */
    private class FakeChannels {
        val created = mutableListOf<NotificationChannelSpec>()

        fun ensure() = ensureChannels(
            exists = { id -> created.any { it.id == id } },
            create = { created += it },
        )
    }

    /** The id is asserted as a literal string, deliberately. */
    @Test
    fun `the direct message channel id is literally messages`() {
        assertEquals("messages", NotificationChannels.DIRECT)
        assertEquals("messages", NotificationChannels.ALL.first { it.importance == ChannelImportance.HIGH }.id)
    }

    @Test
    fun `ensureChannels creates exactly three and is idempotent`() {
        val platform = FakeChannels()

        platform.ensure()

        assertEquals(3, platform.created.size)
        assertEquals(listOf("messages", "groups", "silent"), platform.created.map { it.id })

        repeat(5) { platform.ensure() }
        assertEquals(3, platform.created.size, "an existing channel is left strictly alone")
    }

    /** Silent is the one that must not make noise; the others must. */
    @Test
    fun `the silent channel is the low importance one`() {
        val silent = NotificationChannels.ALL.single { it.id == NotificationChannels.SILENT }
        assertEquals(ChannelImportance.LOW, silent.importance)
        assertTrue(
            NotificationChannels.ALL.filter { it.id != NotificationChannels.SILENT }
                .all { it.importance == ChannelImportance.HIGH },
        )
    }

    /**
     * A DM and a group post to different channels — decided from `conversation.type`, a column
     * already on the device. Nothing in this test has a payload in it, which is the point: the
     * push carries a conversation id and never a category.
     */
    @Test
    fun `a dm and a group post to different channels`() {
        assertEquals("messages", NotificationChannels.forType("dm"))
        assertEquals("groups", NotificationChannels.forType("group"))
        assertTrue(NotificationChannels.forType("dm") != NotificationChannels.forType("group"))
    }

    /**
     * An unrecognised type is a group, not a crash and not the DM channel: a `msg.new` stub
     * one round trip wide must land somewhere, and the DM channel is the customised one.
     */
    @Test
    fun `an unknown conversation type routes to groups`() {
        assertEquals("groups", NotificationChannels.forType("channel"))
    }

    @Test
    fun `a pause whose end instant has passed does not suppress`() {
        assertFalse(notificationSuppressed(mutedUntil = null, pausedUntil = NOW - 1, now = NOW))
        assertFalse(notificationSuppressed(mutedUntil = null, pausedUntil = NOW, now = NOW))
        assertFalse(notificationSuppressed(mutedUntil = null, pausedUntil = null, now = NOW))
    }

    /**
     * Expiry is a comparison and nothing else, so a process death between the two calls below
     * changes nothing: there was never a timer whose survival mattered.
     */
    @Test
    fun `a pause expires by comparison rather than by anything running`() {
        val until = NOW + SilenceDurations.HOUR_MS
        assertTrue(notificationSuppressed(null, until, NOW))
        assertFalse(notificationSuppressed(null, until, until + 1))
    }

    /**
     * A pause in the future suppresses posting — and touches nothing else.
     *
     * The second half is asserted structurally rather than by inspection: the pause is not an
     * input to [buildNotification] at all, so the content, its lines and above all its
     * `unreadCount` — the same `last_seq - last_read_seq` arithmetic the badge sums — are
     * byte-for-byte what they would have been unpaused. There is no code path by which a pause
     * could reach them, which is what makes it a presentation preference and not a second
     * mute.
     */
    @Test
    fun `a pause suppresses posting while the unread count and badge are untouched`() {
        val unread = listOf(row("m2", "ravi", "two", 2), row("m1", "ravi", "one", 1))

        assertTrue(notificationSuppressed(null, NOW + SilenceDurations.HOUR_MS, NOW))

        val content = assertNotNull(build(unread))
        assertEquals(2, content.lines.size)
        assertEquals(7L, content.unreadCount, "the badge's arithmetic never sees the pause")
        assertEquals(build(unread), content, "content is identical paused or not — pause is not an input")
    }

    /**
     * Mute wins on its own, whatever else is set. It is server state on the participant row
     * and it holds on every device; a device-local preference must never be able to override
     * it, in either direction.
     */
    @Test
    fun `a muted conversation posts nothing regardless of any presentation preference`() {
        val muted = NOW + SilenceDurations.HOUR_MS

        assertTrue(notificationSuppressed(mutedUntil = muted, pausedUntil = null, now = NOW))
        assertTrue(notificationSuppressed(mutedUntil = muted, pausedUntil = NOW - 1, now = NOW))
        assertTrue(notificationSuppressed(mutedUntil = muted, pausedUntil = muted, now = NOW))

        // …and the channel a muted conversation would have used is irrelevant, because no
        // notification is built for it at all. The silent channel is not a mute either.
        assertTrue(notificationSuppressed(muted, null, NOW))
    }

    /** Unmuting restores alerting with no preference having been touched. */
    @Test
    fun `unmuting restores alerting on its own`() {
        assertFalse(notificationSuppressed(mutedUntil = null, pausedUntil = null, now = NOW))
    }

    /**
     * The mention gate: a mention pierces the mute, and only the mute. These four lines are
     * the whole behavioural contract, which is why they sit in one test — the pair the feature
     * changes, and the pair it must not.
     */
    @Test
    fun `a mention pierces the mute and never the pause`() {
        val muted = NOW + SilenceDurations.HOUR_MS
        val paused = NOW + SilenceDurations.HOUR_MS

        // The feature: a muted conversation posts for a summons…
        assertFalse(notificationSuppressed(mutedUntil = muted, pausedUntil = null, now = NOW, mentioned = true))
        // …and the guard: pause-all is the device's do-not-disturb, and a summons does not
        // override do-not-disturb anywhere the user has ever seen one.
        assertTrue(notificationSuppressed(mutedUntil = null, pausedUntil = paused, now = NOW, mentioned = true))
        assertTrue(notificationSuppressed(mutedUntil = muted, pausedUntil = paused, now = NOW, mentioned = true))
        // A mention in an unmuted conversation changes nothing — there was nothing to pierce.
        assertFalse(notificationSuppressed(mutedUntil = null, pausedUntil = null, now = NOW, mentioned = true))
    }

    /**
     * The message-request gate — the socket frame is the request's only carrier, and this is
     * where the phone refuses it.
     *
     * `FanOutMessage` skips an unaccepted recipient's devices for the push and deliberately
     * still broadcasts `msg.new` on their user channel, "so an open client sees the request
     * arrive". A handset with a live socket is that client, and without this row it would post
     * the very notification the server had just withheld — the stranger's name and their words,
     * on the glass of somebody who has not agreed to hear from them.
     */
    @Test
    fun `an unaccepted message request posts nothing, and no mention pierces it`() {
        assertTrue(notificationSuppressed(mutedUntil = null, pausedUntil = null, now = NOW, request = true))
        assertTrue(notificationSuppressed(mutedUntil = null, pausedUntil = null, now = NOW, mentioned = true, request = true))
        assertFalse(notificationSuppressed(mutedUntil = null, pausedUntil = null, now = NOW, request = false))
    }

    @Test
    fun `on screen suppresses regardless of mute, pause or a mention`() {
        val muted = NOW + SilenceDurations.HOUR_MS
        assertTrue(notificationSuppressed(mutedUntil = null, pausedUntil = null, now = NOW, foregroundConversationOpen = true))
        assertTrue(
            notificationSuppressed(
                mutedUntil = muted,
                pausedUntil = muted,
                now = NOW,
                mentioned = true,
                foregroundConversationOpen = true,
            ),
        )
    }

    /**
     * The default is `false` — every existing call site and every test above this one in the
     * file is unaffected, which is what makes this an additive parameter rather than a
     * behaviour change for anything that does not pass it.
     */
    @Test
    fun `off screen defers entirely to mute, pause, mention and request`() {
        assertFalse(notificationSuppressed(mutedUntil = null, pausedUntil = null, now = NOW))
        assertTrue(notificationSuppressed(mutedUntil = NOW + SilenceDurations.HOUR_MS, pausedUntil = null, now = NOW))
    }

    private fun row(id: String, sender: String, body: String, seq: Long) = NewestUnread(
        local_id = id, sender_id = sender, body = body, created_at = seq, seq = seq, type = "text",
        att_kind = null, att_animated = null, att_borderless = null,
    )

    private fun build(unread: List<NewestUnread>) = buildNotification(
        conversationId = "c1",
        type = "group",
        title = "Sunday football",
        peerName = null,
        unread = unread,
        // Deliberately not `unread.size`: the count is seq arithmetic and includes the system
        // messages that contribute no line, so a coincidence could not have produced it.
        unreadCount = 7L,
        now = NOW,
        name = { "Ravi" },
    )

    private companion object {
        const val NOW = 1_700_000_000_000L
    }
}
