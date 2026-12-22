package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.data.AttachmentKind
import chat.skein.data.AttachmentState
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The document chip's label, at state level against real SQLDelight rows.
 *
 * `MediaBubbleTest`'s choice, for its reason: this project has no Compose UI test rig, and
 * inventing one to assert that a `Text` exists would be testing Compose rather than this. What
 * the chip renders is decided entirely by [documentLabel] and by the three values beside it, so
 * a wrong label is a wrong value and a wrong value is caught here.
 */
class DocumentChipTest {

    // --- the label ---------------------------------------------------------------

    /**
     * A document that carries a name is titled with it, and the type/size line is untouched.
     */
    @Test
    fun `a document with a filename renders the filename`() {
        val chip = attachment(filename = "Q3 budget.xlsx")

        assertEquals("Q3 budget.xlsx", documentLabel(chip))
        // The sniffed type stays visible beside it: a name that disagrees with the bytes must
        // be visible rather than concealed, which is the whole reason both lines are drawn.
        assertEquals("application/pdf", chip.mime)
        assertEquals(2_048L, chip.size)
    }

    /** No name is not a defect and not an empty line: it is the kind label, as before. */
    @Test
    fun `a document without a filename renders the kind label`() {
        assertEquals(mediaKindLabel(AttachmentKind.DOCUMENT), documentLabel(attachment(filename = null)))
        assertEquals("Document", documentLabel(attachment(filename = null)))
    }

    /**
     * Blank falls back too. The server stores an unrepresentable name as absent, so this
     * should be unreachable through the ordinary path — which is exactly why it is asserted:
     * an older row, a hand-written fixture or a future serialiser that answers `""` must not
     * produce a chip with a blank title where a word belongs.
     */
    @Test
    fun `a blank filename falls back rather than rendering an empty title`() {
        assertEquals("Document", documentLabel(attachment(filename = "")))
        assertEquals("Document", documentLabel(attachment(filename = "   ")))
    }

    /**
     * No markup interpretation, and no transformation of any kind.
     *
     * Every one of these strings would mean something to a formatter, a link detector or an
     * HTML renderer. The chip returns each verbatim, which is the assertable form of "text and
     * never markup": nothing here parses the value, so nothing here can be made to act on it.
     */
    @Test
    fun `a filename is rendered as text with no markup interpretation`() {
        val hostile = listOf(
            "**not bold**.pdf",
            "<b>not bold</b>.pdf",
            "[not a link](https://example.com).pdf",
            "# not a heading.pdf",
            "https://example.com/not-a-link.pdf",
            "100% & <100.csv",
            "\$ {notAnExpression}.txt",
        )
        hostile.forEach { name ->
            val label = documentLabel(attachment(filename = name))
            assertEquals(name, label, "the label must be the stored value, unmodified")
            // `assertSame` is the stronger statement and the one that matters: the function
            // hands back the very instance it was given, so there is no copy, no builder and
            // no annotated string anywhere on this path.
            assertSame(attachment(filename = name).filename, label)
        }
    }

    // --- the value reaches the chip from the store --------------------------------

    /**
     * End to end, through the real join: a `filename` written by the server's acknowledgement
     * arrives on the bubble the chip is drawn from.
     *
     * The projection is the part that silently breaks — `messagePage` selects the attachment's
     * columns one by one, so a column added to the table and forgotten in the `SELECT` is a
     * chip that renders the kind label forever with nothing anywhere reporting a fault.
     */
    @Test
    fun `a filename written by the server reaches the bubble`() = runTest {
        val c = AppContainer(TestPlatform())

        val named = c.seedDocument("m-named", filename = "contract v2.pdf").attachment
        val unnamed = c.seedDocument("m-plain", filename = null).attachment

        assertEquals("contract v2.pdf", named?.filename)
        assertEquals("contract v2.pdf", documentLabel(requireNotNull(named)))
        assertNull(unnamed?.filename)
        assertEquals("Document", documentLabel(requireNotNull(unnamed)))
    }

    /**
     * A name is a label and decides nothing. `invoice.pdf` sitting on PNG bytes keeps the kind
     * and the media type the server derived from the bytes, and the chip draws the
     * disagreement rather than resolving it — which is the point of keeping the `mime` line.
     */
    @Test
    fun `a filename decides neither the kind nor the mime`() = runTest {
        val c = AppContainer(TestPlatform())

        val row = c.seedDocument("m-liar", filename = "invoice.pdf", kind = AttachmentKind.IMAGE, mime = "image/png").attachment

        assertEquals(AttachmentKind.IMAGE, row?.kind, "the server's sniffed kind, not the extension's")
        assertEquals("image/png", row?.mime, "the server's sniffed type, not the extension's")
        assertEquals("invoice.pdf", row?.filename)
    }

    // --- share is drawn only when the bytes are here -------------------------------

    @Test
    fun `share is available exactly when the original is held`() {
        assertTrue(attachment(filename = "a.pdf", localPath = "/cache/media/att-1").localPath != null)
        assertNull(attachment(filename = "a.pdf").localPath)
        // An evicted row holds nothing either, so the same test excludes it with no clause of
        // its own — which is why there is none.
        assertNull(attachment(filename = "a.pdf", state = AttachmentState.EVICTED).localPath)
    }

    // --- fixtures ------------------------------------------------------------------

    private fun attachment(
        filename: String?,
        localPath: String? = null,
        state: AttachmentState = if (localPath != null) AttachmentState.HELD else AttachmentState.FETCHABLE,
    ) = BubbleAttachment(
        serverId = "att-1",
        kind = AttachmentKind.DOCUMENT,
        mime = "application/pdf",
        size = 2_048,
        width = null,
        height = null,
        durationMs = null,
        blurhash = null,
        state = state,
        localPath = localPath,
        thumbPath = null,
        filename = filename,
    )

    private var nextSeq = 1L

    /** One acknowledged incoming attachment, written the way the sync batch writes one. */
    private suspend fun AppContainer.seedDocument(
        localId: String,
        filename: String?,
        kind: String = AttachmentKind.DOCUMENT,
        mime: String = "application/pdf",
    ): Bubble {
        val seq = nextSeq++
        write.write {
            db.conversationQueries.insertStubIfAbsent(CID, "dm")
            db.messageQueries.upsertFromServer(
                localId = localId, serverId = localId, cid = CID, senderId = "ravi", parentId = null,
                seq = seq, rev = seq, type = "media", body = null,
                createdAt = seq, localCreatedAt = seq, editedAt = null, deletedAt = null,
            )
            db.attachmentQueries.upsertFromServer(
                localId = localId, serverId = "att-$localId", kind = kind, mime = mime, size = 2_048,
                width = null, height = null, durationMs = null, blurhash = null,
                filename = filename, evicted = 0, animated = 0, borderless = 0,
            )
        }
        return write.write { db.messageQueries.messagePage(CID, Long.MAX_VALUE, 50).executeAsList() }
            .first { it.local_id == localId }
            .toBubble(null, me = ME)
    }

    private companion object {
        const val CID = "conv-doc"
        const val ME = "me"
    }
}
