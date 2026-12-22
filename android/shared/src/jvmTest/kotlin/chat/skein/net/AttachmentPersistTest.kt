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

class AttachmentPersistTest {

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
                    "id": "212799",
                    "client_id": "d784f66c-791f-42d9-98fd-fdf8cc48f278",
                    "sender_id": "peerA",
                    "seq": 1128,
                    "rev": 1128,
                    "type": "media",
                    "body": "c8-23b619",
                    "created_at": "2024-01-01T00:00:00Z",
                    "attachment": {
                      "id": 1, "kind": "image", "mime": "image/jpeg", "size": 795015,
                      "width": 2048, "height": 1365, "duration_ms": null,
                      "blurhash": "L09G~;?wW9.A~qoffPkCfQfQfQfQ", "evicted": false
                    }
                  }
                ],
                "last_rev": 1128,
                "last_seq": 1128,
                "has_more": false
              }
            ]
          }
        }
    """.trimIndent()

    @Test
    fun `a synced media message from a peer persists its attachment row`() = runTest {
        val platform = TestPlatform()
        val container = AppContainer(platform)
        container.session.save(token = "t", userId = "me", deviceId = "d1")
        platform.handler = { request ->
            if (request.url.encodedPath.endsWith("/sync")) json(syncFixture) else respondError(HttpStatusCode.NotImplemented)
        }

        container.syncEngine.syncConversation("conv1")

        val message = container.write.write {
            container.db.messageQueries.byServerId("212799").executeAsOneOrNull()
        }
        assertNotNull(message, "the message row must commit")
        // localId = clientId, because the server sends a peer's client_id to every recipient.
        assertEquals("d784f66c-791f-42d9-98fd-fdf8cc48f278", message.local_id)

        val attachment = container.write.write {
            container.db.attachmentQueries.byServerId("1").executeAsOneOrNull()
        }
        assertNotNull(
            attachment,
            "the attachment row must commit in the same transaction as its media message — " +
                "a receiver that holds the message but not the attachment renders a media bubble " +
                "with nothing in it and can never download the original (C8 block 1).",
        )
        assertEquals("d784f66c-791f-42d9-98fd-fdf8cc48f278", attachment.local_id, "keyed on the message's local id")
        assertEquals("image", attachment.kind)
        assertEquals("L09G~;?wW9.A~qoffPkCfQfQfQfQ", attachment.blurhash)
    }

    private fun io.ktor.client.engine.mock.MockRequestHandleScope.json(body: String) = respond(
        content = body,
        status = HttpStatusCode.OK,
        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
    )
}
