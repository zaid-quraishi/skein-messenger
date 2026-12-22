package chat.skein.debug

import chat.skein.AppContainer
import chat.skein.net.Envelope
import chat.skein.net.MsgAck
import chat.skein.net.OpType
import chat.skein.net.SkeinJson
import chat.skein.net.SyncBatch
import chat.skein.net.SyncResponse
import chat.skein.net.WireMessage
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HaltPointsReachabilityTest {

    @BeforeTest
    fun resetHook() {
        HaltPoints.hook = {}
    }

    @AfterTest
    fun clearHook() {
        HaltPoints.hook = {}
    }

    @Test
    fun `every halt point is reachable from the code path it names`() = runTest {
        val reached = mutableListOf<String>()
        HaltPoints.hook = { reached += it }

        val platform = TestPlatform()
        val container = AppContainer(platform)
        container.session.save(token = "t", userId = "me", deviceId = "d1")

        // The ack's own client_id is never consulted by Sender.applyAck (it keys strictly off
        // the attempted row's client_id), so a fixed placeholder here is faithful, not a
        // shortcut — see Sender.kt. createdAt DOES matter, though: a real server always
        // supplies one, and its absence makes `applyAck`'s `sort_at = MAX(sort_at,
        // :createdAt)` evaluate to SQL NULL (SQLite's scalar MAX with a NULL argument), which
        // the NOT NULL column then rejects — so a faithful mock cannot omit it.
        platform.handler = { request ->
            when {
                request.url.encodedPath.endsWith("/messages") -> respond(
                    content = SkeinJson.encodeToString(
                        Envelope.serializer(),
                        Envelope.of(
                            OpType.MSG_SEND,
                            d = SkeinJson.encodeToJsonElement(
                                MsgAck.serializer(),
                                MsgAck(clientId = "unused", messageId = "srv-1", seq = 1, rev = 1, createdAt = "2024-01-01T00:00:00Z"),
                            ),
                        ),
                    ),
                    status = HttpStatusCode.Created,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                request.url.encodedPath.endsWith("/sync") -> respond(
                    content = SkeinJson.encodeToString(
                        Envelope.serializer(),
                        Envelope.of(
                            OpType.SYNC_REQUEST,
                            d = SkeinJson.encodeToJsonElement(
                                SyncResponse.serializer(),
                                SyncResponse(
                                    batches = listOf(
                                        SyncBatch(
                                            cid = "conv1",
                                            // seq=2, not 1: the send() attempted earlier in this
                                            // same test already occupies seq=1 in "conv1", and
                                            // (conversation_id, seq) is a real UNIQUE index.
                                            messages = listOf(
                                                WireMessage(
                                                    id = "srv-remote-1",
                                                    conversationId = "conv1",
                                                    senderId = "peer",
                                                    seq = 2,
                                                    rev = 2,
                                                    body = "hi",
                                                    createdAt = "2024-01-01T00:00:01Z",
                                                ),
                                            ),
                                            lastRev = 2,
                                            lastSeq = 2,
                                            hasMore = false,
                                        ),
                                    ),
                                ),
                            ),
                        ),
                    ),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                else -> respondError(HttpStatusCode.NotImplemented)
            }
        }

        // rendered — the cold-start destination's first composition.
        container.onRendered()
        assertTrue(HaltPoints.RENDERED in reached, "onRendered() must reach the RENDERED checkpoint")

        // outbox_committed — MessageRepository.send()'s transaction.
        container.messages.send("conv1", "hello")
        assertTrue(HaltPoints.OUTBOX_COMMITTED in reached, "send() must reach OUTBOX_COMMITTED")

        // ack_received — Sender.applyAck(), reached by draining the row just enqueued.
        container.sender.drainOnce()
        assertTrue(HaltPoints.ACK_RECEIVED in reached, "drainOnce() must reach ACK_RECEIVED once the send is acked")

        // sync_batch_received / sync_batch_committed — SyncEngine.applyBatch().
        container.syncEngine.syncConversation("conv1")
        assertTrue(HaltPoints.SYNC_BATCH_RECEIVED in reached, "syncConversation() must reach SYNC_BATCH_RECEIVED")
        assertTrue(HaltPoints.SYNC_BATCH_COMMITTED in reached, "syncConversation() must reach SYNC_BATCH_COMMITTED")

        assertEquals(HaltPoints.ALL, reached.toSet(), "every named checkpoint, and nothing else, must have fired exactly once each")
    }
}
