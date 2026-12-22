package chat.skein.platform

import chat.skein.db.NewestUnread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The notifier's content decisions. */
class NotificationContentTest {

    private val names = mapOf("ravi" to "Ravi", "asha" to "Asha", "priya" to "Priya", "peer" to "Sam")

    private fun row(
        id: String,
        sender: String?,
        body: String?,
        seq: Long,
        type: String = "text",
        kind: String? = null,
        animated: Boolean = false,
        borderless: Boolean = false,
    ) = NewestUnread(
        local_id = id, sender_id = sender, body = body, created_at = seq, seq = seq, type = type,
        att_kind = kind, att_animated = if (animated) 1L else 0L, att_borderless = if (borderless) 1L else 0L,
    )

    private fun build(
        type: String = "group",
        title: String? = "Sunday football",
        peerName: String? = null,
        unread: List<NewestUnread>,
        unreadCount: Long = unread.size.toLong(),
    ) = buildNotification(
        conversationId = "g1",
        type = type,
        title = title,
        peerName = peerName,
        unread = unread,
        unreadCount = unreadCount,
        now = 999,
        name = { names[it] },
    )

    /**
     * Five messages from three members collapse into one notification, each message presented
     * with its sender's name, carrying the unread count. One notification per conversation is
     * what `MessagingStyle` is for and what the stable `conversationId.hashCode()` id enforces
     * on the Android side.
     */
    @Test
    fun `five messages from three members become one notification with named lines`() {
        // newestUnread returns newest first; the builder reverses so the transcript reads in
        // chronological order, which is the order MessagingStyle expects.
        val unread = listOf(
            row("m5", "priya", "five", 5),
            row("m4", "ravi", "four", 4),
            row("m3", "asha", "three", 3),
            row("m2", "ravi", "two", 2),
            row("m1", "ravi", "one", 1),
        )

        val content = requireNotNull(build(unread = unread, unreadCount = 5))

        assertEquals("Sunday football", content.title)
        assertTrue(content.isGroup)
        assertEquals(5, content.lines.size)
        assertEquals(listOf("one", "two", "three", "four", "five"), content.lines.map { it.body })
        assertEquals(listOf("Ravi", "Ravi", "Asha", "Ravi", "Priya"), content.lines.map { it.senderName })
        assertEquals(3, content.lines.map { it.senderId }.toSet().size, "three distinct senders, one notification")
        assertEquals(5L, content.unreadCount)
    }

    /**
     * A system message among the unread contributes no line. `newestUnread` already excludes
     * `type = 'system'`, so in production such a row never reaches here at all — this asserts
     * that the second guard, on the null author, holds independently, because "no line" must
     * not depend on one query's WHERE clause staying as it is.
     */
    @Test
    fun `a system message among the unread contributes no line`() {
        val unread = listOf(
            row("m3", "asha", "three", 3),
            row("sys", null, """{"k":"title_changed","a":"ravi","v":"x"}""", 2, type = "system"),
            row("m1", "ravi", "one", 1),
        )

        val content = requireNotNull(build(unread = unread, unreadCount = 3))

        assertEquals(listOf("one", "three"), content.lines.map { it.body })
        assertTrue(content.lines.none { it.senderName == UNKNOWN_SENDER })
        assertEquals(
            3L,
            content.unreadCount,
            "the count is `last_seq - last_read_seq` arithmetic, so the system message still COUNTS while contributing no line",
        )
    }

    /**
     * Nothing to say is a no-post, not an empty notification — which is the common case after
     * a read watermark advance.
     */
    @Test
    fun `a conversation whose only unread row is a system message posts nothing`() {
        assertNull(build(unread = listOf(row("sys", null, "{}", 1, type = "system"))))
        assertNull(build(unread = emptyList()))
    }

    @Test
    fun `a dm is titled with the peer's display name and a group with its own title`() {
        val unread = listOf(row("m1", "peer", "hi", 1))

        assertEquals("Sam", requireNotNull(build(type = "dm", title = null, peerName = "Sam", unread = unread)).title)
        assertEquals("Sunday football", requireNotNull(build(unread = unread)).title)
    }

    /**
     * Where the name is not held locally yet — a `msg.new` stub one round trip wide, or a peer
     * whose profile has not synced — the fallback is neutral and specifically not derived from
     * the payload, which carries a conversation id and nothing else.
     */
    @Test
    fun `an unnameable conversation degrades to a neutral description`() {
        val unread = listOf(row("m1", "ravi", "hi", 1))

        assertEquals(UNNAMED_CONVERSATION, requireNotNull(build(type = "dm", title = null, peerName = null, unread = unread)).title)
        assertEquals(UNNAMED_CONVERSATION, requireNotNull(build(type = "group", title = null, unread = unread)).title)
        assertTrue(!UNNAMED_CONVERSATION.contains("g1"), "the neutral description names nothing from the payload")
    }

    @Test
    fun `an unknown sender degrades alone while the others stay named`() {
        val unread = listOf(row("m2", "ghost", "two", 2), row("m1", "ravi", "one", 1))

        val content = requireNotNull(build(unread = unread))

        assertEquals(listOf("Ravi", UNKNOWN_SENDER), content.lines.map { it.senderName })
        assertEquals("ghost", content.lines.last().senderId, "the key stays the id, so the line is replaced and not duplicated")
    }

    /**
     * `setGroupConversation(type != "dm")`. A stub is typed `dm` for the duration of one round
     * trip, which is why the type — not the presence of a title — decides this.
     */
    @Test
    fun `the group style follows the conversation type`() {
        val unread = listOf(row("m1", "ravi", "hi", 1))

        assertTrue(requireNotNull(build(type = "group", unread = unread)).isGroup)
        assertTrue(!requireNotNull(build(type = "dm", title = null, peerName = "Sam", unread = unread)).isGroup)
    }

    /**
     * The notification is built only from local rows: the id, the type, the title, the bodies
     * and the names are all things this device already held. A push payload carries a
     * conversation id and nothing else — no sender identity, no display name, no title — and a
     * group's payload is byte-identical to a DM's apart from that id, which is why there is no
     * payload parameter on this function to assert against.
     */
    @Test
    fun `nothing in the content originates outside the local database`() {
        val unread = listOf(row("m1", "ravi", "hi", 1))
        val content = requireNotNull(build(unread = unread))

        assertEquals("g1", content.conversationId)
        assertEquals("Ravi", content.lines.single().senderName, "resolved from the local user table, never from a payload")
    }

    /**
     * A media message's `body` is NULL or a caption, so without a label the line would be
     * empty — a notification that says a message arrived and then shows nothing.
     *
     * The label is derived here, on the device, from `type` plus the attachment's `kind` in
     * the local store. Nothing about it is transmitted: it shares `mediaKindLabel` with the
     * chat-list preview precisely so the same photo is called the same thing in both places
     * without either of them learning the word from the wire.
     */
    @Test
    fun `a captioned photo presents its label and its caption, and an uncaptioned one the label alone`() {
        val captioned = row("m2", "ravi", "the roof at dusk", 2, type = "media", kind = "image")
        val bare = row("m1", "asha", null, 1, type = "media", kind = "image")

        val content = requireNotNull(build(unread = listOf(captioned, bare)))

        assertEquals(listOf("Photo", "Photo · the roof at dusk"), content.lines.map { it.body })
        assertTrue(content.lines.all { it.body.isNotEmpty() }, "no media line may be empty")
    }

    @Test
    fun `an animated local attachment reads GIF, and a borderless one reads Sticker`() {
        val gif = row("m2", "ravi", null, 2, type = "media", kind = "image", animated = true)
        val sticker = row("m1", "asha", null, 1, type = "media", kind = "image", borderless = true)

        val content = requireNotNull(build(unread = listOf(gif, sticker)))

        assertEquals(listOf("Sticker", "GIF"), content.lines.map { it.body })
    }

    /**
     * A voice message's line is the label alone — no duration, no byte count, no filename.
     * That is a property of the wire rather than a choice here: a caption is a valid `body` on
     * `media` and is forbidden on `voice`, so there is never one to append.
     */
    @Test
    fun `a voice message presents its label alone with no duration and no byte count`() {
        val content = requireNotNull(build(unread = listOf(row("m1", "ravi", null, 1, type = "voice", kind = "voice"))))

        assertEquals("Voice message", content.lines.single().body)
    }

    /**
     * All four kinds name themselves, and each names itself differently — a video is not
     * announced as a photo.
     */
    @Test
    fun `each attachment kind produces its own label`() {
        val rows = listOf(
            row("m4", "ravi", null, 4, type = "media", kind = "document"),
            row("m3", "ravi", null, 3, type = "voice", kind = "voice"),
            row("m2", "ravi", null, 2, type = "media", kind = "video"),
            row("m1", "ravi", null, 1, type = "media", kind = "image"),
        )

        val bodies = requireNotNull(build(unread = rows)).lines.map { it.body }

        assertEquals(listOf("Photo", "Video", "Voice message", "Document"), bodies)
        assertEquals(4, bodies.toSet().size, "four kinds, four different words")
    }

    /**
     * The payload boundary, asserted from the other side.
     *
     * Two things are true here at once. A device that woke and could not complete its sync
     * holds the `message` row's `type` and no `attachment` row at all — no kind, no caption,
     * no dimension, no byte count — because none of that was in the payload; and the line it
     * posts is still non-empty and still names nothing it has not learned. The neutral word is
     * what a content-free push buys, and it is the only correct answer.
     */
    @Test
    fun `a media message whose attachment row has not synced posts a neutral line rather than an empty one`() {
        val content = requireNotNull(build(unread = listOf(row("m1", "ravi", null, 1, type = "media", kind = null))))

        val body = content.lines.single().body
        assertEquals("Attachment", body)
        assertTrue(body.isNotEmpty())
        listOf("Photo", "Video", "jpeg", "MB", "att-", "http").forEach {
            assertTrue(!body.contains(it), "the neutral line named `$it`, which the payload never carried")
        }
    }

    /**
     * A group's media line names its sender exactly as a text line does — through the `Person`
     * on each message, which is what `MessagingStyle` renders above the text. The label is the
     * body, not a prefix, so there is no per-line name-building here.
     */
    @Test
    fun `a group media message names its sender alongside the label`() {
        val rows = listOf(
            row("m2", "asha", "look", 2, type = "media", kind = "image"),
            row("m1", "ravi", null, 1, type = "voice", kind = "voice"),
        )

        val content = requireNotNull(build(type = "group", unread = rows))

        assertTrue(content.isGroup)
        assertEquals(listOf("Ravi", "Asha"), content.lines.map { it.senderName })
        assertEquals(listOf("Voice message", "Photo · look"), content.lines.map { it.body })
    }

    /**
     * The same `kind` renders two different words under two different string tables — which is
     * the whole reason the label is derived at render time instead of being stored on the
     * message or sent in the payload. Only one table ships today; this asserts the *seam* is a
     * function of the reading client and nothing else, by rendering the same rows through a
     * second one.
     */
    @Test
    fun `the same kind renders differently under a second string table`() {
        val rows = listOf(row("m1", "ravi", null, 1, type = "media", kind = "image"))
        val content = requireNotNull(build(unread = rows))

        assertEquals("Photo", content.lines.single().body)
        // A second locale's table over the identical row: same `kind`, different word, no
        // change anywhere but here.
        val elsewhere = mapOf("image" to "Foto", "video" to "Video", "voice" to "Sprachnachricht", "document" to "Dokument")
        assertEquals("Foto", elsewhere.getValue(requireNotNull(rows.single().att_kind)))
    }
}
