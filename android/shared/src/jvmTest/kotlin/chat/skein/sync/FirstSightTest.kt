package chat.skein.sync

import chat.skein.AppContainer
import chat.skein.db.MessagePage
import chat.skein.net.SkeinJson
import chat.skein.net.SocketEvent
import chat.skein.net.WireMessage
import chat.skein.platform.TestPlatform
import chat.skein.ui.Tick
import chat.skein.ui.TickWatermarks
import chat.skein.ui.toBubble
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * First sight of an unknown conversation and the roster follow-up, driven end to end through a
 * real [AppContainer] and a scripted transport.
 */
class FirstSightTest {

    private class Script {
        val paths = mutableListOf<String>()
        var delta = """{"conversations":[],"users":[],"removed":[],"badge":0}"""
        var roster = """{"participants":[],"users":[]}"""

        /** An empty terminal batch: the gap repair runs and finds nothing to add. */
        var sync = """{"v":1,"t":"sync.request","d":{"batches":[{"cid":"g1","last_rev":2,"last_seq":2}]}}"""
    }

    private fun harness(script: Script): AppContainer {
        val platform = TestPlatform()
        platform.handler = { request ->
            val path = request.url.encodedPath
            script.paths += path
            val body = when {
                path.endsWith("/participants") -> script.roster
                path.endsWith("/conversations") -> script.delta
                path.endsWith("/sync") -> script.sync
                else -> null
            }
            if (body == null) {
                respondError(HttpStatusCode.NotImplemented)
            } else {
                respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
            }
        }
        return AppContainer(platform)
    }

    @Test
    fun `a msg new for an unknown conversation triggers a metadata delta that corrects the stub`() = runTest {
        val script = Script()
        script.delta = """
            {"conversations":[{"id":"g1","type":"group","title":"Sunday football","last_seq":2,"last_rev":2,
                               "member_count":3,"min_read_seq":0,"min_delivered_seq":0,"participants":[]}],
             "users":[],"removed":[],"badge":0,"next_since":"2024-01-01T00:00:00Z"}
        """.trimIndent()
        script.roster = """
            {"participants":[{"user_id":"7","role":"admin","joined_at":"2024-01-01T00:00:00Z"},
                             {"user_id":"42","role":"member","joined_at":"2024-01-01T00:00:00Z"},
                             {"user_id":"me","role":"member","joined_at":"2024-01-02T00:00:00Z"}],
             "users":[{"id":"7","username":"ravi_k","display_name":"Ravi"}]}
        """.trimIndent()
        val c = harness(script)
        c.session.save(token = "t", userId = "me", deviceId = "d1")

        val wire = SkeinJson.decodeFromString(
            WireMessage.serializer(),
            """{"id":"srv-1","sender_id":"7","seq":2,"rev":2,"type":"text","body":"hi","created_at":"2024-01-01T00:00:00Z"}""",
        )
        c.applier.apply(SocketEvent.MsgNew("g1", wire))

        val row = assertNotNull(c.write.write { c.db.conversationQueries.byId("g1").executeAsOneOrNull() })
        assertEquals("group", row.type, "the stub's `dm` is a placeholder for exactly one round trip")
        assertEquals("Sunday football", row.title)
        assertEquals(3L, row.member_count)
        // …and the delta reporting a group it has never seen pulls the roster with it.
        assertTrue(script.paths.any { it.endsWith("/conversations/g1/participants") }, "first sight fetches the roster once")
        assertEquals(
            setOf("7", "42", "me"),
            c.write.write { c.db.participantQueries.byConversation("g1").executeAsList() }.map { it.user_id }.toSet(),
        )
    }

    /**
     * A frame for a conversation this device already holds costs no metadata or roster request:
     * the repair is for first sight, not for every message. What it does cost — deliberately —
     * is the delivered-watermark post: a device that stays connected all day must acknowledge
     * live deliveries as they land, not at its next full sync, or the sender's second tick
     * waits on an unrelated event.
     */
    @Test
    fun `a msg new for a known conversation posts delivered and nothing else`() = runTest {
        val script = Script()
        val c = harness(script)
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.write.write { c.db.conversationQueries.insertStubIfAbsent("g1", "group") }

        val wire = SkeinJson.decodeFromString(
            WireMessage.serializer(),
            """{"id":"srv-1","sender_id":"7","seq":1,"rev":1,"type":"text","body":"hi","created_at":"2024-01-01T00:00:00Z"}""",
        )
        c.applier.apply(SocketEvent.MsgNew("g1", wire))

        assertEquals(1, script.paths.size, "exactly one request: the delivered watermark")
        assertTrue(script.paths.single().endsWith("/conversations/g1/delivered"))
    }

    /**
     * A failed roster fetch leaves `member_count` at 0 — which *is* the condition that asks
     * for it again on the next delta. The retry is the existing mechanism, not a new one, and
     * the conversation is otherwise fully usable in the meantime.
     */
    @Test
    fun `a failed roster fetch neither throws nor blocks the delta`() = runTest {
        val platform = TestPlatform()
        platform.handler = { request ->
            if (request.url.encodedPath.endsWith("/participants")) {
                respondError(HttpStatusCode.InternalServerError)
            } else {
                respond(
                    """{"conversations":[{"id":"g1","type":"group","title":"T","member_count":3}],
                        "users":[],"removed":[],"badge":0}""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            }
        }
        val c = AppContainer(platform)
        c.session.save(token = "t", userId = "me", deviceId = "d1")

        c.syncEngine.refreshConversations()

        val row = assertNotNull(c.write.write { c.db.conversationQueries.byId("g1").executeAsOneOrNull() })
        assertEquals("group", row.type, "the conversation still landed")
        assertEquals(3L, row.member_count, "the server's count is authoritative even with no local roster")
    }

    /**
     * The tick branch. `peerWatermarks` is `user_id != :me LIMIT 1` — right for a DM,
     * arbitrary for a group, where it would pick whichever of up to five hundred members
     * SQLite happened to return. The arithmetic on both sides is identical.
     */
    @Test
    fun `group ticks derive from the aggregate and dm ticks from the peer row`() = runTest {
        val c = harness(Script())
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.write.write {
            c.db.conversationQueries.insertStubIfAbsent("g1", "group")
            c.db.conversationQueries.applyTicks(readSeq = 455, deliveredSeq = 461, id = "g1")
            // The member `peerWatermarks` would have picked instead: far ahead of the MIN.
            c.db.participantQueries.upsertRosterMember("g1", "peer", "member", 1L)
            c.db.participantQueries.setDelivered(999, 1L, "g1", "peer")
            c.db.participantQueries.setRead(999, 1L, "g1", "peer")
            c.db.messageQueries.insertPending("m460", "g1", "me", null, "x", 1)
            c.db.messageQueries.upsertFromServer(
                localId = "m460",
                serverId = "srv-460",
                cid = "g1",
                senderId = "me",
                parentId = null,
                seq = 460,
                rev = 460,
                type = "text",
                body = "x",
                createdAt = 1,
                localCreatedAt = 1,
                editedAt = null,
                deletedAt = null,
            )
        }
        val row: MessagePage = c.write.write { c.db.messageQueries.messagePage("g1", Long.MAX_VALUE, 10).executeAsList() }.single()
        val conversation = assertNotNull(c.write.write { c.db.conversationQueries.byId("g1").executeAsOneOrNull() })

        // The group arm, as ViewModels composes it.
        val groupTicks = TickWatermarks(conversation.min_read_seq, conversation.min_delivered_seq)
        assertEquals(
            Tick.Delivered,
            row.toBubble(groupTicks, me = "me").tick,
            "delivered (min 461 ≥ 460) but not read (min 455 < 460) — group ticks are the minimum",
        )

        // The DM arm, which would have called this message read on one member's word.
        val peer = assertNotNull(c.write.write { c.db.participantQueries.peerWatermarks("g1", "me").executeAsOneOrNull() })
        assertEquals(Tick.Read, row.toBubble(TickWatermarks(peer.last_read_seq, peer.last_delivered_seq), me = "me").tick)
    }
}
