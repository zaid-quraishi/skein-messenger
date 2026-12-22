package chat.skein.data

import chat.skein.media.gifFrameCount
import chat.skein.ui.EVENT_PLACEHOLDER
import chat.skein.ui.previewText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The chat-list preview for an attachment, on both sides of the round trip.
 *
 * Two things are being asserted and they are easy to conflate. The first is that
 * [Preview.marker] produces the server's bytes — `Preview::forKind`'s grammar, not an invented
 * one — so the optimistic row written at compose time and the authoritative one that replaces
 * it a round trip later are the same string and the chat list does not visibly rewrite itself.
 * The second is that [previewText] turns those bytes into English at render time, which is what
 * makes localisation possible later without a migration and what stops a control character
 * reaching the screen.
 */
class MediaPreviewTest {

    private val marker = Char(1).toString()

    /**
     * The grammar, byte for byte: the kind's marker, one space, the caption. A reader takes
     * the token up to the first space as the marker and everything after it as the caption —
     * which is `Preview::forKind`'s own rule, reproduced rather than invented.
     */
    @Test
    fun `a captioned image previews as its marker plus the caption`() {
        assertEquals("${marker}image the roof at dusk", Preview.marker("image", "the roof at dusk"))
        assertEquals("Photo · the roof at dusk", previewText(Preview.marker("image", "the roof at dusk")))
    }

    /**
     * The 120-character rule is the *stored* preview's, applied to the composed value, so a
     * caption long enough to overflow is cut and the marker is never the thing that gets cut.
     */
    @Test
    fun `a very long caption is truncated under the 120-character rule with the marker intact`() {
        val preview = requireNotNull(Preview.marker("image", "x".repeat(400)))

        // 120 = one marker + "image" + one space + 113 of the caption. The budget is the
        // composed value's, so the caption is what pays for the marker in front of it.
        assertEquals(120, preview.length)
        assertTrue(preview.startsWith("${marker}image "))
        assertEquals("Photo · " + "x".repeat(113), previewText(preview))
    }

    /**
     * A newline in a caption collapses to a space: a chat-list row is one line, and the
     * collapse must not disturb the marker sitting in front of it.
     */
    @Test
    fun `a caption's line breaks collapse without disturbing the marker`() {
        val preview = requireNotNull(Preview.marker("image", "two\nlines"))

        assertEquals("${marker}image two lines", preview)
        assertEquals("Photo · two lines", previewText(preview))
    }

    /**
     * A voice note previews as its marker alone. There is never a caption to append: a caption
     * is a valid `body` on `media` and is forbidden on `voice`, which is enforced at the send
     * call rather than trusted here.
     */
    @Test
    fun `a voice note previews as its marker alone`() {
        assertEquals("${marker}voice", Preview.marker("voice"))
        assertEquals("Voice message", previewText(Preview.marker("voice")))
        assertEquals(Preview.marker("voice"), "${marker}voice")
    }

    /**
     * A document's preview carries nothing derived from the attachment: no byte count, no
     * dimension, no duration, no identifier, no storage location, no filename. The marker is
     * byte-identical for every document ever sent, whatever the sending client's locale.
     */
    @Test
    fun `a document preview carries no size, no identifier and no filename`() {
        val preview = requireNotNull(Preview.marker("document"))

        assertEquals("${marker}document", preview)
        assertEquals("Document", previewText(preview))
        assertEquals(preview, Preview.marker("document"), "byte-identical for every document")
        listOf("KB", "MB", "pdf", "att-", "/", ".", "0", "9").forEach {
            assertTrue(!preview.contains(it), "the document preview leaked `$it`")
        }
    }

    /** Each kind is distinguishable in the chat list without reading a single message. */
    @Test
    fun `the four kinds preview as four different words`() {
        val rendered = listOf("image", "video", "voice", "document").map { previewText(Preview.marker(it)) }

        assertEquals(listOf("Photo", "Video", "Voice message", "Document"), rendered)
    }

    /**
     * Deleting a media message replaces the whole preview with the deletion marker — the
     * server's `Preview::DELETED` — rather than leaving the kind behind. A tombstone that
     * still said "Photo" in the chat list would be the one place a deleted photograph remained
     * visible.
     */
    @Test
    fun `a deleted media message previews as the deletion marker`() {
        assertEquals("This message was deleted", previewText("${marker}deleted"))
    }

    /**
     * The local pending preview and the server's authoritative one are the same string, which
     * is the property that keeps the row from flickering between compose and ack.
     *
     * The right-hand sides below are `Preview::forKind($kind, $caption)`'s output transcribed
     * from its own grammar — the marker, a single space, the caption — and the PHP side is
     * asserted against the same grammar in the server's suite. What this test defends is that
     * the *client* has not drifted from it: a separator changed here, or a marker renamed,
     * would show up as a chat-list row rewriting itself one round trip after every send.
     */
    @Test
    fun `the local pending preview is byte-identical to the server's for the same message`() {
        assertEquals("${marker}image", Preview.marker("image", null))
        assertEquals("${marker}image", Preview.marker("image", ""))
        assertEquals("${marker}video a clip", Preview.marker("video", "a clip"))
        assertEquals("${marker}voice", Preview.marker("voice", null))
        assertEquals("${marker}document", Preview.marker("document", null))
    }

    @Test
    fun `an animated attachment previews as gif, and a borderless one as sticker, regardless of the kind`() {
        assertEquals("${marker}gif", Preview.marker("image", null, animated = true))
        assertEquals("GIF", previewText(Preview.marker("image", null, animated = true)))
        assertEquals("${marker}gif a caption", Preview.marker("image", "a caption", animated = true))
        assertEquals("GIF · a caption", previewText(Preview.marker("image", "a caption", animated = true)))

        assertEquals("${marker}sticker", Preview.marker("image", null, borderless = true))
        assertEquals("🩵 Sticker", previewText(Preview.marker("image", null, borderless = true)))

        // Borderless wins even over animated — an animated sticker is still "Sticker", not
        // "GIF".
        assertEquals("${marker}sticker", Preview.marker("image", null, animated = true, borderless = true))
    }

    @Test
    fun `a one-frame GIF, frame-counted off its real bytes, previews as its bare kind and not gif`() {
        val oneFrameGif = byteArrayOf(*"GIF89a".toByteArray(Charsets.US_ASCII), 1, 0, 1, 0, 0, 0, 0) +
            byteArrayOf(0x2C, 0, 0, 0, 0, 1, 0, 1, 0, 0, 2, 1, 1, 0) + byteArrayOf(0x3B)
        val realFrameCount = gifFrameCount(oneFrameGif)
        assertEquals(1, realFrameCount, "fixture sanity check — this test proves nothing if the fixture itself is not one frame")

        val animated = realFrameCount >= 2
        assertEquals("${marker}image", Preview.marker("image", null, animated = animated))
        assertEquals("Photo", previewText(Preview.marker("image", null, animated = animated)))
    }

    @Test
    fun `an unknown kind marker degrades to the neutral placeholder and drops its caption`() {
        assertEquals(EVENT_PLACEHOLDER, previewText("${marker}hologram"))
        assertEquals(EVENT_PLACEHOLDER, previewText("${marker}hologram a caption"))
    }

    @Test
    fun `a plain text preview passes through unchanged`() {
        assertEquals("[photo]", previewText("[photo]"))
        assertEquals("image the roof", previewText("image the roof"))
        assertNull(previewText(null))
    }
}
