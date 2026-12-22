package chat.skein.data

import chat.skein.AppContainer
import chat.skein.net.WireConversation
import chat.skein.net.WireFolder
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The apply path for folders, folder assignment and the archive marker, driven through a real
 * [AppContainer], a real SQLite and the real `SyncEngine` where the cursor matters.
 */
class ApplyDeltaOrganisationTest {

    /**
     * The delta arrives as one body and lands as one commit. The assertion that matters is the
     * negative one: at no point does a conversation name a folder the store does not hold,
     * which is why `replaceFolders` runs before the conversation loop rather than after it.
     *
     * Foreign keys are off on this client, so nothing would have complained — the folder row
     * would simply have been missing for the duration of the transaction, and a reader inside
     * it would have seen a `folder_id` pointing at nothing.
     */
    @Test
    fun `folders and conversations land in one transaction, and the cursor moves with them`() = runTest {
        val c = signedIn(
            """
            {"conversations":[{"id":"91","type":"dm","last_seq":1,"last_rev":1,"folder_id":"3","participants":[]}],
             "users":[],"removed":[],"badge":0,"next_since":"2026-08-12T10:00:00.000Z",
             "folders":[{"id":"3","name":"Work","position":1}]}
            """.trimIndent(),
        )

        c.syncEngine.refreshConversations()

        assertEquals(listOf("3" to "Work"), c.folders().map { it.id to it.name })
        assertEquals("3", c.conversation("91").folder_id)
        assertEquals(
            "2026-08-12T10:00:00.000Z",
            c.write.write { c.db.syncStateQueries.get(SyncKeys.CONVERSATIONS_SINCE).executeAsOneOrNull() },
            "the cursor is `next_since`, persisted inside the same commit",
        )
        assertTrue(
            c.folders().map { it.id }.containsAll(c.conversations().mapNotNull { it.folder_id }),
            "no conversation may name a folder this store does not hold",
        )
    }

    /**
     * A cursor that never advances past a failed apply. The transaction is what makes this
     * true, and the failure it defends against is not hypothetical: a half-applied page whose
     * cursor moved would leave a permanent hole, because the conversations in it are only
     * returned again while `GREATEST(c.updated_at, p.updated_at) > :since`.
     */
    @Test
    fun `an apply that throws advances neither the folder table nor the cursor`() = runTest {
        val c = signedIn("""{"conversations":[],"users":[],"removed":[],"badge":0,"folders":[]}""")
        c.conversations.applyDelta(
            me = ME,
            users = emptyList(),
            conversations = emptyList(),
            removed = emptyList(),
            nextSince = "2026-08-12T09:00:00.000Z",
            folders = listOf(WireFolder("3", "Work", 1)),
        )
        assertEquals(1, c.folders().size)

        runCatching {
            c.write.transaction {
                c.db.folderQueries.replaceFoldersDelete()
                c.db.folderQueries.insertFolder("4", "Family", 2)
                c.db.syncStateQueries.put(SyncKeys.CONVERSATIONS_SINCE, "2026-08-12T10:00:00.000Z")
                error("the apply failed halfway")
            }
        }

        assertEquals(listOf("3"), c.folders().map { it.id }, "the replace rolled back with everything else")
        assertEquals(
            "2026-08-12T09:00:00.000Z",
            c.write.write { c.db.syncStateQueries.get(SyncKeys.CONVERSATIONS_SINCE).executeAsOneOrNull() },
            "and so did the cursor — the next poll re-reads the same page rather than skipping it",
        )
    }

    /**
     * The replace repeats identically on every page of one poll, so it must be idempotent —
     * and it is asserted over the whole row, not just the id set, because a rewrite that
     * changed a position would reorder the tab strip on every page of a paginated delta.
     */
    @Test
    fun `applying the same response twice changes nothing and creates no duplicate folder row`() = runTest {
        val c = signedIn(DELTA)

        c.syncEngine.refreshConversations()
        val first = c.folders().map { Triple(it.id, it.name, it.position) }
        val firstConversation = c.conversation("91").let { it.folder_id to it.archived_at }

        c.write.write { c.db.syncStateQueries.put(SyncKeys.CONVERSATIONS_SINCE, "") }
        c.syncEngine.refreshConversations()

        assertEquals(first, c.folders().map { Triple(it.id, it.name, it.position) })
        assertEquals(2, c.folders().size, "a whole-table replace cannot accumulate — the PK would not have stopped it")
        assertEquals(firstConversation, c.conversation("91").let { it.folder_id to it.archived_at })
    }

    /**
     * Completeness is what makes the replace legal. There is no `removed_folders` key and
     * nothing to add one for: a folder deleted on another device disappears because it is not
     * in the next array, and there is no repair path, no tombstone table and no reconciliation
     * pass anywhere in this client for it.
     */
    @Test
    fun `a folder absent from the next array is removed, and the conversation naming it is a bounded transient`() = runTest {
        val c = signedIn(DELTA)
        c.syncEngine.refreshConversations()
        assertEquals(setOf("3", "4"), c.folders().map { it.id }.toSet())

        // The next delta: "Family" is gone, and the conversation still names it because the
        // server's own null has not reached this device yet.
        c.conversations.applyDelta(
            me = ME,
            users = emptyList(),
            conversations = emptyList(),
            removed = emptyList(),
            nextSince = null,
            folders = listOf(WireFolder("3", "Work", 1)),
        )

        assertEquals(listOf("3"), c.folders().map { it.id }, "absence from the array IS the deletion")
        assertEquals("4", c.conversation("92").folder_id, "the conversation's column is untouched — no client-side cascade")
        assertTrue(
            "92" in c.write.write { c.db.conversationQueries.chatList(ME, 0, null, 0, 0, 100).executeAsList() }.map { it.id },
            "…so it renders in All (and Unread) — the strip simply has no tab to file it under, because the folder row is gone",
        )

        // The server catching up, as an ordinary conversation change.
        c.conversations.applyDelta(ME, emptyList(), listOf(wire("92", folderId = null)), emptyList(), null, emptyList())
        assertNull(c.conversation("92").folder_id, "and ON DELETE SET NULL arrives as a plain delta, needing no repair path")
    }

    /**
     * `folder_id` and `archived_at` are written verbatim — not MAX-guarded, not
     * COALESCE-guarded — because the delta is authoritative for a per-participant setting and
     * the server can legitimately report a LOWER `archived_at` or a null.
     *
     * A MAX guard here would pin a cleared archive permanently set, which is the same class of
     * bug `applyBatchCounters` exists to prevent one column over: a value that only ever moves
     * one way is a value the user cannot undo from another device.
     */
    @Test
    fun `the delta can lower or clear archived_at and unfile a conversation`() = runTest {
        val c = signedIn(DELTA)
        c.conversations.applyDelta(
            ME,
            emptyList(),
            listOf(wire("91", folderId = "3", archivedAt = "2026-08-12T09:00:00.000Z")),
            emptyList(),
            null,
            listOf(WireFolder("3", "Work", 1)),
        )
        assertNotNull(c.conversation("91").archived_at)

        c.conversations.applyDelta(
            ME,
            emptyList(),
            listOf(wire("91", folderId = "3", archivedAt = "2026-08-12T08:00:00.000Z")),
            emptyList(),
            null,
            listOf(WireFolder("3", "Work", 1)),
        )
        assertEquals(
            Timestamps.parseMillis("2026-08-12T08:00:00.000Z"),
            c.conversation("91").archived_at,
            "a LOWER archived_at is honest — an archive performed on a device whose clock the server ignored",
        )

        c.conversations.applyDelta(ME, emptyList(), listOf(wire("91")), emptyList(), null, listOf(WireFolder("3", "Work", 1)))
        assertNull(c.conversation("91").archived_at, "and a null CLEARS rather than meaning 'did not say'")
        assertNull(c.conversation("91").folder_id)
    }

    /**
     * `applyOne` — the find-or-create response — carries one conversation and no folder set,
     * so it passes `null` and leaves the table alone. `emptyList()` there would wipe the
     * user's whole tab strip on every `POST /conversations`, silently, and the strip would
     * return only on the next delta.
     */
    @Test
    fun `applyOne leaves the folder table alone`() = runTest {
        val c = signedIn(DELTA)
        c.syncEngine.refreshConversations()
        assertEquals(2, c.folders().size)

        c.conversations.applyOne(ME, wire("93"), emptyList())

        assertEquals(2, c.folders().size, "a single-conversation response is not folder-authoritative")
        assertNotNull(c.conversation("93"))
    }

    /**
     * Two devices of one user, applying the same sequence in the same order, converge on the
     * same `folder_id`, the same `archived_at` and the same folder set with the same positions
     * — the last of which is what makes both strips render in the same order, since `position`
     * alone is not a total order and `id` is the tie-break.
     */
    @Test
    fun `two devices applying the same sequence converge`() = runTest {
        val a = signedIn(DELTA)
        val b = signedIn(DELTA)

        listOf(a, b).forEach { device ->
            device.syncEngine.refreshConversations()
            device.conversations.applyDelta(
                ME,
                emptyList(),
                listOf(wire("91", folderId = "4", archivedAt = "2026-08-12T09:00:00.000Z")),
                emptyList(),
                null,
                listOf(WireFolder("4", "Family", 2), WireFolder("3", "Work", 1)),
            )
        }

        assertEquals(
            a.folders().map { Triple(it.id, it.name, it.position) },
            b.folders().map { Triple(it.id, it.name, it.position) },
        )
        assertEquals(
            a.conversation("91").let { Triple(it.id, it.folder_id, it.archived_at) },
            b.conversation("91").let { Triple(it.id, it.folder_id, it.archived_at) },
        )
        assertEquals(listOf("3", "4"), a.folders().map { it.id }, "and both order by (position, id), not by arrival")
    }

    // --- fixtures -----------------------------------------------------------

    private suspend fun signedIn(delta: String): AppContainer {
        val platform = TestPlatform()
        platform.handler = {
            respond(delta, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
        }
        return AppContainer(platform).also { it.session.save(token = "t", userId = ME, deviceId = "d1") }
    }

    private fun wire(id: String, folderId: String? = null, archivedAt: String? = null) =
        WireConversation(id = id, type = "dm", lastSeq = 1, lastRev = 1, folderId = folderId, archivedAt = archivedAt)

    private suspend fun AppContainer.folders() = write.write { db.folderQueries.foldersInOrder().executeAsList() }

    private suspend fun AppContainer.conversations() = write.write { db.conversationQueries.allIds().executeAsList() }
        .map { id -> write.write { db.conversationQueries.byId(id).executeAsOne() } }

    private suspend fun AppContainer.conversation(id: String) = write.write { db.conversationQueries.byId(id).executeAsOne() }

    private companion object {
        const val ME = "me"

        val DELTA = """
            {"conversations":[
               {"id":"91","type":"dm","last_seq":1,"last_rev":1,"folder_id":"3","participants":[]},
               {"id":"92","type":"dm","last_seq":1,"last_rev":1,"folder_id":"4","participants":[]}],
             "users":[],"removed":[],"badge":0,"next_since":"2026-08-12T10:00:00.000Z",
             "folders":[{"id":"3","name":"Work","position":1},{"id":"4","name":"Family","position":2}]}
        """.trimIndent()
    }
}
