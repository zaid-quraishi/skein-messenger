package chat.skein.debug

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import chat.skein.db.SkeinDb
import chat.skein.db.applySkeinPragmas
import chat.skein.platform.Clock
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClockOffsetTest {

    @BeforeTest
    fun reset() {
        ClockOffset.set(0)
    }

    @AfterTest
    fun resetAfter() {
        ClockOffset.set(0)
    }

    private fun freshDb(): SkeinDb {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        SkeinDb.Schema.create(driver)
        driver.applySkeinPragmas()
        return SkeinDb(driver)
    }

    @Test
    fun `an offset shifts local_created_at but never touches seq`() {
        val real = object : Clock {
            var millis = 1_000_000L
            override fun nowMillis() = millis
        }
        val offsetClock = real.withDebugOffset()
        val db = freshDb()
        db.conversationQueries.insertStubIfAbsent("conv1", "dm")

        db.messageQueries.insertPending("a", "conv1", "me", null, "first", offsetClock.nowMillis())
        val aBefore = db.messageQueries.byLocalId("a").executeAsOne()
        assertNull(aBefore.seq, "still pending — nothing about this test uses an acked row yet")

        val offsetMillis = 3_600_000L // +1h
        ClockOffset.set(offsetMillis)
        db.messageQueries.insertPending("b", "conv1", "me", null, "second", offsetClock.nowMillis())
        val b = db.messageQueries.byLocalId("b").executeAsOne()

        assertTrue(
            b.local_created_at - aBefore.local_created_at >= offsetMillis,
            "the offset must show up in local_created_at: a=${aBefore.local_created_at} b=${b.local_created_at}",
        )

        // Acknowledge both from the "server" with a seq order that deliberately CONTRADICTS
        // compose order (b, composed later under the offset, gets the LOWER seq) — proving the
        // offset that just skewed local_created_at has no code path into seq at all: seq is
        // exclusively server-assigned and is preserved exactly as handed down, regardless of
        // what the local clock was doing.
        db.messageQueries.upsertFromServer(
            localId = "b", serverId = "srv-b", cid = "conv1", senderId = "me", parentId = null,
            seq = 1, rev = 1, type = "text", body = "second", createdAt = 500,
            localCreatedAt = b.local_created_at, editedAt = null, deletedAt = null,
        )
        db.messageQueries.upsertFromServer(
            localId = "a", serverId = "srv-a", cid = "conv1", senderId = "me", parentId = null,
            seq = 2, rev = 2, type = "text", body = "first", createdAt = 600,
            localCreatedAt = aBefore.local_created_at, editedAt = null, deletedAt = null,
        )

        assertEquals(1L, db.messageQueries.byLocalId("b").executeAsOne().seq, "seq is untouched by the clock offset")
        assertEquals(2L, db.messageQueries.byLocalId("a").executeAsOne().seq, "seq is untouched by the clock offset")
    }
}
