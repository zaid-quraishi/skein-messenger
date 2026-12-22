package chat.skein.data

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import chat.skein.AppContainer
import chat.skein.db.SkeinDb
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** One handset, one account's copy of itself — the invariant `skein.db` never had. */
class LocalStoreWipeTest {

    // --- raw-SQL helpers ------------------------------------------------------
    // The driver rather than the generated queries, because the point of the first case is to
    // know NOTHING about which tables exist. A generated query is a hard-coded table name
    // wearing a Kotlin name.

    private fun SqlDriver.rows(sql: String, columns: Int): List<List<String?>> = executeQuery(
        identifier = null,
        sql = sql,
        mapper = { cursor ->
            val out = mutableListOf<List<String?>>()
            while (cursor.next().value) {
                out += (0 until columns).map { cursor.getString(it) }
            }
            QueryResult.Value(out.toList())
        },
        parameters = 0,
    ).value

    private fun SqlDriver.count(table: String): Long = rows("SELECT count(*) FROM \"$table\"", 1).single().single()!!.toLong()

    /**
     * The tables a wipe is answerable for: everything SQLite knows about, minus its own
     * bookkeeping and minus [EXEMPT].
     */
    private fun SqlDriver.wipeableTables(): List<String> = rows("SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name", 1)
        .map { it.single()!! }
        .filterNot { it.startsWith("sqlite_") || it.startsWith("message_fts") || it in EXEMPT }

    /**
     * One row into [table], derived from its own `PRAGMA table_info`.
     *
     * Nullable columns are left NULL, and that is not laziness. Filling every column produced
     * a `message` row with a body AND a `deleted_at`, which is a state the app never writes:
     * `message_fts_ai` declines to index it (`WHEN … deleted_at IS NULL`) while
     * `message_fts_ad` still issues a `'delete'` for it on the way out, and FTS5 answers
     * `SQLITE_CORRUPT_VTAB`. A generic seeder has no business inventing rows the schema's own
     * triggers disagree about — NOT NULL and primary-key columns are the only ones it must
     * fill for the insert to be accepted.
     */
    private fun SqlDriver.seedOneRow(table: String) {
        val columns = rows("PRAGMA table_info(\"$table\")", 6).map {
            Triple(it[1]!!, (it[2] ?: "").uppercase(), it[3] == "1" || it[5] != "0")
        }
        val names = columns.joinToString(", ") { "\"" + it.first + "\"" }
        val values = columns.joinToString(", ") { (_, type, required) ->
            when {
                !required -> "NULL"
                type.startsWith("INT") -> "1"
                type.startsWith("REAL") || type.startsWith("FLOA") || type.startsWith("DOUB") -> "1.0"
                type.startsWith("BLOB") -> "x'00'"
                else -> "'seed'"
            }
        }
        execute(null, "INSERT INTO \"$table\" ($names) VALUES ($values)", 0)
    }

    private fun store(platform: TestPlatform): Pair<LocalStore, SqlDriver> {
        val driver = platform.sqlDriver()
        val db = SkeinDb(driver)
        return LocalStore(db, TransactionRunner(db, Dispatchers.Unconfined), platform.media) to driver
    }

    @Test
    fun `every table the schema declares is empty after a wipe`() = runTest {
        val platform = TestPlatform()
        val (local, driver) = store(platform)

        val tables = driver.wipeableTables()
        assertTrue(tables.size > 15, "the schema should have found its tables — got $tables")
        tables.forEach { driver.seedOneRow(it) }
        tables.forEach { assertEquals(1L, driver.count(it), "seeding $it did not take, so its assertion below proves nothing") }

        local.wipe()

        val survivors = tables.filter { driver.count(it) > 0 }
        assertEquals(
            emptyList(),
            survivors,
            "these tables outlived a wipe — add each to Wipe.sq, or to EXEMPT with its reason; " +
                "a missed table is a readable copy of the previous account",
        )
    }

    /**
     * The other half of the same rule, and the one a "wipe everything" written for simplicity
     * would quietly destroy: the pause, the wallpaper and `force_relay_calls` are statements
     * about THIS HANDSET made by the person holding it, true of no account at all.
     * `SessionStoreClearTest` owns that division key by key; this asserts the wipe does not
     * reach into the table at all.
     */
    @Test
    fun `the handset's own settings are not the account's, and a wipe does not touch them`() = runTest {
        val platform = TestPlatform()
        val (local, driver) = store(platform)
        driver.execute(null, "INSERT INTO sync_state(key, value) VALUES ('force_relay_calls', '1')", 0)

        local.wipe()

        assertEquals(1L, driver.count("sync_state"), "a wipe that took the relay setting with it would be the fail-OPEN direction")
    }

    /**
     * The bytes, in all four flat directories this app writes the ACCOUNT's to. A wipe that
     * emptied the database and left the photographs is a wipe whose dialog lies.
     */
    @Test
    fun `a wipe deletes the account's files as well as its rows, and the catalog's bytes stay`() = runTest {
        val platform = TestPlatform()
        val (local, _) = store(platform)
        val cache = platform.media.cacheDir()
        val sticker = "$cache/stickers/pack-1.png"
        val files = listOf(
            platform.media.outboxDir() + "/staged-photo",
            cache + "/srv-1",
            cache + "/stories/9",
            MediaPaths.exports(platform.media) + "/chat-with-alice.txt",
        )
        (files + sticker).onEach { path -> File(path).also { it.parentFile?.mkdirs() }.writeBytes(ByteArray(8)) }

        local.wipe()

        files.forEach { assertFalse(File(it).exists(), "$it outlived the wipe") }
        assertTrue(File(sticker).exists(), "the sticker cache is the catalog's, not the account's")
    }

    /**
     * The rows and the account's `sync_state` keys are one transaction, which is what
     * `LocalStore.wipe`'s `inSameTransaction` parameter exists for and what this proves by
     * killing the second half.
     */
    @Test
    fun `a failure while clearing the account's keys takes the row deletes back with it`() = runTest {
        val platform = TestPlatform()
        val (local, driver) = store(platform)
        driver.seedOneRow("conversation")

        assertFailsWith<IllegalStateException> { local.wipe { error("the process died here") } }

        assertEquals(1L, driver.count("conversation"), "the deletes committed without the keys — the two are not one transaction")
    }

    /**
     * Signing out, end to end through the container the app actually builds — and including
     * the search index, which no `DELETE` in `Wipe.sq` names.
     */
    @Test
    fun `signing out takes the account's conversations with it`() = runTest {
        val platform = TestPlatform()
        platform.handler = { respond("", HttpStatusCode.NoContent) }
        val c = AppContainer(platform)
        c.session.save(token = "t", userId = "alice", deviceId = "d1")
        seedOneConversation(c)

        withContext(Dispatchers.Default) { c.devices.signOut() }

        assertEquals(emptyList(), c.chatList(), "the chat list the next person sees")
        assertEquals(
            0L,
            platform.sqlDriver()
                .rows("SELECT count(*) FROM message_fts WHERE message_fts MATCH 'ratatouille'", 1)
                .single().single()!!.toLong(),
            "the FTS index kept the body after the message went — search would find a signed-out account's messages",
        )
    }

    /**
     * The backstop, and the case the reported defect actually needed. Signing out is supposed
     * to have wiped already; this holds when it did not — a process killed between the revoke
     * and the wipe, a `401` that cleared the credential and deliberately kept the outbox, a
     * device revoked from the browser. All of them leave a handset holding an account nobody
     * is signed into, and `save()` is the last moment before a chat list draws.
     */
    @Test
    fun `signing in as a different user starts from an empty store`() = runTest {
        val platform = TestPlatform()
        val c = AppContainer(platform)
        c.session.save(token = "t", userId = "alice", deviceId = "d1")
        seedOneConversation(c)

        c.session.save(token = "t2", userId = "bob", deviceId = "d2")

        assertEquals(emptyList(), c.chatList(), "bob was shown alice's chat list")
        assertEquals("bob", c.session.peek()?.userId, "and is signed in regardless")
    }

    /**
     * The same case with the id a brand-new signup actually arrives with.
     *
     * `AuthViewModel.verify()` saves `response.user?.id ?: ""` because a new account has no
     * user row until the profile step. Treating blank as "same account, nothing to do" is
     * precisely how the live defect survived: the new account's very first write would have
     * been the one that spared the old account's rows.
     */
    @Test
    fun `a brand-new signup, which has no user id yet, also starts from an empty store`() = runTest {
        val platform = TestPlatform()
        val c = AppContainer(platform)
        c.session.save(token = "t", userId = "alice", deviceId = "d1")
        seedOneConversation(c)

        c.session.save(token = "t2", userId = "", deviceId = "d2")

        assertEquals(emptyList(), c.chatList(), "the emulator's symptom, in one assertion")
    }

    /**
     * And the behaviour that must NOT change, which is why this is an id comparison rather
     * than a wipe on every `save()`: re-authenticating as the same person on the same handset
     * keeps their history and their unsent outbox.
     */
    @Test
    fun `re-authenticating as the same user after a 401 keeps the history and the outbox`() = runTest {
        val platform = TestPlatform()
        val c = AppContainer(platform)
        c.session.save(token = "t", userId = "alice", deviceId = "d1")
        seedOneConversation(c)

        c.session.clear()
        c.session.save(token = "fresh", userId = "alice", deviceId = "d1")

        assertEquals(listOf("conv1"), c.chatList(), "a 401 and a re-auth must not cost alice her messages")
    }

    /**
     * The hole the id comparison had, and the reason `store_owner_id` is not `user_id`.
     *
     * Two of the three paths the backstop was written for — a `401`, and a device revoked from
     * another device — reach a new sign-in THROUGH `clear()`. Compared against `user_id`,
     * which `clear()` removes, the check found nothing to compare in exactly those cases and
     * waved the next account straight past: bob signs in on a handset alice is still all over
     * and gets alice's chat list, with no sign-out anywhere in the story. The owner key
     * outlives `clear()` precisely so this case has something to fail on.
     */
    @Test
    fun `signing in as a different user after a 401 still starts from an empty store`() = runTest {
        val platform = TestPlatform()
        val c = AppContainer(platform)
        c.session.save(token = "t", userId = "alice", deviceId = "d1")
        seedOneConversation(c)

        c.session.clear()
        c.session.save(token = "t2", userId = "bob", deviceId = "d2")

        assertEquals(emptyList(), c.chatList(), "bob was shown alice's chat list, with only a 401 between them")
    }

    /**
     * A signup is not an account switch, and this is the half-second where it looked like one.
     * `AuthViewModel.verify()` saves `""`, `completeProfile()` saves the real id one screen
     * later — so a comparison that treats `"" -> "u_bob"` as a different owner fires a full
     * `endSession()` through the middle of every new signup on the platform: the deletes, the
     * media purge, and a `_session.value = null` that `AppContainer`'s collector answers with
     * `socket.disconnect()`, clearing `wanted` immediately before `boot()` sets it again.
     */
    @Test
    fun `completing a brand-new signup's profile is not an account switch`() = runTest {
        val platform = TestPlatform()
        val c = AppContainer(platform)
        c.session.save(token = "t", userId = "", deviceId = "d1")
        seedOneConversation(c)

        c.session.save(token = "t", userId = "alice", deviceId = "d1")

        assertEquals(listOf("conv1"), c.chatList(), "the profile step wiped a store that had just been filled for the same person")
    }

    /**
     * The drainer stops before the transaction opens.
     *
     * `Sender.applyMessageAck` writes a message row back through `upsertFromServer` in its own
     * transaction, with no idea a session ended while its request was in the air. Order is the
     * whole of the fix, so order is what this asserts: `quiesce` is handed a store that still
     * has the rows in it, which can only be true if it ran first.
     */
    @Test
    fun `the drainer is stopped before the wipe transaction opens`() = runTest {
        val platform = TestPlatform()
        val driver = platform.sqlDriver()
        val db = SkeinDb(driver)
        val write = TransactionRunner(db, Dispatchers.Unconfined)
        var conversationsWhenStopped: Long? = null
        // Named, not a trailing lambda: `SessionStore`'s last constructor parameter is now
        // `onSessionEnded`, not `quiesce`, and a trailing lambda binds to whichever one is last
        // — silently measuring the count after the wipe instead of before it, which is
        // precisely the ordering this test exists to falsify.
        val session = SessionStore(db, write, LocalStore(db, write, platform.media), quiesce = {
            conversationsWhenStopped = driver.count("conversation")
        })
        write.transaction { db.conversationQueries.insertStubIfAbsent("conv1", "dm") }

        session.endSession()

        assertEquals(1L, conversationsWhenStopped, "the wipe had already run — stopping the drainer after it is stopping it too late")
    }

    /** What the chat list would draw, which is the surface the defect was seen on. */
    private suspend fun AppContainer.chatList(): List<String> = conversations.chatListFlow("alice").first().map { it.id }

    /** One conversation, one contact and one message — the shape the emulator drew. */
    private suspend fun seedOneConversation(c: AppContainer) {
        c.write.transaction {
            c.db.conversationQueries.insertStubIfAbsent("conv1", "dm")
            c.db.userQueries.upsertUser("alice", "alice", "Alice", null, null, 0L)
            c.db.messageQueries.insertPending("m1", "conv1", "alice", null, "ratatouille tonight", 500)
        }
        assertEquals(listOf("conv1"), c.chatList(), "the seed did not take, so the assertions after it prove nothing")
    }

    private companion object {
        val EXEMPT = setOf("sync_state", "sticker_pack", "sticker")
    }
}
