package chat.skein.ui

import chat.skein.data.AttachmentState
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TranscriptRowsTest {

    private val zone = TimeZone.UTC

    @Test
    fun `three from one sender within 5 minutes are First, Middle, Last`() {
        val rows = rows(msg("a", "priya", 0), msg("b", "priya", 60_000), msg("c", "priya", 120_000))
        assertEquals(listOf(RunPosition.First, RunPosition.Middle, RunPosition.Last), rows.map { it.run })
    }

    @Test
    fun `a gap of 6 minutes splits the run`() {
        val rows = rows(msg("a", "priya", 0), msg("b", "priya", 6 * 60_000))
        assertEquals(listOf(RunPosition.Single, RunPosition.Single), rows.map { it.run })
    }

    @Test
    fun `a system row splits the run and is always Single`() {
        val rows = rows(msg("a", "priya", 0), system("s", 10_000), msg("b", "priya", 20_000))
        assertEquals(listOf(RunPosition.Single, RunPosition.Single, RunPosition.Single), rows.map { it.run })
    }

    @Test
    fun `midnight splits the run`() {
        val beforeMidnight = DAY - 60_000
        val rows = rows(msg("a", "priya", beforeMidnight), msg("b", "priya", DAY + 60_000))
        assertEquals(listOf(RunPosition.Single, RunPosition.Single), rows.map { it.run })
    }

    @Test
    fun `mine run by the same rule`() {
        val rows = rows(msg("a", ME, 0, mine = true), msg("b", ME, 30_000, mine = true))
        assertEquals(listOf(RunPosition.First, RunPosition.Last), rows.map { it.run })
    }

    // --- names and avatars ------------------------------------------------------------------

    @Test
    fun `in a group the name is on the first of a run and the avatar on the last`() {
        val rows = rows(msg("a", "priya", 0), msg("b", "priya", 1_000), msg("c", "priya", 2_000), group = true)
        assertEquals(listOf(true, false, false), rows.map { it.showName })
        assertEquals(listOf(false, false, true), rows.map { it.showAvatar })
        assertTrue(rows.all { it.avatarGutter }, "every other message from others in a group keeps the gutter")
    }

    @Test
    fun `a single message in a group has both its name and its avatar`() {
        val row = rows(msg("a", "priya", 0), group = true).single()
        assertTrue(row.showName && row.showAvatar)
    }

    @Test
    fun `in a DM neither name nor avatar`() {
        val rows = rows(msg("a", "priya", 0), msg("b", "priya", 1_000))
        assertTrue(rows.none { it.showName || it.showAvatar || it.avatarGutter })
    }

    @Test
    fun `mine never gets a name or an avatar`() {
        val rows = rows(msg("a", ME, 0, mine = true), msg("b", ME, 1_000, mine = true), group = true)
        assertTrue(rows.none { it.showName || it.showAvatar || it.avatarGutter })
    }

    // --- day breaks -------------------------------------------------------------------------

    @Test
    fun `day breaks are on the chronologically first row of each date`() {
        val rows = rows(msg("a", "priya", 1_000), msg("b", "kabir", 2_000), msg("c", "priya", DAY + 5_000), msg("d", "priya", DAY + 6_000))
        assertEquals(listOf(BASE + 1_000L, null, BASE + DAY + 5_000, null), rows.map { it.dayBreak })
    }

    @Test
    fun `the result is newest first, with the localId as the key`() {
        val out = transcriptRows(listOf(msg("a", "priya", 0), msg("b", "priya", 1_000)).reversed(), false, null, zone)
        assertEquals(listOf("b", "a"), out.map { it.key })
    }

    @Test
    fun `the divider lands on the first row from someone else at or above the marker`() {
        val rows = rows(
            msg("a", "priya", 0, seq = 1),
            msg("b", ME, 1_000, seq = 2, mine = true),
            msg("c", "priya", 2_000, seq = 3),
            msg("d", "priya", 3_000, seq = 4),
            marker = UnreadMarker(firstUnreadSeq = 2, count = 2),
        )
        assertEquals(listOf(null, null, 2L, null), rows.map { it.unreadDivider }, "never on mine, even at the marker's seq")
    }

    @Test
    fun `the divider breaks a run`() {
        val rows = rows(
            msg("a", "priya", 0, seq = 1),
            msg("b", "priya", 1_000, seq = 2),
            marker = UnreadMarker(firstUnreadSeq = 2, count = 1),
        )
        assertEquals(listOf(RunPosition.Single, RunPosition.Single), rows.map { it.run })
    }

    // --- albums -------------------------------------------------------------------------------

    @Test
    fun `four captionless photos within 60 seconds form one album keyed by the oldest`() {
        val rows = rows(photo("p1", 0), photo("p2", 10_000), photo("p3", 20_000), photo("p4", 30_000))
        val album = rows.single()
        assertEquals("p1", album.key)
        assertEquals("p4", album.bubble.localId, "the newest member leads: its time and its tick")
        assertEquals(listOf("p1", "p2", "p3", "p4"), album.album?.map { it.localId })
    }

    @Test
    fun `three photos do not form an album`() {
        val rows = rows(photo("p1", 0), photo("p2", 10_000), photo("p3", 20_000))
        assertEquals(3, rows.size)
        assertTrue(rows.all { it.album == null })
    }

    @Test
    fun `a GIF, a caption, a quote or a reaction keeps that member out`() {
        val base = listOf(photo("p1", 0), photo("p2", 10_000), photo("p3", 20_000), photo("p4", 30_000))
        val spoilers = listOf(
            base[1].copy(attachment = base[1].attachment?.copy(animated = true)),
            base[1].copy(body = "look"),
            base[1].copy(quote = BubbleQuote("srv-x", "kabir", null, "hi", "text", false, null)),
            base[1].copy(reactions = listOf(ReactionChip("❤️", 1, false))),
        )
        spoilers.forEach { spoiled ->
            val rows = rows(base[0], spoiled, base[2], base[3])
            assertTrue(rows.all { it.album == null }, "$spoiled breaks the run of four")
        }
    }

    @Test
    fun `photos more than 60 seconds apart do not join`() {
        val rows = rows(photo("p1", 0), photo("p2", 10_000), photo("p3", 20_000), photo("p4", 90_000))
        assertTrue(rows.all { it.album == null })
    }

    @Test
    fun `photos with one album id join across minutes, and different ids never join`() {
        val sent = listOf(0L, 70_000L, 140_000L, 210_000L).mapIndexed { i, at -> photo("p${i + 1}", at).copy(albumId = "a1") }
        assertEquals(listOf("p1", "p2", "p3", "p4"), rows(*sent.toTypedArray()).single().album?.map { it.localId })
        val apart = listOf(0L, 10_000L, 20_000L, 30_000L).mapIndexed { i, at -> photo("q${i + 1}", at).copy(albumId = "b$i") }
        assertTrue(rows(*apart.toTypedArray()).all { it.album == null }, "four sends of one photo each are four rows")
        val mixed = listOf(photo("r1", 0).copy(albumId = "c1"), photo("r2", 10_000), photo("r3", 20_000), photo("r4", 30_000))
        assertTrue(rows(*mixed.toTypedArray()).all { it.album == null }, "an id never joins a row without one")
    }

    @Test
    fun `failed photos stay out of an album`() {
        fun mine(id: String, at: Long, failed: Boolean) = photo(id, at, seq = if (failed) null else at + 1).copy(
            mine = true,
            senderId = "me",
            sendState = if (failed) SendState.Failed else SendState.Sent,
        )
        // The database's order: every acknowledged row, then the failed ones (no seq sorts
        // newest).
        val rows = rows(
            mine("m1", 0, false),
            mine("m3", 2_000, false),
            mine("m5", 4_000, false),
            mine("m2", 1_000, true),
            mine("m4", 3_000, true),
        )
        assertTrue(rows.all { it.album == null }, "two failed members leave three, too few for an album")
        assertEquals(listOf("m1", "m3", "m5", "m2", "m4"), rows.map { it.bubble.localId })
        val six = rows(
            mine("n1", 0, false),
            mine("n2", 1_000, false),
            mine("n3", 2_000, false),
            mine("n4", 3_000, false),
            mine("n5", 4_000, true),
            mine("n6", 5_000, true),
        )
        assertEquals(listOf(4, null, null), six.map { it.album?.size }, "one album of four, and each failed photo on its own")
    }

    @Test
    fun `a fifth photo joining keeps the album's key`() {
        val four = rows(photo("p1", 0), photo("p2", 10_000), photo("p3", 20_000), photo("p4", 30_000)).single()
        val five = rows(photo("p1", 0), photo("p2", 10_000), photo("p3", 20_000), photo("p4", 30_000), photo("p5", 40_000)).single()
        assertEquals(four.key, five.key)
        assertEquals("p5", five.bubble.localId)
    }

    @Test
    fun `the divider inside an album goes on the album row`() {
        val rows = rows(
            photo("p1", 0, seq = 1),
            photo("p2", 10_000, seq = 2),
            photo("p3", 20_000, seq = 3),
            photo("p4", 30_000, seq = 4),
            marker = UnreadMarker(firstUnreadSeq = 3, count = 2),
        )
        assertEquals(2L, rows.single().unreadDivider)
    }

    // --- jumbo ------------------------------------------------------------------------------

    @Test
    fun `an emoji-only text is jumbo, one with a quote is not`() {
        val rows =
            rows(
                msg("a", "priya", 0, body = "😂😂😂"),
                msg("b", "priya", 10 * 60_000, body = "😂").copy(quote = BubbleQuote("s", null, null, "x", "text", false, null)),
            )
        assertEquals(listOf(3, null), rows.map { it.jumbo })
    }

    // --- fixtures -----------------------------------------------------------------------------

    /** [chronological] in, rows out in chronological order too, for the assertions' sake. */
    private fun rows(vararg chronological: Bubble, group: Boolean = false, marker: UnreadMarker? = null): List<TranscriptRow> =
        transcriptRows(chronological.toList().reversed(), group, marker, zone).reversed()

    private fun msg(id: String, sender: String, at: Long, mine: Boolean = false, seq: Long? = at + 1, body: String? = "hi $id") = Bubble(
        localId = id,
        serverId = "srv-$id",
        body = body,
        mine = mine,
        seq = seq,
        type = "text",
        sendState = SendState.Sent,
        tick = Tick.Sent,
        createdAt = BASE + at,
        edited = false,
        deleted = false,
        system = false,
        senderId = sender,
        senderName = sender,
        systemText = null,
    )

    private fun system(id: String, at: Long) = msg(id, "", at).copy(system = true, senderId = null, senderName = null, systemText = "event")

    private fun photo(id: String, at: Long, seq: Long? = at + 1) = msg(id, "priya", at, seq = seq, body = null).copy(
        type = "media",
        attachment = BubbleAttachment(
            serverId = "att-$id",
            kind = "image",
            mime = "image/jpeg",
            size = 1_000,
            width = 400,
            height = 300,
            durationMs = null,
            blurhash = null,
            state = AttachmentState.HELD,
            localPath = null,
            thumbPath = null,
        ),
    )

    private companion object {
        const val ME = "me"
        const val DAY = 86_400_000L

        const val BASE = 1_790_121_600_000L
    }
}
