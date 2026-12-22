package chat.skein.db

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Choosing a background is inert. */
class WallpaperWriteTest {

    @Test
    fun `setting and clearing a background moves no other column and queues nothing`() {
        val db = seeded()
        db.conversationQueries.applyAck(seq = 12, rev = 34, createdAt = 5_000, id = CID)
        db.conversationQueries.setDraft("half a thought", 1_000L, CID)
        db.conversationQueries.setFolderLocal("f1", CID)
        val before = db.conversationQueries.byId(CID).executeAsOne()

        db.conversationQueries.setWallpaper("sage", CID)

        val after = db.conversationQueries.byId(CID).executeAsOne()
        assertEquals("sage", after.wallpaper)
        assertEquals(
            before.copy(wallpaper = after.wallpaper),
            after,
            "the wallpaper column is the ONLY thing a background choice may move",
        )
        assertTrue(
            db.outboxQueries.queuedCount().executeAsOne() == 0L,
            "a background reaches no server-side record, so it must enqueue nothing to send",
        )

        db.conversationQueries.setWallpaper(null, CID)
        assertNull(db.conversationQueries.byId(CID).executeAsOne().wallpaper, "NULL is how an override is cleared")
        assertTrue(db.outboxQueries.queuedCount().executeAsOne() == 0L)
    }

    @Test
    fun `the chat list does not reorder when a background is chosen`() {
        val db = seeded()
        db.conversationQueries.insertStubIfAbsent("older", DM)
        db.conversationQueries.applyAck(seq = 1, rev = 1, createdAt = 1_000, id = "older")
        db.conversationQueries.applyAck(seq = 2, rev = 2, createdAt = 9_000, id = CID)
        val before = db.conversationQueries.chatList(ME, archived = 0, folderId = null, unreadOnly = 0, requests = 0, limit = 50)
            .executeAsList().map { it.id }

        db.conversationQueries.setWallpaper("ember", "older")

        assertEquals(
            before,
            db.conversationQueries.chatList(ME, archived = 0, folderId = null, unreadOnly = 0, requests = 0, limit = 50)
                .executeAsList().map { it.id },
            "a background is presentation, not recency — the list it appears in must not move",
        )
    }

    private fun seeded(): SkeinDb {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also(SkeinDb.Schema::create)
        val db = SkeinDb(driver)
        db.conversationQueries.insertStubIfAbsent(CID, DM)
        return db
    }

    private companion object {
        const val CID = "conv1"
        const val ME = "me"
        const val DM = "dm"
    }
}
