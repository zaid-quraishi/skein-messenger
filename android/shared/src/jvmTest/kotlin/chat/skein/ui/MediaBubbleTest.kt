package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.data.AttachmentKind
import chat.skein.data.AttachmentState
import chat.skein.data.TransferProgress
import chat.skein.db.MessagePage
import chat.skein.platform.TestMediaPlatform
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MediaBubbleTest {

    /**
     * Ended in [removeMain] rather than dropped — see [TestScreens] for what dropping costs.
     */
    private val screens = TestScreens()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        Dispatchers.resetMain()
    }

    // --- seeding ---------------------------------------------------------------

    /** `(conversation_id, seq)` is unique, so every seeded row takes the next one. */
    private var nextSeq = 1L

    private suspend fun AppContainer.seedIncoming(
        localId: String,
        kind: String,
        type: String = AttachmentKind.messageType(kind),
        caption: String? = null,
        width: Long? = 1600,
        height: Long? = 900,
        durationMs: Long? = null,
        blurhash: String? = "L~Lqe900Rj-;ofWBayj[fQfQfQfQ",
        evicted: Long = 0,
        thumbPath: String? = null,
        localPath: String? = null,
        animated: Long = 0,
        borderless: Long = 0,
    ): MessagePage {
        val seq = nextSeq++
        write.write {
            db.conversationQueries.insertStubIfAbsent(CID, "dm")
            db.messageQueries.upsertFromServer(
                localId = localId,
                serverId = localId,
                cid = CID,
                senderId = "ravi",
                parentId = null,
                seq = seq,
                rev = seq,
                type = type,
                body = caption,
                createdAt = 1,
                localCreatedAt = 1,
                editedAt = null,
                deletedAt = null,
            )
            db.attachmentQueries.upsertFromServer(
                localId = localId,
                serverId = "att-$localId",
                kind = kind,
                mime = mimeFor(kind),
                size = 1_500_000,
                width = width,
                height = height,
                durationMs = durationMs,
                blurhash = blurhash,
                filename = null,
                evicted = evicted,
                animated = animated,
                borderless = borderless,
            )
            thumbPath?.let { db.attachmentQueries.setThumbPath(it, localId) }
            localPath?.let { db.attachmentQueries.setLocalPath(it, localId) }
        }
        return page(localId)
    }

    private suspend fun AppContainer.page(localId: String): MessagePage =
        write.write { db.messageQueries.messagePage(CID, Long.MAX_VALUE, PAGE).executeAsList() }.first { it.local_id == localId }

    private fun mimeFor(kind: String) = when (kind) {
        AttachmentKind.IMAGE -> "image/jpeg"
        AttachmentKind.VIDEO -> "video/mp4"
        AttachmentKind.VOICE -> "audio/ogg"
        else -> "application/pdf"
    }

    private fun MessagePage.bubble() = toBubble(null, me = ME)

    // --- the four layouts ------------------------------------------------------

    /**
     * Each kind reaches the renderer with the inputs its layout is built from, and with the
     * message `type` the wire assigns it — `voice` is its own type, the other three are
     * `media`, which is what decides whether a caption is even legal.
     */
    @Test
    fun `each of the four kinds carries its own layout inputs`() = runTest {
        val c = AppContainer(TestPlatform())

        val image = c.seedIncoming("m-image", AttachmentKind.IMAGE).bubble()
        val video = c.seedIncoming("m-video", AttachmentKind.VIDEO, durationMs = 42_000).bubble()
        val voice = c.seedIncoming("m-voice", AttachmentKind.VOICE, width = null, height = null, durationMs = 8_400, blurhash = null)
            .bubble()
        val document = c.seedIncoming("m-doc", AttachmentKind.DOCUMENT, width = null, height = null, blurhash = null).bubble()

        // image: an aspect box and a hash to paint, no running time.
        assertEquals(AttachmentKind.IMAGE, image.attachment?.kind)
        assertEquals("media", image.type)
        assertEquals(1600f / 900f, image.attachment?.aspectRatio)
        assertNull(image.attachment?.durationMs)

        // video: the same box, plus the duration the chip prints.
        assertEquals(1600f / 900f, video.attachment?.aspectRatio)
        assertEquals("0:42", formatDuration(video.attachment?.durationMs))

        // voice: a duration and nothing visual — no box, no hash.
        assertEquals("voice", voice.type)
        assertNull(voice.attachment?.aspectRatio)
        assertNull(voice.attachment?.blurhash)
        assertEquals("0:08", formatDuration(voice.attachment?.durationMs))

        // document: a mime to glyph and a size to format, and no dimensions at all.
        assertEquals("PDF", fileGlyph(document.attachment?.mime.orEmpty()))
        assertEquals("1.5 MB", formatBytes(document.attachment?.size ?: 0), "1,500,000 bytes, in SI")
        assertNull(document.attachment?.aspectRatio)
    }

    @Test
    fun `an animated and a borderless attachment carry their own flags through the real query`() = runTest {
        val c = AppContainer(TestPlatform())

        val gif = c.seedIncoming("m-gif", AttachmentKind.IMAGE, animated = 1).bubble()
        val sticker = c.seedIncoming("m-sticker", AttachmentKind.IMAGE, animated = 0, borderless = 1).bubble()
        val plain = c.seedIncoming("m-plain", AttachmentKind.IMAGE).bubble()

        assertTrue(gif.attachment?.animated == true)
        assertEquals(false, gif.attachment?.borderless)
        assertTrue(sticker.attachment?.borderless == true)
        assertEquals(false, sticker.attachment?.animated)
        assertEquals(false, plain.attachment?.animated)
        assertEquals(false, plain.attachment?.borderless)
    }

    /**
     * A sticker's `animated`/`emoji` sidecar, the same real-query round trip, on
     * [chat.skein.ui.BubbleSticker]'s side of the mapping.
     */
    @Test
    fun `a sticker's animated flag and emoji carry through the real query`() = runTest {
        val c = AppContainer(TestPlatform())
        c.write.write {
            c.db.conversationQueries.insertStubIfAbsent(CID, "dm")
            c.db.messageQueries.upsertFromServer(
                localId = "m-sticker", serverId = "m-sticker", cid = CID, senderId = "ravi", parentId = null,
                seq = nextSeq++, rev = 1, type = "sticker", body = null,
                createdAt = 1, localCreatedAt = 1, editedAt = null, deletedAt = null,
            )
            c.db.stickerQueries.insertRefLocal("m-sticker", "s1", 512, 512, "😀", 1)
        }

        val bubble = c.page("m-sticker").bubble()
        assertEquals("s1", bubble.sticker?.stickerId)
        assertTrue(bubble.sticker?.animated == true)
        assertEquals("😀", bubble.sticker?.emoji)
    }

    @Test
    fun `an old sticker_ref with no animated or emoji column reads as still and unnamed`() = runTest {
        val c = AppContainer(TestPlatform())
        c.write.write {
            c.db.conversationQueries.insertStubIfAbsent(CID, "dm")
            c.db.messageQueries.upsertFromServer(
                localId = "m-old", serverId = "m-old", cid = CID, senderId = "ravi", parentId = null,
                seq = nextSeq++, rev = 1, type = "sticker", body = null,
                createdAt = 1, localCreatedAt = 1, editedAt = null, deletedAt = null,
            )
            c.db.stickerQueries.insertRefLocal("m-old", "s-old", 400, 400, null, 0)
        }

        val bubble = c.page("m-old").bubble()
        assertEquals(false, bubble.sticker?.animated)
        assertNull(bubble.sticker?.emoji)
    }

    @Test
    fun `a text message carries no attachment`() = runTest {
        val c = AppContainer(TestPlatform())
        c.write.write {
            c.db.conversationQueries.insertStubIfAbsent(CID, "dm")
            c.db.messageQueries.upsertFromServer(
                localId = "t1", serverId = "t1", cid = CID, senderId = "ravi", parentId = null,
                seq = 9, rev = 9, type = "text", body = "hello",
                createdAt = 1, localCreatedAt = 1, editedAt = null, deletedAt = null,
            )
        }
        assertNull(c.page("t1").bubble().attachment)
    }

    @Test
    fun `an image lays out from its dimensions with no file present`() = runTest {
        val c = AppContainer(TestPlatform())
        val bubble = c.seedIncoming("m1", AttachmentKind.IMAGE, width = 800, height = 1200).bubble()
        val attachment = requireNotNull(bubble.attachment)

        assertNull(attachment.localPath)
        assertNull(attachment.thumbPath)
        assertEquals(AttachmentState.FETCHABLE, attachment.state)
        assertEquals(800f / 1200f, attachment.aspectRatio)
        assertTrue(chat.skein.media.BlurHash.decode(requireNotNull(attachment.blurhash), 8, 8) != null)
    }

    /**
     * The aspect box is clamped rather than trusted. A 4000×3 panorama would otherwise reserve
     * a box one pixel tall inside a bubble, and a zero would divide by zero — both are values
     * a server row can legally hold.
     */
    @Test
    fun `an absurd or missing aspect ratio degrades instead of collapsing the bubble`() = runTest {
        val c = AppContainer(TestPlatform())
        val panorama = c.seedIncoming("m1", AttachmentKind.IMAGE, width = 4000, height = 3).bubble()
        val unknown = c.seedIncoming("m2", AttachmentKind.IMAGE, width = null, height = null).bubble()

        assertEquals(2.0f, panorama.attachment?.aspectRatio)
        assertNull(unknown.attachment?.aspectRatio)
    }

    @Test
    fun `an evicted attachment keeps its thumbnail, reports the label, and its tap makes no request`() = runTest {
        val platform = TestPlatform()
        val calls = mutableListOf<String>()
        platform.handler = { request ->
            calls += request.url.encodedPath
            respondError(HttpStatusCode.InternalServerError)
        }
        val c = AppContainer(platform)
        val thumb = (platform.media as TestMediaPlatform).stage("thumb.t", ByteArray(64))
        val bubble = c.seedIncoming("m1", AttachmentKind.IMAGE, evicted = 1, thumbPath = thumb).bubble()
        val attachment = requireNotNull(bubble.attachment)

        assertEquals(AttachmentState.EVICTED, attachment.state)
        assertEquals(thumb, attachment.thumbPath, "the thumbnail survives eviction and still renders")
        assertEquals("Not available", NOT_AVAILABLE)
        assertEquals("This photo is no longer available", evictedNoticeText(attachment.kind))
        assertEquals("This video is no longer available", evictedNoticeText(AttachmentKind.VIDEO))

        var viewed: String? = null
        val vm = screens.open(ConversationViewModel(c, CID))
        vm.open(bubble, onViewImage = { viewed = it })
        delay(SETTLE_MS)

        assertNull(viewed, "an evicted photo does not open the viewer")
        assertTrue(calls.isEmpty(), "an evicted attachment's tap fired ${calls.size} request(s): $calls")
        assertTrue((platform.media as TestMediaPlatform).opened.isEmpty(), "and handed nothing to the OS")
    }

    /**
     * Held beats evicted. A device that already holds the original renders it whether or not
     * the server has since reclaimed its copy — which is the branch ordering in
     * `attachmentState`, and the reason the derivation is one function rather than a rule
     * written down at each call site.
     */
    @Test
    fun `holding the original outranks the eviction flag`() = runTest {
        val c = AppContainer(TestPlatform())
        val bubble = c.seedIncoming("m1", AttachmentKind.IMAGE, evicted = 1, localPath = "/cache/media/att-m1").bubble()
        assertEquals(AttachmentState.HELD, bubble.attachment?.state)
    }

    /** Progress decorates a `Queued` bubble and disappears with the map. */
    @Test
    fun `progress decorates a queued media bubble and its loss after a process death is not visible`() = runTest {
        val c = AppContainer(TestPlatform())
        c.write.transaction {
            c.db.conversationQueries.insertStubIfAbsent(CID, "dm")
            c.db.messageQueries.insertPendingMedia("p1", CID, ME, null, "media", null, 10)
            c.db.attachmentQueries.insertLocal(
                localId = "p1", kind = AttachmentKind.IMAGE, mime = "image/jpeg", size = 900,
                width = 1000, height = 1000, durationMs = null, blurhash = null,
                localPath = "/outbox/p1", thumbPath = "/outbox/p1.t", animated = 0, borderless = 0,
            )
        }
        val queued = c.page("p1").bubble()
        assertEquals(SendState.Queued, queued.sendState)

        val live = mapOf("p1" to TransferProgress(sent = 450, total = 900))
        assertEquals(0.5f, queued.transferFraction(live))

        // The map after a process death: empty. The bubble is unchanged and still queued.
        assertNull(queued.transferFraction(emptyMap()))
        assertEquals(SendState.Queued, queued.sendState)
        assertEquals(AttachmentKind.IMAGE, queued.attachment?.kind)

        // A total the transport could not report is "no bar", not a division by zero.
        assertNull(queued.transferFraction(mapOf("p1" to TransferProgress(sent = 450, total = null))))
        assertNull(queued.transferFraction(mapOf("p1" to TransferProgress(sent = 450, total = 0))))

        // An acknowledged row takes no decoration even if a stale entry survives for it.
        val acked = c.seedIncoming("m1", AttachmentKind.IMAGE).bubble()
        assertEquals(SendState.Sent, acked.sendState)
        assertNull(acked.transferFraction(mapOf("m1" to TransferProgress(1, 2))))
    }

    /**
     * Uploading introduces no sixth message state. A media message is `Queued` until it has a
     * `seq` and `Sent` after, identically to text, and nothing about the attachment
     * participates in that derivation.
     */
    @Test
    fun `a media message takes the same send states as a text message`() = runTest {
        val c = AppContainer(TestPlatform())
        c.write.transaction {
            c.db.conversationQueries.insertStubIfAbsent(CID, "dm")
            c.db.messageQueries.insertPendingMedia("p1", CID, ME, null, "media", null, 10)
            c.db.attachmentQueries.insertLocal(
                localId = "p1", kind = AttachmentKind.VIDEO, mime = "video/mp4", size = 900,
                width = null, height = null, durationMs = null, blurhash = null,
                localPath = "/outbox/p1", thumbPath = null, animated = 0, borderless = 0,
            )
        }
        assertEquals(SendState.Queued, c.page("p1").bubble().sendState)

        c.write.write {
            c.db.messageQueries.upsertFromServer(
                localId = "p1", serverId = "s1", cid = CID, senderId = ME, parentId = null,
                seq = 7, rev = 7, type = "media", body = null,
                createdAt = 2, localCreatedAt = 10, editedAt = null, deletedAt = null,
            )
        }
        assertEquals(SendState.Sent, c.page("p1").bubble().sendState)
    }

    // --- captions ----------------------------------------------------------------

    /**
     * A caption is the message's ordinary `body` and renders under the ordinary body rules; a
     * media message without one carries a null body, which is what makes "render no text row"
     * the right thing rather than an empty line under the photo.
     */
    @Test
    fun `a captioned media bubble carries both and an uncaptioned one carries only the attachment`() = runTest {
        val c = AppContainer(TestPlatform())
        val captioned = c.seedIncoming("m1", AttachmentKind.IMAGE, caption = "the roof at dusk").bubble()
        val bare = c.seedIncoming("m2", AttachmentKind.IMAGE).bubble()

        assertEquals("the roof at dusk", captioned.body)
        assertEquals(AttachmentKind.IMAGE, captioned.attachment?.kind)
        assertNull(bare.body)
        assertEquals(AttachmentKind.IMAGE, bare.attachment?.kind)
    }

    /**
     * A deleted media message is a tombstone: the body is gone and the row renders as a
     * deletion, whatever the attachment row still says.
     */
    @Test
    fun `a deleted media message renders as a deletion`() = runTest {
        val c = AppContainer(TestPlatform())
        c.seedIncoming("m1", AttachmentKind.IMAGE, caption = "gone")
        c.write.write { c.db.messageQueries.applyDelete(2L, 2L, "m1") }
        val bubble = c.page("m1").bubble()

        assertTrue(bubble.deleted)
        assertNull(bubble.body)
    }

    private companion object {
        const val CID = "c1"
        const val ME = "me"
        const val PAGE = 20L
        const val SETTLE_MS = 50L
    }
}
