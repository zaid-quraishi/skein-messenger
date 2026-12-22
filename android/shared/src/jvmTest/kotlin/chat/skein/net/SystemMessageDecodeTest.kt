package chat.skein.net

import chat.skein.AppContainer
import chat.skein.platform.Notifier
import chat.skein.platform.TestPlatform
import chat.skein.ui.Tick
import chat.skein.ui.toBubble
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SystemMessageDecodeTest {

    /**
     * A batch shaped exactly as the wedge was: a system row at `seq` 1 with a null sender and
     * no `client_id`, and an ordinary text row after it. The text row is the point — it is
     * what the whole conversation loses when the system row takes the batch down.
     */
    private val syncFixture = """
        {
          "v": 1,
          "t": "sync.request",
          "d": {
            "server_time": "2024-01-01T00:00:05Z",
            "batches": [
              {
                "cid": "conv1",
                "messages": [
                  {
                    "id": "srv-100",
                    "sender_id": null,
                    "client_id": null,
                    "seq": 1,
                    "rev": 1,
                    "type": "system",
                    "body": "{\"k\":\"group_created\",\"a\":7,\"v\":\"Sunday football\"}",
                    "created_at": "2024-01-01T00:00:00Z"
                  },
                  {
                    "id": "srv-101",
                    "sender_id": "peer",
                    "client_id": null,
                    "seq": 2,
                    "rev": 2,
                    "type": "text",
                    "body": "hi",
                    "created_at": "2024-01-01T00:00:01Z"
                  }
                ],
                "last_rev": 2,
                "last_seq": 2,
                "has_more": false
              }
            ]
          }
        }
    """.trimIndent()

    private val msgNewFixture = """
        {
          "v": 1,
          "t": "msg.new",
          "cid": "conv9",
          "d": {
            "id": "srv-200",
            "sender_id": null,
            "client_id": null,
            "seq": 1,
            "rev": 1,
            "type": "system",
            "body": "{\"k\":\"member_added\",\"a\":7,\"t\":[42]}",
            "created_at": "2024-01-01T00:00:00Z"
          }
        }
    """.trimIndent()

    /**
     * The premise, pinned rather than asserted. `SkeinJson` sets `ignoreUnknownKeys`,
     * `explicitNulls = false` and `isLenient` — and none of them rescues a non-nullable field
     * receiving `null`. Only `coerceInputValues` would, and it is deliberately not set: it
     * substitutes defaults for real server nulls, which would turn every genuinely absent value
     * into a plausible-looking wrong one.
     *
     * So the field must be nullable.
     */
    @Test
    fun `no SkeinJson tolerance rescues a non-nullable field receiving null`() {
        assertFailsWith<SerializationException> {
            SkeinJson.decodeFromString(RequiredSender.serializer(), """{"sender_id": null}""")
        }
        // Nullable and it decodes. One character, and the difference between a working
        // conversation and one whose sync never moves again.
        assertNull(SkeinJson.decodeFromString(OptionalSender.serializer(), """{"sender_id": null}""").senderId)
    }

    @Test
    fun `a sync response carrying a null sender_id deserialises instead of failing the batch`() {
        val envelope = SkeinJson.decodeFromString(Envelope.serializer(), syncFixture)
        val response = SkeinJson.decodeFromJsonElement(SyncResponse.serializer(), envelope.d)

        val messages = response.batches.single().messages
        assertEquals(2, messages.size, "the system row must not take its neighbours down with it")

        val system = messages.first()
        assertNull(system.senderId, "a system message has no sender — and no sentinel stands in for one")
        assertNull(system.clientId, "a system message carries no client_id")
        assertEquals("system", system.type)
    }

    /**
     * End to end through a real [AppContainer]: the decode, the merge, the counters and the
     * cursor. Together these are the four things the wedge took out.
     */
    @Test
    fun `a system message applies and the cursor advances past its rev`() = runTest {
        val platform = TestPlatform()
        val container = AppContainer(platform)
        container.session.save(token = "t", userId = "me", deviceId = "d1")
        val notifier = RecordingNotifier()
        container.notifier = notifier
        platform.handler = { request ->
            if (request.url.encodedPath.endsWith("/sync")) json(syncFixture) else respondError(HttpStatusCode.NotImplemented)
        }

        container.syncEngine.syncConversation("conv1")

        val system = container.write.write { container.db.messageQueries.byServerId("srv-100").executeAsOneOrNull() }
        assertNotNull(system, "the system message must be committed, not swallowed by runCatching")
        assertNull(system.sender_id, "NULL, never a sentinel: C3 diffs this column byte-for-byte against Postgres")
        assertEquals("system", system.type)
        assertEquals(
            "srv-100",
            system.local_id,
            "with no client_id, local_id falls back to the server id — otherwise the row has no primary key",
        )

        assertNotNull(
            container.write.write { container.db.messageQueries.byServerId("srv-101").executeAsOneOrNull() },
            "the message AFTER the system one is what a wedged batch loses",
        )

        // The wedge itself: the cursor must be past the system message's rev. Frozen at 0,
        // every subsequent pass re-fetches this same batch forever.
        val conversation = container.write.write { container.db.conversationQueries.byId("conv1").executeAsOne() }
        assertEquals(2L, conversation.last_synced_rev, "setSyncedRev never ran while the batch could not decode")
        assertEquals(2L, conversation.last_seq)
    }

    @Test
    fun `a system message is unread but never reaches the notifier`() = runTest {
        val platform = TestPlatform()
        val container = AppContainer(platform)
        container.session.save(token = "t", userId = "me", deviceId = "d1")
        platform.handler = { request ->
            if (request.url.encodedPath.endsWith("/sync")) json(syncFixture) else respondError(HttpStatusCode.NotImplemented)
        }

        container.syncEngine.syncConversation("conv1")

        val unread = container.messages.newestUnread("conv1", "me")
        assertEquals(listOf("srv-101"), unread.map { it.local_id }, "the system row raises no alert")

        // It still counted, though: unread is arithmetic over `seq`, and the system row
        // consumed one. Excluding it from the count would mean counting rows.
        assertEquals(
            2L,
            container.write.write { container.db.conversationQueries.chatList("me", 0, null, 0, 0, 10).executeAsOne().unread },
        )
    }

    @Test
    fun `a system row renders as an inline event rather than a bubble with an unresolved author`() = runTest {
        val platform = TestPlatform()
        val container = AppContainer(platform)
        container.session.save(token = "t", userId = "me", deviceId = "d1")
        platform.handler = { request ->
            if (request.url.encodedPath.endsWith("/sync")) json(syncFixture) else respondError(HttpStatusCode.NotImplemented)
        }

        container.syncEngine.syncConversation("conv1")

        val bubbles = container.write.write { container.db.messageQueries.messagePage("conv1", Long.MAX_VALUE, 50).executeAsList() }
            .map { it.toBubble(peer = null, me = "me") }
            .associateBy { it.localId }

        val system = assertNotNull(bubbles["srv-100"])
        assertTrue(system.system, "a null sender is what makes it an event row")
        assertFalse(system.mine, "an unattributed row is neither mine nor theirs")
        assertEquals(Tick.None, system.tick, "an unattributed row has no receipt state to show")

        assertFalse(assertNotNull(bubbles["srv-101"]).system, "an ordinary message is still a bubble")
    }

    /**
     * The socket half. `SkeinSocket.dispatch` decodes the frame's `d` into a [WireMessage] and
     * `runCatching { … }.getOrNull() ?: return` — so the frame was not merely mishandled, it
     * was discarded without a trace, and the sync that would normally repair a dropped frame
     * was wedged by the same payload.
     */
    @Test
    fun `a msg new frame carrying a null sender decodes and applies`() = runTest {
        val platform = TestPlatform()
        val container = AppContainer(platform)
        container.session.save(token = "t", userId = "me", deviceId = "d1")
        val notifier = RecordingNotifier()
        container.notifier = notifier

        val envelope = SkeinJson.decodeFromString(Envelope.serializer(), msgNewFixture)
        val payload = assertNotNull(envelope.d as? JsonObject)
        val wire = SkeinJson.decodeFromJsonElement(WireMessage.serializer(), payload)
        assertNull(wire.senderId)

        container.applier.apply(SocketEvent.MsgNew(assertNotNull(envelope.cid), wire))

        val row = container.write.write { container.db.messageQueries.byServerId("srv-200").executeAsOneOrNull() }
        assertNotNull(row, "the frame must reach the store rather than being silently dropped")
        assertNull(row.sender_id)
        assertTrue(notifier.posted.isEmpty(), "a system message must not wake a device or post a notification")
    }

    private fun io.ktor.client.engine.mock.MockRequestHandleScope.json(body: String) = respond(
        content = body,
        status = HttpStatusCode.OK,
        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
    )

    /** `WireMessage.senderId` as it was: the shape that wedged every group conversation. */
    @Serializable
    private data class RequiredSender(@SerialName("sender_id") val senderId: String)

    @Serializable
    private data class OptionalSender(@SerialName("sender_id") val senderId: String? = null)

    private class RecordingNotifier : Notifier {
        val posted = mutableListOf<String>()

        override suspend fun postFor(conversationId: String) {
            posted += conversationId
        }

        override suspend fun clear(conversationIds: Collection<String>) = Unit

        override fun clearAll() = Unit

        override fun enterConversation(conversationId: String): Any = Unit

        override fun leaveConversation(token: Any) = Unit
    }
}
