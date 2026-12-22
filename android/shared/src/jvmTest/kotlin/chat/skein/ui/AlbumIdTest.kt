package chat.skein.ui

import androidx.lifecycle.viewModelScope
import chat.skein.AppContainer
import chat.skein.net.Envelope
import chat.skein.net.SkeinJson
import chat.skein.platform.PickHandle
import chat.skein.platform.PickedMedia
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class AlbumIdTest {

    private val screens = TestScreens()
    private val booted = mutableListOf<AppContainer>()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        booted.forEach { it.appScope.cancel() }
        Dispatchers.resetMain()
    }

    /**
     * A server whose clock moves 70 s per upload, and whose ack echoes the album id it was
     * sent.
     */
    private class SlowServer {
        var clock: Instant = Instant.parse("2026-09-25T10:00:00Z")
        var sends = 0
        val albumIds = mutableListOf<String?>()
        private var attachments = 0

        fun attachment(): String {
            clock = clock.plusSeconds(UPLOAD_SECONDS)
            attachments++
            return """{"attachment":{"id":"att-$attachments","kind":"image","mime":"image/jpeg","size":2048,""" +
                """"width":400,"height":300,"duration_ms":null,"blurhash":null,"evicted":false}}"""
        }

        fun ack(request: String): String {
            val envelope = SkeinJson.decodeFromString(Envelope.serializer(), request)
            val albumId = (envelope.d.jsonObject["album_id"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
            albumIds += albumId
            sends++
            val d = JsonObject(
                mapOf(
                    "client_id" to JsonPrimitive(envelope.id),
                    "message_id" to JsonPrimitive("srv-$sends"),
                    "seq" to JsonPrimitive(sends),
                    "rev" to JsonPrimitive(sends),
                    "created_at" to JsonPrimitive(clock.toString()),
                    "album_id" to (albumId?.let { JsonPrimitive(it) } ?: JsonNull),
                ),
            )
            return SkeinJson.encodeToString(Envelope.serializer(), Envelope.of("msg.send", d = d))
        }
    }

    private fun signedIn(server: SlowServer): Pair<AppContainer, TestPlatform> {
        val platform = TestPlatform()
        val json = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
        platform.handler = { request ->
            val path = request.url.encodedPath
            when {
                path.endsWith("/attachments") -> respond(server.attachment(), HttpStatusCode.Created, json)
                path.endsWith("/messages") -> respond(server.ack(String(request.body.toByteArray())), HttpStatusCode.Created, json)
                else -> respondError(HttpStatusCode.NotImplemented)
            }
        }
        return AppContainer(platform).also { it.appScope.cancel() }.also { booted += it } to platform
    }

    private fun picked(): PickedMedia {
        val file = File.createTempFile("pick", ".jpg").also { it.writeBytes(ByteArray(2_048)) }
        file.deleteOnExit()
        return PickedMedia(path = file.absolutePath, mime = "image/jpeg", size = file.length(), width = 400, height = 300)
    }

    @Test
    fun `six photos sent together stay one album after slow acknowledgements`() = runTest {
        val server = SlowServer()
        val (c, platform) = signedIn(server)
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        platform.media.nextPickBatch = { (1..PHOTOS).map { PickHandle("content://pick/$it") } }
        platform.media.nextStagePick = { _, _ -> picked() }
        val vm = screens.open(ConversationViewModel(c, CID))
        vm.viewModelScope.launch { vm.state.collect {} }

        vm.attachVisuals()
        awaitMedia(vm) { (it as? MediaCompose.Draft)?.items?.size == PHOTOS }
        vm.sendDraft()
        awaitMedia(vm) { it == MediaCompose.Idle }
        withContext(Dispatchers.Default) {
            withTimeout(TIMEOUT_MS) {
                while (server.sends < PHOTOS) {
                    c.sender.drainOnce()
                    delay(POLL_MS)
                }
            }
        }

        val rows = withContext(Dispatchers.Default) {
            withTimeout(TIMEOUT_MS) {
                while (vm.state.value.bubbles.count { it.seq != null } < PHOTOS) delay(POLL_MS)
            }
            vm.state.value.rows
        }
        assertEquals(1, rows.size, "the six photos are one row")
        assertEquals(PHOTOS, rows.single().album?.size, "and that row is the album of six")
        assertEquals(1, server.albumIds.toSet().size, "one album id for the whole send")
        val albumId = assertNotNull(server.albumIds.first(), "a send of six carries an album id")
        assertEquals(albumId.lowercase(), albumId, "minted lowercase, as the server stores and echoes it")
    }

    /**
     * A recipient reads the id off every server row (the wire key `album_id`), so it gets the
     * album too.
     */
    @Test
    fun `a recipient's photos with one album id, minutes apart, are one album`() = runTest {
        val (c, _) = signedIn(SlowServer())
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        val rows = (1..4).map { n ->
            val json = """{"id":"srv-$n","sender_id":"peer","seq":$n,"rev":$n,"type":"media",""" +
                """"album_id":"5f0c7b52-1111-4a2b-8c3d-000000000001",""" +
                """"created_at":"2026-09-25T10:0${2 * n}:00.000Z",""" +
                """"attachment":{"id":"att-$n","kind":"image","mime":"image/jpeg","size":2048,"width":400,"height":300}}"""
            SkeinJson.decodeFromString(chat.skein.net.WireMessage.serializer(), json)
        }
        c.messages.applyServerMessages(CID, rows)
        val vm = screens.open(ConversationViewModel(c, CID))
        vm.viewModelScope.launch { vm.state.collect {} }
        val shown = withContext(Dispatchers.Default) {
            withTimeout(TIMEOUT_MS) { while (vm.state.value.bubbles.size < 4) delay(POLL_MS) }
            vm.state.value.rows
        }
        assertEquals(1, shown.size, "four photos two minutes apart with one album id are one row")
        assertEquals(4, shown.single().album?.size)
    }

    private suspend fun awaitMedia(vm: ConversationViewModel, predicate: (MediaCompose) -> Boolean) = withContext(Dispatchers.Default) {
        withTimeout(TIMEOUT_MS) { while (!predicate(vm.media.value)) delay(POLL_MS) }
    }

    private companion object {
        const val CID = "conv1"
        const val PHOTOS = 6
        const val UPLOAD_SECONDS = 70L
        const val TIMEOUT_MS = 10_000L
        const val POLL_MS = 10L
    }
}
