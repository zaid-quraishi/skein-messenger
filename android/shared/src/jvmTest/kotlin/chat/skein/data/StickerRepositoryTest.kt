package chat.skein.data

import chat.skein.AppContainer
import chat.skein.net.SkeinJson
import chat.skein.net.WireSticker
import chat.skein.net.WireStickerCatalog
import chat.skein.net.WireStickerPack
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class StickerRepositoryTest {

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() = Dispatchers.resetMain()

    @Test
    fun `refresh stores each pack's credits and each sticker's emoji and animated`() = runTest {
        val f = Fixture()
        f.serveCatalog(
            WireStickerPack(
                id = "p1",
                key = "noto",
                title = "Noto",
                attribution = "Noto Emoji Animation (c) Google",
                licenseUrl = "https://cc/by/4.0",
                licenseText = null,
                stickers = listOf(WireSticker(id = "s1", packId = "p1", width = 512, height = 512, animated = true, emoji = "😀")),
            ),
        )
        f.container.stickers.refresh()

        val packs = f.container.write.write { f.container.db.stickerQueries.packsInOrder().executeAsList() }
        assertEquals(1, packs.size)
        assertEquals("Noto Emoji Animation (c) Google", packs.single().attribution)
        assertEquals("https://cc/by/4.0", packs.single().license_url)

        val stickers = f.container.write.write { f.container.db.stickerQueries.stickersForPack("p1").executeAsList() }
        assertEquals(1, stickers.size)
        assertTrue(stickers.single().animated == 1L)
        assertEquals("😀", stickers.single().emoji)
    }

    @Test
    fun `a second refresh that no longer lists a pack drops it — the whole-table replace`() = runTest {
        val f = Fixture()
        val noto = WireStickerPack(id = "p1", key = "noto", title = "Noto", stickers = emptyList())
        val fluent = WireStickerPack(id = "p2", key = "fluent3d", title = "Fluent 3D", stickers = emptyList())
        f.serveCatalog(noto, fluent)
        f.container.stickers.refresh()
        assertEquals(2, f.container.write.write { f.container.db.stickerQueries.packsInOrder().executeAsList() }.size)

        // Retired server-side: `GET /stickers` simply stops naming it.
        f.serveCatalog(noto)
        f.container.stickers.refresh()

        val packs = f.container.write.write { f.container.db.stickerQueries.packsInOrder().executeAsList() }
        assertEquals(listOf("p1"), packs.map { it.id }, "the retired pack is gone from the picker's own query")
    }

    @Test
    fun `pathFor and thumbPathFor hit different routes`() = runTest {
        val f = Fixture()
        val seen = mutableListOf<String>()
        f.platform.handler = { request ->
            seen += request.url.encodedPath
            respond(BYTES, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/webp"))
        }

        assertNotNull(f.container.stickers.pathFor("s1"))
        assertNotNull(f.container.stickers.thumbPathFor("s1"))

        assertEquals(2, seen.size)
        assertTrue(seen[0].endsWith("/stickers/s1/file"))
        assertTrue(seen[1].endsWith("/stickers/s1/thumb"))
    }

    @Test
    fun `two different stickers requested together are both in flight at once`() = runTest {
        val f = Fixture()
        val startedA = CompletableDeferred<Unit>()
        val startedB = CompletableDeferred<Unit>()
        val releaseA = CompletableDeferred<Unit>()
        val releaseB = CompletableDeferred<Unit>()
        f.platform.handler = { request ->
            when {
                "/stickers/a/" in request.url.encodedPath -> {
                    startedA.complete(Unit)
                    releaseA.await()
                }

                else -> {
                    startedB.complete(Unit)
                    releaseB.await()
                }
            }
            respond(BYTES, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/webp"))
        }

        val jobA = async(Dispatchers.Unconfined) { f.container.stickers.pathFor("a") }
        startedA.await()
        // The OLD single Mutex across every sticker would make this second request wait behind
        // the first; it must start with `a`'s still unreleased.
        val jobB = async(Dispatchers.Unconfined) { f.container.stickers.pathFor("b") }
        startedB.await()

        releaseA.complete(Unit)
        releaseB.complete(Unit)
        assertNotNull(jobA.await())
        assertNotNull(jobB.await())
    }

    @Test
    fun `the same sticker requested twice together is fetched once`() = runTest {
        val f = Fixture()
        var requestCount = 0
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        f.platform.handler = {
            requestCount++
            started.complete(Unit)
            release.await()
            respond(BYTES, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/webp"))
        }

        val job1 = async(Dispatchers.Unconfined) { f.container.stickers.pathFor("s1") }
        started.await()
        val job2 = async(Dispatchers.Unconfined) { f.container.stickers.pathFor("s1") }
        release.complete(Unit)

        assertNotNull(job1.await())
        assertNotNull(job2.await())
        assertEquals(1, requestCount)
    }

    @Test
    fun `a forwarded sticker message's sticker_ref keeps the source's emoji and animated`() = runTest {
        val f = Fixture()
        f.signIn()
        f.container.write.write {
            f.container.db.conversationQueries.insertStubIfAbsent(SRC_CID, "dm")
            f.container.db.conversationQueries.insertStubIfAbsent(DST_CID, "dm")
            f.container.db.messageQueries.upsertFromServer(
                localId = "src-1", serverId = "srv-1", cid = SRC_CID, senderId = "peer", parentId = null,
                seq = 1, rev = 1, type = "sticker", body = null,
                createdAt = 1, localCreatedAt = 1, editedAt = null, deletedAt = null,
            )
            f.container.db.stickerQueries.insertRefLocal("src-1", "s1", 512, 512, "😀", 1)
        }

        val sent = f.container.messages.forward("src-1", listOf(DST_CID))
        assertEquals(1, sent.size)

        val ref = f.container.write.write { f.container.db.stickerQueries.refByLocalId(sent.single()).executeAsOne() }
        assertEquals("s1", ref.sticker_id)
        assertEquals("😀", ref.emoji)
        assertEquals(1L, ref.animated)
    }

    @Test
    fun `an old sticker_ref keeps its own facts, and the byte route still serves it, after its pack leaves the mirror`() = runTest {
        val f = Fixture()
        f.signIn()
        f.serveCatalog(
            WireStickerPack(
                id = "p1",
                key = "moods",
                title = "Moods",
                stickers = listOf(WireSticker(id = "s1", packId = "p1", width = 400, height = 400, animated = true, emoji = "😂")),
            ),
        )
        f.container.stickers.refresh()
        f.container.write.write {
            f.container.db.conversationQueries.insertStubIfAbsent(SRC_CID, "dm")
            f.container.db.messageQueries.upsertFromServer(
                localId = "m1", serverId = "srv-m1", cid = SRC_CID, senderId = "peer", parentId = null,
                seq = 1, rev = 1, type = "sticker", body = null,
                createdAt = 1, localCreatedAt = 1, editedAt = null, deletedAt = null,
            )
        }
        val sent = f.container.messages.sendSticker(SRC_CID, "s1")
        assertNotNull(sent)

        f.serveCatalog()
        f.container.stickers.refresh()
        assertTrue(f.container.write.write { f.container.db.stickerQueries.packsInOrder().executeAsList() }.isEmpty())

        val ref = f.container.write.write { f.container.db.stickerQueries.refByLocalId(sent).executeAsOne() }
        assertEquals("s1", ref.sticker_id, "the message's OWN sidecar is untouched by the mirror replace")
        assertEquals(1L, ref.animated)
        assertEquals("😂", ref.emoji)

        // The byte route is keyed by id alone — never gated on the local mirror.
        f.platform.handler = { respond(BYTES, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/webp")) }
        assertNotNull(f.container.stickers.pathFor("s1"))
    }

    // --- fixture -------------------------------------------------------------------------

    private class Fixture {
        val platform = TestPlatform()
        val container = AppContainer(platform)

        suspend fun signIn() = container.session.save(token = "t", userId = "me", deviceId = "d1")

        fun serveCatalog(vararg packs: WireStickerPack) {
            val body = SkeinJson.encodeToString(WireStickerCatalog.serializer(), WireStickerCatalog(packs.toList()))
            platform.handler = { request ->
                if (request.url.encodedPath.endsWith("/stickers")) {
                    respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
                } else {
                    respondError(HttpStatusCode.NotImplemented)
                }
            }
        }
    }

    private companion object {
        const val SRC_CID = "src-conv"
        const val DST_CID = "dst-conv"
        val BYTES = ByteArray(32) { it.toByte() }
    }
}
