package chat.skein.ui

import chat.skein.data.SystemEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The system-message and preview renderers.
 *
 * Every fixture is literal JSON, exactly as the server writes it, rather than an encoded
 * [SystemEvent]: `SkeinJson` sets `explicitNulls = false`, so an encoded fixture would never
 * contain the absences this renderer must tolerate — and `t` really is omitted on the wire for
 * an operation with no targets.
 */
class EventTextTest {

    private val names = mapOf("7" to "Ravi", "42" to "Asha", "55" to "Priya", "61" to "Sam", "9" to "Kai")

    private fun render(body: String) = systemEventText(body) { names[it] }

    /** Each of the eight kinds maps to its expected string with names substituted. */
    @Test
    fun `every kind renders with names resolved`() {
        assertEquals("""Ravi created "Sunday football"""", render("""{"k":"group_created","a":7,"v":"Sunday football"}"""))
        assertEquals("Ravi added Asha", render("""{"k":"member_added","a":7,"t":[42]}"""))
        assertEquals("Ravi removed Priya", render("""{"k":"member_removed","a":7,"t":[55]}"""))
        assertEquals("Asha left", render("""{"k":"member_left","a":42}"""))
        assertEquals("Ravi made Asha an admin", render("""{"k":"member_promoted","a":7,"t":[42],"r":"admin"}"""))
        assertEquals("Ravi removed Asha as an admin", render("""{"k":"member_demoted","a":7,"t":[42],"r":"member"}"""))
        assertEquals("""Ravi changed the name to "Sunday football ⚽"""", render("""{"k":"title_changed","a":7,"v":"Sunday football ⚽"}"""))
        assertEquals("Ravi changed the group photo", render("""{"k":"avatar_changed","a":7}"""))
    }

    @Test
    fun `timer changes render their duration, and off renders off`() {
        assertEquals(
            "Ravi set messages to disappear after 24 hours",
            render("""{"k":"timer_changed","a":7,"v":"86400"}"""),
        )
        assertEquals(
            "Ravi set messages to disappear after 7 days",
            render("""{"k":"timer_changed","a":7,"v":"604800"}"""),
        )
        assertEquals(
            "Ravi set messages to disappear after 90 days",
            render("""{"k":"timer_changed","a":7,"v":"7776000"}"""),
        )
        assertEquals("Ravi turned off disappearing messages", render("""{"k":"timer_changed","a":7,"v":""}"""))
        assertEquals("Ravi turned on disappearing messages", render("""{"k":"timer_changed","a":7,"v":"soon"}"""))
        assertEquals(
            "Ravi set messages to disappear after 1 minute",
            render("""{"k":"timer_changed","a":7,"v":"45"}"""),
        )
    }

    /**
     * `member_joined` names the JOINER and nobody else — the actor IS the whole event, for
     * `member_left`'s reason at the opposite door: nobody added them, so there is no target to
     * name and a null actor would describe an operation that cannot exist.
     */
    @Test
    fun `an arrival through an invite link names the joiner`() {
        assertEquals("Asha joined via invite link", render("""{"k":"member_joined","a":42}"""))
        assertEquals(
            "Someone joined via invite link",
            systemEventText("""{"k":"member_joined","a":998}""") { null },
            "an unsynced profile still says what happened",
        )
        assertEquals(
            EVENT_PLACEHOLDER,
            render("""{"k":"member_joined"}"""),
            "no joiner is no sentence, on `member_left`'s rule",
        )
    }

    /**
     * `description_changed` carries no `v`, on `avatar_changed`'s precedent: the text is
     * fetched with the roster rather than replayed out of history, so there is nothing for
     * this line to quote and nothing a renamed group can make it lie about.
     */
    @Test
    fun `a description change says so and quotes nothing`() {
        val rendered = render("""{"k":"description_changed","a":7}""")
        assertEquals("Ravi changed the group description", rendered)
        assertEquals(
            rendered,
            render("""{"k":"description_changed","a":7,"v":"we meet at six"}"""),
            "a `v` this kind must never carry cannot reach the line even if one arrives",
        )
    }

    /**
     * `permissions_changed` carries `"<setting>=on|off"` — machine-readable, worded HERE, on
     * `timer_changed`'s discipline. Both settings and both directions, because the two
     * sentences per setting are the entire payload and a transposed pair reads as its own
     * opposite while still passing any "renders something" assertion.
     */
    @Test
    fun `both permissions render both ways round`() {
        assertEquals(
            "Ravi allowed all members to send messages",
            render("""{"k":"permissions_changed","a":7,"v":"members_can_send=on"}"""),
        )
        assertEquals(
            "Ravi allowed only admins to send messages",
            render("""{"k":"permissions_changed","a":7,"v":"members_can_send=off"}"""),
        )
        assertEquals(
            "Ravi allowed all members to edit group info",
            render("""{"k":"permissions_changed","a":7,"v":"members_can_edit_info=on"}"""),
        )
        assertEquals(
            "Ravi allowed only admins to edit group info",
            render("""{"k":"permissions_changed","a":7,"v":"members_can_edit_info=off"}"""),
        )
    }

    @Test
    fun `an unrecognised setting degrades to the neutral sentence`() {
        val neutral = "Ravi changed the group settings"
        assertEquals(neutral, render("""{"k":"permissions_changed","a":7,"v":"members_can_pin=on"}"""))
        assertEquals(neutral, render("""{"k":"permissions_changed","a":7,"v":"no equals sign at all"}"""))
        assertEquals(neutral, render("""{"k":"permissions_changed","a":7,"v":""}"""))
        assertEquals(neutral, render("""{"k":"permissions_changed","a":7}"""), "and an absent `v` is not a crash")
        assertEquals(
            "Someone changed the group settings",
            systemEventText("""{"k":"permissions_changed","a":998,"v":"members_can_archive=x"}""") { null },
            "an unreadable half on each side of the `=` still leaves a true sentence",
        )
    }

    /**
     * The right-hand side is read as an exact token: only `on` is on, so a value truncated or
     * damaged in transit falls to the off-wording rather than throwing or reaching the
     * placeholder. Pinned because it is a degradation path and not a state — the server mints
     * exactly `on` or `off` — and because a later reader would otherwise have to guess whether
     * the asymmetry with `timer_changed` (which degrades to its ON wording) is intended.
     */
    @Test
    fun `a known setting with an unreadable value still renders that setting's line`() {
        assertEquals(
            "Ravi allowed only admins to send messages",
            render("""{"k":"permissions_changed","a":7,"v":"members_can_send"}"""),
        )
    }

    @Test
    fun `an unknown kind renders the neutral placeholder`() {
        val rendered = render("""{"k":"member_approved","a":7,"t":[42]}""")
        assertEquals(EVENT_PLACEHOLDER, rendered)
        assertTrue(!rendered.contains("{"), "never the raw descriptor")
        assertTrue(!rendered.contains("member_approved"), "never the wire constant either")
    }

    @Test
    fun `a malformed body renders the placeholder rather than throwing`() {
        assertEquals(EVENT_PLACEHOLDER, render("not json at all {{{"))
        assertEquals(EVENT_PLACEHOLDER, render("""{"a":7}"""))
        assertEquals(EVENT_PLACEHOLDER, systemEventText(null) { null })
    }

    /**
     * `a == null` means the SERVER acted — succession. The wording must stay neutral: there is
     * no promoter, and naming one would put words in a departed admin's mouth.
     */
    @Test
    fun `a server-acted promotion is worded without an actor`() {
        assertEquals("Asha is now an admin", render("""{"k":"member_promoted","a":null,"t":[42]}"""))
        assertEquals("Asha is no longer an admin", render("""{"k":"member_demoted","a":null,"t":[42]}"""))
    }

    /**
     * An unresolved profile degrades to a neutral word — the row still says what happened,
     * which is more than a blank row would.
     */
    @Test
    fun `an unknown user id degrades to a neutral name`() {
        assertEquals("Someone added someone", systemEventText("""{"k":"member_added","a":999,"t":[998]}""") { null })
        assertEquals("Someone is now an admin", systemEventText("""{"k":"member_promoted","a":null,"t":[998]}""") { null })
    }

    /**
     * One system message per operation, not per target — so the renderer, not the server, owns
     * "and N others".
     */
    @Test
    fun `multiple targets are listed and then collapsed`() {
        assertEquals("Ravi added Asha and Priya", render("""{"k":"member_added","a":7,"t":[42,55]}"""))
        assertEquals("Ravi added Asha, Priya and Sam", render("""{"k":"member_added","a":7,"t":[42,55,61]}"""))
        assertEquals("Ravi added Asha, Priya and 2 others", render("""{"k":"member_added","a":7,"t":[42,55,61,9]}"""))
    }

    /**
     * A known kind whose payload cannot say anything true falls back rather than rendering a
     * sentence with a hole in it.
     */
    @Test
    fun `a known kind missing what it needs falls back to the placeholder`() {
        assertEquals(EVENT_PLACEHOLDER, render("""{"k":"member_added","a":7}"""))
        assertEquals(EVENT_PLACEHOLDER, render("""{"k":"member_left"}"""))
        assertEquals("Ravi created the group", render("""{"k":"group_created","a":7}"""), "no title is still a sentence")
    }

    // --- the chat-list preview markers ----------------------------------------

    /** `last_message_preview` is a marker namespace, not text. */
    @Test
    fun `every preview marker renders as neutral text`() {
        assertEquals("This message was deleted", previewText("\u0001deleted"))
        assertEquals("Voice message", previewText("\u0001voice"))
        assertEquals("Group created", previewText("\u0001group_created"))
        assertEquals("Member added", previewText("\u0001member_added"))
        assertEquals("Member removed", previewText("\u0001member_removed"))
        assertEquals("Member left", previewText("\u0001member_left"))
        assertEquals("New admin", previewText("\u0001member_promoted"))
        assertEquals("Admin removed", previewText("\u0001member_demoted"))
        assertEquals("Group name changed", previewText("\u0001title_changed"))
        assertEquals("Group photo changed", previewText("\u0001avatar_changed"))
        assertEquals("Disappearing messages changed", previewText("\u0001timer_changed"))
        assertEquals("Member joined", previewText("\u0001member_joined"))
        assertEquals("Group description changed", previewText("\u0001description_changed"))
        assertEquals("Group settings changed", previewText("\u0001permissions_changed"))
    }

    @Test
    fun `an unknown marker renders the placeholder and never the control character`() {
        val rendered = previewText("\u0001member_approved")
        assertEquals(EVENT_PLACEHOLDER, rendered)
        assertTrue(!rendered.orEmpty().contains('\u0001'))
    }

    /** Ordinary text passes through untouched. */
    @Test
    fun `ordinary previews are untouched`() {
        assertEquals("see you at six", previewText("see you at six"))
        assertEquals(null, previewText(null))
        assertEquals("deleted", previewText("deleted"), "the word alone is not the marker")
    }

    @Test
    fun `the gif marker reads GIF, alone and with a caption, and an unknown marker still reads the placeholder`() {
        assertEquals("GIF", previewText("gif"))
        assertEquals("GIF · a clip", previewText("gif a clip"))
        assertEquals(EVENT_PLACEHOLDER, previewText("some_future_kind"))
    }

    @Test
    fun `mediaKindLabel with animated and borderless flags follows the server's precedence`() {
        assertEquals("Photo", mediaKindLabel("image", animated = false, borderless = false))
        assertEquals("GIF", mediaKindLabel("image", animated = true, borderless = false))
        assertEquals("Sticker", mediaKindLabel("image", animated = false, borderless = true))
        assertEquals("Sticker", mediaKindLabel("image", animated = true, borderless = true), "borderless wins over animated")
        assertEquals("Video", mediaKindLabel("video", animated = false, borderless = false))
    }

    @Test
    fun `a quoted GIF or sticker names itself, not its bare kind`() {
        fun quote(kind: String?, animated: Boolean, borderless: Boolean) = BubbleQuote(
            messageId = "m1", senderId = "u1", senderName = null, body = null, type = "media",
            deleted = false, attachmentKind = kind, attachmentAnimated = animated, attachmentBorderless = borderless,
        )

        assertEquals("Photo", quoteText(quote("image", animated = false, borderless = false)))
        assertEquals("GIF", quoteText(quote("image", animated = true, borderless = false)))
        assertEquals("Sticker", quoteText(quote("image", animated = false, borderless = true)))
        // An old row with no flags at all defaults both to false and reads its bare kind,
        // exactly as it always has.
        assertEquals("Photo", quoteText(quote("image", animated = false, borderless = false)))
    }

    @Test
    fun `a quoted pack sticker, location or contact names itself, and a poll quotes its question`() {
        fun quote(type: String, body: String? = null) = BubbleQuote(
            messageId = "m1",
            senderId = "u1",
            senderName = null,
            body = body,
            type = type,
            deleted = false,
            attachmentKind = null,
        )

        assertEquals(previewText("\u0001sticker"), quoteText(quote("sticker")))
        assertEquals(previewText("\u0001location"), quoteText(quote("location")))
        assertEquals(previewText("\u0001contact"), quoteText(quote("contact")))
        assertEquals("Where to?", quoteText(quote("poll", body = "Where to?")))
        assertEquals(QUOTE_UNAVAILABLE, quoteText(quote("text")), "a text with no body is still the unavailable parent")
    }

    /**
     * A caption rides beside the marker on a quote exactly as it does on the chat-list preview
     * — the server's own grammar, reused (`quoteText`'s own docblock).
     */
    @Test
    fun `a quoted GIF with a caption reads GIF and the caption together`() {
        val quote = BubbleQuote(
            messageId = "m1", senderId = "u1", senderName = null, body = "dinner", type = "media",
            deleted = false, attachmentKind = "image", attachmentAnimated = true, attachmentBorderless = false,
        )
        assertEquals("GIF · dinner", quoteText(quote))
    }

    /**
     * The vocabulary and this file must not drift apart. A ninth kind added to
     * [SystemEvent.KINDS] without its own preview string and its own transcript line falls
     * back to the placeholder, which is correct for an OLD client and wrong for this one.
     */
    @Test
    fun `every known kind has both a transcript line and a preview string`() {
        SystemEvent.KINDS.forEach { kind ->
            assertTrue(previewText("\u0001$kind") != EVENT_PLACEHOLDER, "$kind needs its own preview string")
            assertTrue(
                systemEventText("""{"k":"$kind","a":7,"t":[42],"v":"x"}""") { names[it] } != EVENT_PLACEHOLDER,
                "$kind needs its own transcript line",
            )
        }
    }
}
