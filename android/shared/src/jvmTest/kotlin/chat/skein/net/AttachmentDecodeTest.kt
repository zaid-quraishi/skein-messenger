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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class AttachmentDecodeTest {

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
                    "id": "srv-300",
                    "sender_id": "peer",
                    "client_id": null,
                    "seq": 1,
                    "rev": 1,
                    "type": "media",
                    "body": null,
                    "created_at": "2024-01-01T00:00:00Z",
                    "attachment": {
                      "id": 4471, "kind": "image", "mime": "image/jpeg", "size": 486112,
                      "width": 2048, "height": 2731, "duration_ms": null,
                      "blurhash": "LEHV6nWB2yk8pyo0adR*", "evicted": false
                    }
                  },
                  {
                    "id": "srv-301",
                    "sender_id": "peer",
                    "client_id": null,
                    "seq": 2,
                    "rev": 2,
                    "type": "voice",
                    "body": null,
                    "created_at": "2024-01-01T00:00:01Z",
                    "attachment": {
                      "id": 4472, "kind": "voice", "mime": "audio/ogg", "size": 220480,
                      "duration_ms": 90000, "evicted": false
                    }
                  },
                  {
                    "id": "srv-302",
                    "sender_id": "peer",
                    "client_id": null,
                    "seq": 3,
                    "rev": 3,
                    "type": "text",
                    "body": "no attachment key on a text row",
                    "created_at": "2024-01-01T00:00:02Z"
                  },
                  {
                    "id": "srv-303",
                    "sender_id": "peer",
                    "client_id": null,
                    "seq": 4,
                    "rev": 4,
                    "type": "media",
                    "body": null,
                    "created_at": "2024-01-01T00:00:03Z",
                    "attachment": {
                      "id": 4473, "kind": "image", "mime": "image/png", "size": 91044,
                      "width": 800, "height": 600,
                      "blurhash": "LKN]Rv%2Tw=w]~RBVZRi};RPxuwH"
                    }
                  }
                ],
                "last_rev": 4,
                "last_seq": 4,
                "has_more": false
              }
            ]
          }
        }
    """.trimIndent()

    /**
     * The decode half, independent of [AppContainer]: all four `attachment` shapes parse, and
     * every optional field absent from the JSON resolves to its Kotlin default instead of
     * throwing — the property [WireAttachment]'s doc comment exists to pin down.
     */
    @Test
    fun `all four attachment shapes decode`() {
        val envelope = SkeinJson.decodeFromString(Envelope.serializer(), syncFixture)
        val response = SkeinJson.decodeFromJsonElement(SyncResponse.serializer(), envelope.d)
        val messages = response.batches.single().messages
        assertEquals(4, messages.size, "no row may take its neighbours down with it")

        val media = assertNotNull(messages[0].attachment, "a fully-populated attachment object must decode")
        assertEquals("4471", media.id, "a bare JSON number id decodes into a String (isLenient)")
        assertEquals("image", media.kind)
        assertEquals("image/jpeg", media.mime)
        assertEquals(486_112L, media.size)
        assertEquals(2048L, media.width)
        assertEquals(2731L, media.height)
        assertNull(media.durationMs, "an image has no duration")
        assertEquals("LEHV6nWB2yk8pyo0adR*", media.blurhash)
        assertFalse(media.evicted)

        val voice = assertNotNull(messages[1].attachment, "a voice row's attachment must still decode")
        assertNull(voice.width, "a voice attachment omits width")
        assertNull(voice.height, "a voice attachment omits height")
        assertNull(voice.blurhash, "a voice attachment omits blurhash")
        assertEquals(90_000L, voice.durationMs)
        assertFalse(voice.evicted)

        assertNull(messages[2].attachment, "a text row carries no attachment key at all")

        val evictedOmitted = assertNotNull(messages[3].attachment, "omitting one key must not fail the whole object")
        assertFalse(evictedOmitted.evicted, "an absent evicted key defaults to false, not null and not a throw")
    }

    /**
     * End to end through a real [AppContainer]: decode, `applyBatch` committing all four rows
     * in one transaction, and `setSyncedRev` moving the cursor past the batch's highest `rev`
     * — the three things a throw during decode would each have prevented, per
     * [WireMessage.senderId]'s history of exactly that failure.
     */
    @Test
    fun `a batch mixing all four attachment shapes commits and advances the cursor`() = runTest {
        val platform = TestPlatform()
        val container = AppContainer(platform)
        container.session.save(token = "t", userId = "me", deviceId = "d1")
        platform.handler = { request ->
            if (request.url.encodedPath.endsWith("/sync")) json(syncFixture) else respondError(HttpStatusCode.NotImplemented)
        }

        container.syncEngine.syncConversation("conv1")

        listOf("srv-300", "srv-301", "srv-302", "srv-303").forEach { serverId ->
            assertNotNull(
                container.write.write { container.db.messageQueries.byServerId(serverId).executeAsOneOrNull() },
                "$serverId must be committed by applyBatch, not left out by a partial-batch failure",
            )
        }

        val conversation = container.write.write { container.db.conversationQueries.byId("conv1").executeAsOne() }
        assertEquals(4L, conversation.last_synced_rev, "setSyncedRev must advance past the batch's highest rev")
        assertEquals(4L, conversation.last_seq)
    }

    private fun io.ktor.client.engine.mock.MockRequestHandleScope.json(body: String) = respond(
        content = body,
        status = HttpStatusCode.OK,
        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
    )
}
