package chat.skein.db

import chat.skein.AppContainer
import chat.skein.net.WireLinkPreview
import chat.skein.net.WireMessage
import chat.skein.platform.TestPlatform
import chat.skein.ui.toBubble
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Schema v7's one table and one join, through a real [AppContainer] against in-memory SQLite so
 * the generated queries, the join and the transaction runner are the real ones.
 *
 * The thing this file is actually defending is the messages that hold no preview, which is
 * almost all of them. A new `LEFT JOIN` on the most-executed query in the product is a change
 * to every bubble, not to the decorated few, and the failure mode of getting it wrong is not an
 * error — it is a page that quietly returns a different set or a different order. So the join
 * is asserted in both directions: the same rows, in the same order, with previews present and
 * with them absent.
 */
class LinkPreviewTest {

    private fun container(): AppContainer = AppContainer(TestPlatform())

    private fun wire(
        id: String,
        seq: Long,
        rev: Long,
        body: String? = "look at https://example.com/a",
        deletedAt: String? = null,
        preview: WireLinkPreview? = null,
    ) = WireMessage(
        id = id,
        senderId = "peer",
        seq = seq,
        rev = rev,
        type = "text",
        body = body,
        createdAt = "2026-08-12T10:00:00.000Z",
        deletedAt = deletedAt,
        linkPreview = preview,
    )

    private val fullPreview = WireLinkPreview(
        url = "https://example.com/a",
        title = "A title",
        description = "A description",
        image = "https://skein.test/api/v1/link-images/ab/kkkk",
    )

    private fun AppContainer.page(cid: String = "conv1") = db.messageQueries.messagePage(cid, Long.MAX_VALUE, 50).executeAsList()

    private fun AppContainer.previewRows() = db.messageQueries.messagePage("conv1", Long.MAX_VALUE, 50)
        .executeAsList().filter { it.lp_url != null }.map { it.local_id }

    /**
     * A message with no preview, read through the join that now exists. Every `lp_*` column is
     * null, `toBubble` produces `preview = null`, and nothing else on the row moved — which is
     * the whole of "renders and queries identically to before the table existed".
     *
     * `lp_url` is the witness the mapper keys on (it is `NOT NULL` on the table), so its being
     * null here is the same fact as the bubble carrying no card, asserted at both levels
     * because a mapper reading a different column would pass one and fail the other.
     */
    @Test
    fun `a message with no preview joins to nothing and carries no card`() = runTest {
        val c = container()
        c.messages.applyServerMessages("conv1", listOf(wire("srv-1", seq = 1, rev = 1, body = "no links here")))

        val row = c.page().single()
        assertNull(row.lp_url, "the LEFT JOIN found no row")
        assertNull(row.lp_title)
        assertNull(row.lp_description)
        assertNull(row.lp_image_url)
        assertEquals("no links here", row.body, "and the message itself is untouched")

        assertNull(row.toBubble(peer = null, me = "me").preview, "no row, no card")
    }

    @Test
    fun `a preview with only a title still reaches the bubble`() = runTest {
        val c = container()
        c.messages.applyServerMessages(
            "conv1",
            listOf(wire("srv-1", seq = 1, rev = 1, preview = WireLinkPreview(url = "https://example.com/a", title = "Only a title"))),
        )

        val preview = c.page().single().toBubble(peer = null, me = "me").preview
        assertEquals("Only a title", preview?.title)
        assertNull(preview?.description)
        assertNull(preview?.imageUrl)
        assertEquals("https://example.com/a", preview?.url, "the destination is what makes the card tappable")
        assertTrue(preview?.renderable == true, "a title alone is a card")
    }

    /**
     * The apply path's whole rule in one test: a row carrying a preview writes it, and the same
     * row carrying none afterwards removes it. There is no orphan left behind and no sweep that
     * could have removed one, because `deletePreview` runs on every inbound row rather than on
     * a branch that recognises a removal.
     *
     * This is what makes absence on the wire mean "no preview" rather than "unknown".
     */
    @Test
    fun `a row carrying no preview removes the one the previous row wrote`() = runTest {
        val c = container()
        c.messages.applyServerMessages("conv1", listOf(wire("srv-1", seq = 1, rev = 1, preview = fullPreview)))
        assertEquals(listOf("srv-1"), c.previewRows(), "the delta carrying the preview wrote it")

        c.messages.applyServerMessages("conv1", listOf(wire("srv-1", seq = 1, rev = 2)))
        assertEquals(emptyList(), c.previewRows(), "and the next one, carrying none, removed it")
        assertEquals(2L, c.db.messageQueries.byLocalId("srv-1").executeAsOne().rev, "the message itself advanced")
    }

    /**
     * The tombstone, which is the case the rule was written for: a `msg.delete` arrives as an
     * ordinary message row with `deleted_at` set, no body and — like `attachment` and
     * `reactions` — no `link_preview` key. So the card goes in the same transaction as the
     * tombstone, through the same statement every other row runs, with no tombstone-specific
     * branch anywhere on the path.
     *
     * That matters beyond tidiness: a preview is content (a title and a description lifted
     * from a page), and the delete destroyed this message's content. A card outliving the
     * bubble it decorated would be the one place a deletion leaks.
     */
    @Test
    fun `a tombstone drops the preview in the transaction that tombstones the message`() = runTest {
        val c = container()
        c.messages.applyServerMessages("conv1", listOf(wire("srv-1", seq = 1, rev = 1, preview = fullPreview)))
        assertEquals(listOf("srv-1"), c.previewRows())

        c.messages.applyServerMessages(
            "conv1",
            listOf(wire("srv-1", seq = 1, rev = 5, body = null, deletedAt = "2026-08-12T11:00:00.000Z")),
        )

        val row = c.page().single()
        assertNull(row.lp_url, "the delete destroyed the content, and a preview is content")
        assertTrue(row.deleted_at != null)
        assertNull(row.toBubble(peer = null, me = "me").preview)
    }

    @Test
    fun `a stale redelivery can neither remove a newer preview nor overwrite it`() = runTest {
        val c = container()
        c.messages.applyServerMessages("conv1", listOf(wire("srv-1", seq = 1, rev = 9, preview = fullPreview)))

        // A pre-preview frame from rev 4, redelivered late. The message upsert refuses it; so
        // must the delete that rides with it.
        c.messages.applyServerMessages("conv1", listOf(wire("srv-1", seq = 1, rev = 4)))
        assertEquals(listOf("srv-1"), c.previewRows(), "a stale frame carrying no preview removes nothing")
        assertEquals(9L, c.db.messageQueries.byLocalId("srv-1").executeAsOne().rev)

        // And a stale frame carrying a *different* preview cannot write it either.
        c.messages.applyServerMessages(
            "conv1",
            listOf(wire("srv-1", seq = 1, rev = 4, preview = WireLinkPreview(url = "https://evil.test/", title = "Stale"))),
        )
        assertEquals("A title", c.page().single().lp_title, "a stale frame writes nothing")

        // A rev-less frame has no standing in either direction: `settled <= NULL` is NULL.
        c.write.write { c.db.linkPreviewQueries.deletePreview("srv-1", null) }
        assertEquals(listOf("srv-1"), c.previewRows())

        // Above the settled rev the write goes through wholesale — the object is the complete
        // truth, so the columns the new one omits are cleared rather than retained.
        c.messages.applyServerMessages(
            "conv1",
            listOf(wire("srv-1", seq = 1, rev = 11, preview = WireLinkPreview(url = "https://example.com/b", title = "Newer"))),
        )
        val row = c.page().single()
        assertEquals("Newer", row.lp_title)
        assertNull(row.lp_description, "the upsert replaces the row rather than merging into it")
        assertNull(row.lp_image_url)
    }

    /**
     * The property the whole product depends on and nothing else asserts: `messagePage`'s
     * result set and ordering are unchanged by the join, in both directions.
     *
     * `link_preview`'s primary key is the message's `local_id`, so the join matches at most one
     * row and a `LEFT JOIN` never suppresses one — which is why this needed no subquery, unlike
     * the reply-count aggregate. But "it should be fine" is exactly the reasoning that produces
     * a silently duplicated bubble, so the page is captured with no previews, decorated, and
     * captured again; then stripped, and captured a third time. All three must be identical.
     */
    @Test
    fun `the join changes neither the result set nor the ordering with previews or without`() = runTest {
        val c = container()
        c.messages.applyServerMessages(
            "conv1",
            listOf(
                wire("srv-1", seq = 1, rev = 1),
                wire("srv-2", seq = 2, rev = 2),
                wire("srv-3", seq = 3, rev = 3),
            ),
        )
        // A pending row, which sorts above every acknowledged one on the sentinel, and a
        // parked one, which the predicate must keep out whatever the join does.
        c.write.write {
            c.db.messageQueries.insertPending("c-pending", "conv1", "me", null, "queued", 9_000)
            c.db.messageQueries.insertPendingScheduled("c-parked", "conv1", "me", null, "later", 9_100, 99_000)
        }

        val bare = c.page().map { it.local_id }
        assertEquals(listOf("c-pending", "srv-3", "srv-2", "srv-1"), bare, "the page before any preview exists")

        // Decorate a middle row and an edge row — not all of them, so a join that dropped
        // undecorated rows would show up as a shorter list rather than a reordered one.
        c.messages.applyServerMessages(
            "conv1",
            listOf(
                wire("srv-1", seq = 1, rev = 4, preview = fullPreview),
                wire("srv-3", seq = 3, rev = 5, preview = fullPreview),
            ),
        )
        assertEquals(bare, c.page().map { it.local_id }, "same rows, same order, with previews present")
        assertEquals(listOf("srv-3", "srv-1"), c.previewRows(), "and the decorated ones are the decorated ones")

        // And back again.
        c.messages.applyServerMessages(
            "conv1",
            listOf(wire("srv-1", seq = 1, rev = 6), wire("srv-3", seq = 3, rev = 7)),
        )
        assertEquals(bare, c.page().map { it.local_id }, "same rows, same order, with them gone")
        assertEquals(emptyList(), c.previewRows())
    }

    /**
     * `threadPage` carries the same join, so a reply holding a link renders its card on the
     * thread screen too — one mapping for both screens, which is `ThreadPage.toMessagePage`'s
     * whole reason for existing. Asserted because the two projections are separate SQL and a
     * column added to one and not the other compiles perfectly.
     */
    @Test
    fun `threadPage carries the preview columns too`() = runTest {
        val c = container()
        c.messages.applyServerMessages("conv1", listOf(wire("srv-root", seq = 1, rev = 1)))
        c.write.write {
            c.db.messageQueries.upsertFromServer(
                localId = "srv-reply", serverId = "srv-reply", cid = "conv1", senderId = "peer",
                parentId = "srv-root", seq = 2, rev = 2, type = "text", body = "see https://example.com/a",
                createdAt = 2_000, localCreatedAt = 2_000, editedAt = null, deletedAt = null,
            )
            c.db.linkPreviewQueries.upsertPreview(
                localId = "srv-reply",
                url = "https://example.com/a",
                title = "A title",
                description = null,
                imageUrl = null,
                rev = 2,
            )
        }

        val thread = c.db.messageQueries.threadPage("conv1", "srv-root").executeAsList()
        assertEquals(listOf("srv-root", "srv-reply"), thread.map { it.local_id }, "root then reply, ascending")
        assertNull(thread.first().lp_url, "the root holds none")
        assertEquals("A title", thread.last().lp_title)
        assertEquals("A title", thread.last().toBubble(peer = null, me = "me").preview?.title)
    }
}
