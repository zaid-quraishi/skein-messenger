package chat.skein.ui

import androidx.compose.ui.graphics.Color
import chat.skein.data.AttachmentState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * What a bubble offers and how it draws, as values: Edit through [selectionActions],
 * [frameless] and [bubbleContentColor].
 */
class BubbleMenuTest {

    @Test
    fun `Edit is never offered on a frameless (borderless) media message`() {
        val bubble = bubble(type = "media", attachment = attachment(borderless = true))
        assertFalse(bubble.editable(), "EditMessage.php 404s a borderless target — offering Edit here can only fail")
    }

    @Test
    fun `Edit is offered on an ordinary framed photo`() {
        val bubble = bubble(type = "media", attachment = attachment(borderless = false))
        assertTrue(bubble.editable())
    }

    @Test
    fun `Edit is still refused on the ordinary NEVER_EDITABLE types`() {
        assertFalse(bubble(type = "voice").editable())
        assertFalse(bubble(type = "sticker").editable())
    }

    @Test
    fun `Edit is offered on plain text, unaffected by this change`() {
        assertTrue(bubble(type = "text").editable())
    }

    private fun Bubble.editable() = selectionActions(listOf(this), isGroup = false, canPin = false, pinnedIds = emptySet()).edit

    @Test
    fun `a media bubble with a borderless attachment is frameless`() {
        assertTrue(frameless(bubble(type = "media", attachment = attachment(borderless = true))))
    }

    @Test
    fun `a framed photo is not frameless`() {
        assertFalse(frameless(bubble(type = "media", attachment = attachment(borderless = false))))
    }

    @Test
    fun `a catalog sticker is frameless, as it always was`() {
        assertTrue(
            frameless(bubble(type = "sticker", sticker = BubbleSticker(stickerId = "stk-1", width = 100, height = 100, emoji = "😀"))),
        )
    }

    @Test
    fun `a deleted bubble is never frameless, whatever it once carried`() {
        assertFalse(frameless(bubble(type = "media", attachment = attachment(borderless = true), deleted = true)))
    }

    @Test
    fun `a frameless bubble draws its meta in its own side's meta colour, for the pill it sits in`() {
        val colors = SkeinBubbleColors.Dark
        val frameless = bubble(type = "media", attachment = attachment(borderless = true))
        assertEquals(colors.mineMeta, bubbleContentColor(frameless, colors))
        val sticker = bubble(type = "sticker", sticker = BubbleSticker(stickerId = "s", width = 1, height = 1, emoji = null))
        assertEquals(colors.mineMeta, bubbleContentColor(sticker, colors))
        assertEquals(colors.theirsMeta, bubbleContentColor(sticker.copy(mine = false), colors))
    }

    @Test
    fun `a framed bubble draws in its fill's own token colour, mine and theirs`() {
        val colors = SkeinBubbleColors.Dark
        val photo = bubble(type = "media", attachment = attachment(borderless = false))
        assertEquals(Color(0xFFECEEF5), bubbleContentColor(photo, colors), "onMine = #ECEEF5")
        assertEquals(colors.onTheirs, bubbleContentColor(photo.copy(mine = false), colors))
        assertEquals(colors.onMine, bubbleContentColor(bubble(type = "text"), colors))
        assertEquals(SkeinBubbleColors.Light.onMine, bubbleContentColor(bubble(type = "text"), SkeinBubbleColors.Light))
    }

    // --- fixtures --------------------------------------------------------------------------

    private fun bubble(type: String, attachment: BubbleAttachment? = null, sticker: BubbleSticker? = null, deleted: Boolean = false) =
        Bubble(
            localId = "local-1",
            serverId = "srv-1",
            body = null,
            mine = true,
            seq = 1,
            type = type,
            sendState = SendState.Sent,
            tick = Tick.Sent,
            createdAt = 0,
            edited = false,
            deleted = deleted,
            system = false,
            senderId = "me",
            senderName = null,
            systemText = null,
            attachment = attachment,
            sticker = sticker,
        )

    private fun attachment(borderless: Boolean) = BubbleAttachment(
        serverId = "att-1",
        kind = "image",
        mime = "image/png",
        size = 1_000,
        width = 300,
        height = 300,
        durationMs = null,
        blurhash = null,
        state = AttachmentState.HELD,
        localPath = "/tmp/att-1",
        thumbPath = "/tmp/att-1-thumb",
        borderless = borderless,
    )
}
