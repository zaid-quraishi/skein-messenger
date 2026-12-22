package chat.skein.export

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import chat.skein.db.ExportPage
import chat.skein.db.SkeinDb
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The transcript's line forms, exactly.
 *
 * State-level against the pure renderer rather than against a rendered file, on
 * `EventText.kt`'s rule: everything asserted here is a value the exporter computes and then
 * writes, so a regression fails an assertion rather than a reader's expectations three months
 * later. That is also why every case names the whole line rather than probing for a substring —
 * an export's value is that other people's tools read it, so its format is a contract and a
 * contract is asserted whole.
 */
class ExportFormatterTest {

    private val names = mapOf(
        "u-asha" to "Asha",
        "u-priya" to "Priya",
        // A DEPARTED member: in no roster by definition, and resolvable anyway because
        // `User.sq::profiles` is deliberately unfiltered. Their old messages must carry their
        // name and not their id.
        "u-ravi" to "Ravi",
    )

    private fun line(row: ExportPage, entry: String? = null) = exportLine(row, names::get, entry, TimeZone.UTC)

    @Test
    fun `a mixed page renders one exact line per message`() {
        assertEquals(
            "[12/08/2026, 14:33] Asha: hello there",
            line(row(at = AT, sender = "u-asha", body = "hello there")),
        )
        assertEquals(
            "[12/08/2026, 14:34] Asha: <media: 0001-invoice.pdf> here you go",
            line(
                row(
                    at = AT + MINUTE,
                    sender = "u-asha",
                    body = "here you go",
                    kind = "document",
                    mime = "application/pdf",
                    filename = "invoice.pdf",
                ),
                entry = "0001-invoice.pdf",
            ),
            "an included attachment's marker names the archive entry, and a caption follows it",
        )
        assertEquals(
            "[12/08/2026, 14:35] Asha: <media: Photo, not included>",
            line(row(at = AT + 2 * MINUTE, sender = "u-asha", kind = "image", mime = "image/jpeg")),
            "an attachment with no name and no bytes is named by WHAT IT WAS and never fetched",
        )
        assertEquals(
            "[12/08/2026, 14:36] Asha: This message was deleted",
            line(row(at = AT + 3 * MINUTE, sender = "u-asha", body = null, deletedAt = AT)),
            "a tombstone has no body to recover — applyDelete set it to NULL",
        )
        assertEquals(
            "[12/08/2026, 14:37] Asha: fixed it (edited)",
            line(row(at = AT + 4 * MINUTE, sender = "u-asha", body = "fixed it", editedAt = AT)),
        )
        assertEquals(
            "[12/08/2026, 14:38] Asha added Priya",
            line(row(at = AT + 5 * MINUTE, sender = null, type = "system", body = """{"k":"member_added","a":"u-asha","t":["u-priya"]}""")),
            "a conversation event carries no author prefix and never its encoded form",
        )
        assertEquals(
            "[12/08/2026, 14:39] Ravi: still here",
            line(row(at = AT + 6 * MINUTE, sender = "u-ravi", body = "still here")),
            "a departed member is resolved from the unfiltered profile map, not left as an id",
        )
    }

    @Test
    fun `an unresolved sender degrades to the placeholder and never to the identifier`() {
        val rendered = line(row(at = AT, sender = "u-nobody-holds-this", body = "who am I"))
        assertEquals("[12/08/2026, 14:33] Someone: who am I", rendered)
        assertFalse("u-nobody-holds-this" in rendered, "an internal identifier must never reach the file")
    }

    @Test
    fun `a body keeps its own line breaks, and the consequence is accepted rather than escaped`() {
        val body = "first\n[12/08/2026, 14:33] Mallory: second"
        assertEquals(
            "[12/08/2026, 14:33] Asha: $body",
            line(row(at = AT, sender = "u-asha", body = body)),
            "content is reproduced as written — a line of it may resemble the line that begins a message",
        )
    }

    @Test
    fun `a tombstone that was also edited is still a tombstone`() {
        assertEquals(
            "[12/08/2026, 14:33] Asha: This message was deleted",
            line(row(at = AT, sender = "u-asha", body = null, editedAt = AT, deletedAt = AT)),
            "the deletion branch is answered before the body is consulted, so no path can print destroyed content",
        )
    }

    @Test
    fun `the header states the conversation, the moment, the range and that it is not a backup`() {
        val header = exportHeader("Asha Ravi", AT, held = 2, firstAt = AT - MINUTE, lastAt = AT, zone = TimeZone.UTC)
        assertEquals(
            listOf(
                "Skein chat export",
                "Conversation: Asha Ravi",
                "Exported: 12/08/2026, 14:33",
                "Contains: 2 messages held on this device, from 12/08/2026, 14:32 to 12/08/2026, 14:33",
                "This is a copy of what this device has synchronised for this conversation. " +
                    "It is not a backup and cannot be read back in.",
                "",
            ),
            header.lines().dropLast(1),
        )
    }

    @Test
    fun `an empty conversation says so rather than inventing a range`() {
        val header = exportHeader(null, AT, held = 0, firstAt = null, lastAt = null, zone = TimeZone.UTC)
        assertTrue("Contains: no messages held on this device" in header)
        assertTrue("Conversation: Untitled" in header)
    }

    // --- separately: the parked predicate ----------------------------------

    /**
     * The one thing `exportPage` repeats from `messagePage`, character for character. A
     * message parked for later sending has reached nobody, so a transcript that contained it
     * would be describing a conversation that has not happened.
     */
    @Test
    fun `the export query excludes a parked message and contains every message the flow shows`() {
        val db = SkeinDb(JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also(SkeinDb.Schema::create))
        db.conversationQueries.insertStubIfAbsent(CID, "dm")
        acked(db, "sent", seq = 1, body = "delivered", at = 1_000)
        db.messageQueries.insertPending("pending", CID, "u-asha", null, "on its way", 3_000)
        db.messageQueries.insertPendingScheduled("parked", CID, "u-asha", null, "next Tuesday", 4_000, 9_999_999)

        val exported = db.messageQueries.exportPage(CID, Long.MIN_VALUE, Long.MIN_VALUE, 50).executeAsList().map { it.local_id }

        assertEquals(listOf("sent", "pending"), exported, "a parked row is in no transcript, and a pending one sorts LAST")
        assertEquals(
            db.messageQueries.messagePage(CID, Long.MAX_VALUE, 50).executeAsList().map { it.local_id }.reversed(),
            exported,
            "the transcript is exactly the flow, read forwards — the two predicates must not drift",
        )
        assertEquals(2L, db.messageQueries.exportRange(CID).executeAsOne().held, "the header's range counts the same rows")
    }

    @Test
    fun `the keyset walks the whole conversation without repeating or skipping a row`() {
        val db = SkeinDb(JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also(SkeinDb.Schema::create))
        db.conversationQueries.insertStubIfAbsent(CID, "dm")
        repeat(SEEDED) { i ->
            // The last two stay pending, so the walk crosses the boundary where the order
            // expression COALESCEs to Long.MAX_VALUE and only `local_created_at` separates
            // rows.
            if (i < SEEDED - 2) {
                acked(db, "m$i", seq = i + 1L, body = "line $i", at = 1_000L + i)
            } else {
                db.messageQueries.insertPending("m$i", CID, "u-asha", null, "line $i", 1_000L + i)
            }
        }

        val seen = mutableListOf<String>()
        var afterOrder = Long.MIN_VALUE
        var afterCreated = Long.MIN_VALUE
        while (true) {
            val page = db.messageQueries.exportPage(CID, afterOrder, afterCreated, 3).executeAsList()
            if (page.isEmpty()) break
            seen += page.map { it.local_id }
            afterOrder = page.last().seq ?: Long.MAX_VALUE
            afterCreated = page.last().local_created_at
        }

        assertEquals(SEEDED, seen.size, "every held message appears exactly once")
        assertEquals(seen.distinct(), seen, "a keyset page must not repeat a row across its boundary")
    }

    @Test
    fun `entry-name construction neutralises traversal and cannot address anything outside the archive`() {
        val hostile = archiveEntryName(3, "../../../../etc/passwd", "image/jpeg", "image")
        assertEquals("0003-passwd.jpg", hostile)

        listOf(
            "../../secret" to "0003-secret.jpg",
            "..\\..\\windows\\system32\\evil" to "0003-evil.jpg",
            ".." to "0003-photo.jpg",
            "/absolute/path/thing" to "0003-thing.jpg",
            "  " to "0003-photo.jpg",
        ).forEach { (given, expected) ->
            val name = archiveEntryName(3, given, "image/jpeg", "image")
            assertEquals(expected, name, "«$given» must not survive as a path")
            assertFalse('/' in name || '\\' in name, "no separator may survive: $name")
            assertFalse(name.startsWith("."), "no entry may be a dot segment or a dotfile: $name")
            assertTrue(name.first().isDigit(), "every entry begins with its sequence, which is what makes the rest impossible")
        }
    }

    @Test
    fun `the extension comes from the recorded mime and never from the label`() {
        assertEquals("0007-holiday.jpg", archiveEntryName(7, "holiday.exe", "image/jpeg", "image"), "a sender cannot choose the extension")
        assertEquals("0001-notes.pdf", archiveEntryName(1, "notes.txt", "application/pdf", "document"))
        assertEquals("0002-voice-message.ogg", archiveEntryName(2, null, "audio/ogg", "voice"), "no label falls back to the kind")
        assertEquals("0003-clip.mp4", archiveEntryName(3, "clip", "video/mp4", "video"))
        assertEquals("0004-drawing.svg", archiveEntryName(4, "drawing", "image/svg+xml", "image"))
        assertEquals("0005-attachment.bin", archiveEntryName(5, null, "", null), "an unnameable type is honest rather than guessed")
    }

    /**
     * A message the server has ordered — `upsertFromServer` is the one merge rule every
     * inbound path uses, so a fixture built with it is the row a real device holds.
     */
    private fun acked(db: SkeinDb, localId: String, seq: Long, body: String, at: Long) = db.messageQueries.upsertFromServer(
        localId = localId,
        serverId = "srv-$localId",
        cid = CID,
        senderId = "u-asha",
        parentId = null,
        seq = seq,
        rev = seq,
        type = "text",
        body = body,
        createdAt = at,
        localCreatedAt = at,
        editedAt = null,
        deletedAt = null,
    )

    private fun row(
        at: Long,
        sender: String?,
        body: String? = null,
        type: String = "text",
        editedAt: Long? = null,
        deletedAt: Long? = null,
        kind: String? = null,
        mime: String? = null,
        filename: String? = null,
    ) = ExportPage(
        local_id = "l-$at",
        sender_id = sender,
        type = type,
        body = body,
        seq = 1,
        created_at = at,
        local_created_at = at,
        edited_at = editedAt,
        deleted_at = deletedAt,
        att_kind = kind,
        att_mime = mime,
        att_filename = filename,
        att_local_path = null,
        att_evicted = 0,
    )

    private companion object {
        const val AT = 1_786_545_180_000L
        const val MINUTE = 60_000L
        const val CID = "conv1"
        const val SEEDED = 10
    }
}
