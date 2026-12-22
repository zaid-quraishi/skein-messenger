package chat.skein.net

import chat.skein.AppContainer
import chat.skein.platform.TestPlatform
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReactionDecodeTest {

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
                    "id": "srv-400",
                    "sender_id": "peer",
                    "client_id": null,
                    "parent_message_id": "srv-399",
                    "seq": 1,
                    "rev": 11,
                    "type": "text",
                    "body": "a reacted reply",
                    "created_at": "2024-01-01T00:00:00Z",
                    "reactions": [
                      {"user_id": 7, "emoji": "👍"},
                      {"user_id": "8", "emoji": "❤️"}
                    ]
                  },
                  {
                    "id": "srv-401",
                    "sender_id": "peer",
                    "client_id": null,
                    "seq": 2,
                    "rev": 12,
                    "type": "text",
                    "body": "neither key",
                    "created_at": "2024-01-01T00:00:01Z"
                  },
                  {
                    "id": "srv-402",
                    "sender_id": "peer",
                    "client_id": null,
                    "seq": 3,
                    "rev": 13,
                    "type": "text",
                    "body": "an explicitly empty list",
                    "created_at": "2024-01-01T00:00:02Z",
                    "reactions": []
                  },
                  {
                    "id": "srv-403",
                    "sender_id": "peer",
                    "client_id": null,
                    "parent_message_id": null,
                    "seq": 4,
                    "rev": 14,
                    "type": "text",
                    "body": "a present null parent",
                    "created_at": "2024-01-01T00:00:03Z"
                  }
                ],
                "last_rev": 14,
                "last_seq": 4,
                "has_more": false
              }
            ]
          }
        }
    """.trimIndent()

    /**
     * The decode half, independent of [AppContainer]. Row (a)'s first entry carries a bare
     * JSON number `user_id`, which `SkeinJson.isLenient` (Json.kt) parses into a `String`
     * exactly as it does for every other id on this wire — the server emits ids unquoted.
     */
    @Test
    fun `all four reaction and parent shapes decode`() {
        val envelope = SkeinJson.decodeFromString(Envelope.serializer(), syncFixture)
        val response = SkeinJson.decodeFromJsonElement(SyncResponse.serializer(), envelope.d)
        val messages = response.batches.single().messages
        assertEquals(4, messages.size, "no row may take its neighbours down with it")

        val reacted = assertNotNull(messages[0].reactions, "a populated reactions list must decode")
        assertEquals(2, reacted.size)
        assertEquals("7", reacted[0].userId, "a bare JSON number user_id decodes into a String (isLenient)")
        assertEquals("👍", reacted[0].emoji)
        assertEquals("8", reacted[1].userId)
        assertEquals("❤️", reacted[1].emoji, "a variation selector survives the round trip intact")
        assertEquals("srv-399", messages[0].parentMessageId)

        assertNull(messages[1].reactions, "an absent key decodes as null, which IS the empty state")
        assertNull(messages[1].parentMessageId, "an absent parent_message_id is null, not a throw")

        val empty = assertNotNull(messages[2].reactions, "an explicit [] is a list, not a null")
        assertTrue(empty.isEmpty())

        assertNull(messages[3].parentMessageId, "a present null resolves exactly as an absence")
    }

    /**
     * End to end through a real [AppContainer]: decode, `applyBatch` committing all four rows
     * in one transaction, the reaction rows landing beside their message, and `setSyncedRev`
     * moving the cursor past the batch's highest `rev`.
     */
    @Test
    fun `a batch mixing all four shapes commits and advances the cursor`() = runTest {
        val platform = TestPlatform()
        val container = AppContainer(platform)
        container.session.save(token = "t", userId = "me", deviceId = "d1")
        platform.handler = { request ->
            if (request.url.encodedPath.endsWith("/sync")) json(syncFixture) else respondError(HttpStatusCode.NotImplemented)
        }

        container.syncEngine.syncConversation("conv1")

        listOf("srv-400", "srv-401", "srv-402", "srv-403").forEach { serverId ->
            assertNotNull(
                container.write.write { container.db.messageQueries.byServerId(serverId).executeAsOneOrNull() },
                "$serverId must be committed by applyBatch, not left out by a partial-batch failure",
            )
        }

        val conversation = container.write.write { container.db.conversationQueries.byId("conv1").executeAsOne() }
        assertEquals(14L, conversation.last_synced_rev, "setSyncedRev must advance past the batch's highest rev")
        assertEquals(4L, conversation.last_seq)

        // The reactions commit in the same transaction as the row that carried them, keyed on
        // the message's local_id.
        val rows = container.write.write { container.db.reactionQueries.forMessage("srv-400").executeAsList() }
        assertEquals(2, rows.size, "both entries land beside their message")
        assertEquals(setOf("7", "8"), rows.map { it.user_id }.toSet())
        assertEquals("👍", rows.single { it.user_id == "7" }.emoji)

        // The reply's parent survives the upsert, which is what the quote join reads.
        val reply = container.write.write { container.db.messageQueries.byLocalId("srv-400").executeAsOne() }
        assertEquals("srv-399", reply.parent_message_id)

        listOf("srv-401", "srv-402").forEach { id ->
            assertTrue(
                container.write.write { container.db.reactionQueries.forMessage(id).executeAsList() }.isEmpty(),
                "$id carries no reactions, and absent and [] must reach the store identically",
            )
        }
    }

    private fun io.ktor.client.engine.mock.MockRequestHandleScope.json(body: String) = respond(
        content = body,
        status = HttpStatusCode.OK,
        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
    )
}
