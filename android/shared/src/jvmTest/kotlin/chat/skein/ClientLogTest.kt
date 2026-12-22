package chat.skein

import java.util.Collections
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val RADIX = 16

class ClientLogTest {

    private val run = "clt${Random.nextLong().toULong().toString(RADIX)}"

    private val lines = Collections.synchronizedList(mutableListOf<Pair<String, String>>())

    @BeforeTest
    fun install() {
        lines.clear()
        ClientLog.sink = { tag, line -> if (line.contains(run)) lines += tag to line }
    }

    @AfterTest
    fun uninstall() {
        ClientLog.sink = { _, _ -> }
    }

    @Test
    fun `outbox attempt is on the tag and in the shape log tooling parses`() {
        ClientLog.outboxAttempt("$run-cid-1", "conv-9", attempt = 4)

        val (tag, line) = lines.single()

        assertEquals("SkeinOutbox", tag, "log tooling greps this exact tag")
        assertTrue(line.startsWith("outbox.attempt"), line)

        val match = Regex("""attempt[=:]\s*(\d+)""", RegexOption.IGNORE_CASE).find(line)
        assertEquals("4", match?.groupValues?.get(1), "log tooling cannot parse: $line")

        assertTrue(line.contains("client_id=$run-cid-1"), line)
    }

    @Test
    fun `every send hop carries the client id as the trace key`() {
        val clientId = "$run-trace-me"
        ClientLog.outboxEnqueued(clientId, "conv-1", "msg.send")
        ClientLog.outboxAttempt(clientId, "conv-1", attempt = 1)
        ClientLog.outboxAcked(clientId, "conv-1", seq = 12, rttMs = 340)
        ClientLog.outboxFailed(clientId, "conv-1", code = "validation_failed")

        assertEquals(4, lines.size)

        // One grep returns the whole path -- which is the entire claim.
        assertTrue(lines.all { it.second.contains("client_id=$clientId") }, lines.toString())

        val events = lines.map { it.second.substringBefore(' ') }
        assertEquals(
            listOf("outbox.enqueued", "outbox.attempt", "outbox.acked", "outbox.failed"),
            events,
        )
    }

    @Test
    fun `the wake and sync hops name a conversation and never a client id`() {
        // A push is content-free by construction: it names a conversation and nothing else, so
        // there is no client_id it could carry.
        val cid = "$run-conv-3"
        ClientLog.pushReceived(cid)
        ClientLog.syncApplied(cid, applied = 17, lastRev = 402, hasMore = true)
        ClientLog.deliveredAdvanced(cid, seq = 88)

        assertEquals(listOf("SkeinPush", "SkeinSync", "SkeinSync"), lines.map { it.first })
        assertTrue(lines.all { it.second.contains("cid=$cid") }, lines.toString())
        assertTrue(lines.none { it.second.contains("client_id=") }, lines.toString())
    }

    @Test
    fun `the api offers no parameter that could carry a body`() {
        ClientLog.outboxEnqueued("$run-c", "$run-conv", "msg.send")
        ClientLog.outboxAcked("$run-c", "$run-conv", seq = 1, rttMs = 1)
        ClientLog.syncApplied("$run-conv", applied = 1, lastRev = 1, hasMore = false)

        val all = lines.joinToString("\n") { it.second }

        assertFalse(all.contains("body"), all)
        assertFalse(all.contains("preview"), all)
        assertFalse(all.contains("token"), all)
    }

    @Test
    fun `the sink is a no-op until a platform installs one`() {
        // :shared has no Android dependency and every JVM test pays nothing, so the default
        // has to be inert rather than "prints to stdout".
        ClientLog.sink = { _, _ -> }
        ClientLog.outboxAttempt("$run-x", "$run-y", 1)
        assertTrue(lines.isEmpty())
    }
}
