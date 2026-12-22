package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.data.MessageRepository
import chat.skein.net.WireMessage
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `messagePage`'s and `reactionPage`'s `:ceiling` — the parameter jump-to-message added to the
 * hottest query in the client.
 *
 * Every existing caller passes the sentinel `9223372036854775807`, and the whole safety
 * argument for adding a clause to this query is that those callers behave identically. So the
 * sentinel case pins the exact page — every row, in order, pending row included — rather than
 * asserting something weaker like "it returns some rows".
 */
class MessagePageCeilingTest {

    /**
     * The regression pin. The sentinel returns exactly what it returned before the parameter
     * existed: the newest `limit` rows, pending first.
     */
    @Test
    fun `the default sentinel returns exactly the newest page with the pending row leading`() = runTest {
        val c = seeded()

        assertEquals(
            listOf(PENDING, "srv-10", "srv-9", "srv-8", "srv-7"),
            c.page(MessageRepository.NO_CEILING, limit = 5),
            "the ordinary conversation screen's page, unchanged by the ceiling parameter existing",
        )
        // And with no limit in the way: every row of the conversation, newest first.
        assertEquals(11, c.page(MessageRepository.NO_CEILING, limit = 50).size, "ten acknowledged rows and one pending")
    }

    @Test
    fun `a ceiling in the middle returns a window containing the target with rows on both sides`() = runTest {
        val c = seeded()
        val target = 5L
        val limit = 6L

        val window = c.page(ceiling = target + limit / 2, limit = limit)

        val index = window.indexOf("srv-$target")
        assertTrue(index >= 0, "the window must contain the row the jump is aimed at: $window")
        assertTrue(index > 0, "with newer messages above it, so it does not read as the start of the conversation")
        assertTrue(index < window.lastIndex, "and older ones below it")
        assertEquals(listOf("srv-8", "srv-7", "srv-6", "srv-5", "srv-4", "srv-3"), window, "a contiguous run, newest first")
    }

    @Test
    fun `a ceiling above the newest acknowledged seq is the default window, and one below the oldest is short`() = runTest {
        val c = seeded()

        val acknowledged = c.page(MessageRepository.NO_CEILING, limit = 50).filterNot { it == PENDING }
        assertEquals(acknowledged, c.page(ceiling = 10_000, limit = 50), "above max(seq), the ceiling stops constraining anything")
        assertEquals(
            listOf(PENDING) + acknowledged,
            c.page(MessageRepository.NO_CEILING, limit = 50),
            "the pending row is admitted by the SENTINEL alone — any finite ceiling excludes it, until releaseCeiling()",
        )

        assertEquals(listOf("srv-2", "srv-1"), c.page(ceiling = 2, limit = 50), "near the oldest it is the target and everything below")
        assertEquals(emptyList(), c.page(ceiling = 0, limit = 50), "and below the whole conversation it is empty, not wrapped")
    }

    @Test
    fun `reactionPage returns chips for exactly the rows messagePage returned, at every ceiling`() = runTest {
        val c = seeded()
        c.write.write {
            c.db.reactionQueries.upsertOne("srv-9", "u1", "👍")
            c.db.reactionQueries.upsertOne("srv-5", "u1", "❤️")
            c.db.reactionQueries.upsertOne("srv-2", "u2", "😂")
        }

        listOf(MessageRepository.NO_CEILING, 6L, 1L).forEach { ceiling ->
            val window = c.page(ceiling, limit = 50).toSet()
            val chipped = c.db.reactionQueries.reactionPage("me", CID, ceiling, 50).executeAsList().map { it.local_id }.toSet()

            assertTrue(chipped.all { it in window }, "at ceiling $ceiling a chip came from outside the message window: $chipped")
            assertEquals(
                window.filter { it in REACTED }.toSet(),
                chipped,
                "at ceiling $ceiling every reacted row IN the window must have its chips — the two windows are literally the same rows",
            )
        }
    }

    // --- fixtures ---------------------------------------------------------------

    /** Ten acknowledged rows, `seq` 1..10, plus one pending row this device composed. */
    private suspend fun seeded(): AppContainer {
        val c = AppContainer(TestPlatform()).also { it.session.save(token = "t", userId = "me", deviceId = "d1") }
        c.messages.applyServerMessages(
            CID,
            (1..10).map { seq ->
                WireMessage(
                    id = "srv-$seq",
                    senderId = "peer",
                    seq = seq.toLong(),
                    rev = seq.toLong(),
                    type = "text",
                    body = "message $seq",
                    createdAt = "2026-08-09T10:00:%02d.000Z".format(seq),
                )
            },
        )
        c.write.write { c.db.messageQueries.insertPending(PENDING, CID, "me", null, "still sending", 9_000) }
        return c
    }

    private fun AppContainer.page(ceiling: Long, limit: Long): List<String> =
        db.messageQueries.messagePage(CID, ceiling, limit).executeAsList().map { it.local_id }

    private companion object {
        const val CID = "conv1"
        const val PENDING = "client-pending"
        val REACTED = setOf("srv-9", "srv-5", "srv-2")
    }
}
