package chat.skein.net

import chat.skein.ClientLog
import chat.skein.data.LocalStore
import chat.skein.data.SessionStore
import chat.skein.data.TransactionRunner
import chat.skein.db.SkeinDb
import chat.skein.platform.Clock
import chat.skein.platform.JvmPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SocketReconnectNowTest {

    private val lines = mutableListOf<String>()

    @BeforeTest
    fun install() {
        lines.clear()
        ClientLog.sink = { _, line -> lines += line }
    }

    @AfterTest
    fun uninstall() {
        ClientLog.sink = { _, _ -> }
    }

    private fun socket(scope: TestScope): SkeinSocket {
        val platform = JvmPlatform()
        val db = SkeinDb(platform.sqlDriver())
        val write = TransactionRunner(db, Dispatchers.Unconfined)
        val session = SessionStore(db, write, LocalStore(db, write, platform.media))
        val endpoints = SkeinEndpoints()
        val http = buildHttpClient(platform.httpEngine(), session)
        return SkeinSocket(scope, http, SkeinApi(http, endpoints), endpoints, session, Clock { 0L })
    }

    private fun attempts() = lines.count { it.contains("no session") }

    @Test
    fun `a network trigger does not start a socket nobody asked for`() = runTest {
        val socket = socket(this)

        socket.reconnectNow()
        runCurrent()

        assertTrue(lines.isEmpty(), "nothing ever called connect(); a network event must not conjure a session: $lines")
    }

    @Test
    fun `a socket dropped for the background is not resurrected by a network trigger`() = runTest {
        val socket = socket(this)

        // The real sequence: ON_STOP's grace expires and drops the connection, then the radio
        // reports validated connectivity while the app is still in the background.
        socket.connect()
        socket.disconnect()
        socket.reconnectNow()
        advanceUntilIdle()

        assertEquals(0, attempts(), "backgrounded means backgrounded — the socket must stay down: $lines")
    }

    @Test
    fun `a loop that gave up for good is not restarted on every network change`() = runTest {
        val socket = socket(this)

        socket.connect()
        advanceUntilIdle()
        assertEquals(1, attempts(), "the loop should have refused exactly once and stopped: $lines")

        // Unauthenticated devices see this callback as often as any other, and a flapping
        // radio would otherwise re-run the whole refusal every two seconds forever.
        repeat(3) { socket.reconnectNow() }
        advanceUntilIdle()

        assertEquals(1, attempts(), "a fatal exit is permanent until something calls connect() again: $lines")
    }
}
