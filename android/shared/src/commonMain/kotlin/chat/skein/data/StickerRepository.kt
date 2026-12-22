package chat.skein.data

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import chat.skein.db.SkeinDb
import chat.skein.db.StickersForPack
import chat.skein.net.SkeinApi
import chat.skein.platform.MediaPlatform
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The sticker catalog's local half: the mirror the picker renders from, and the byte cache the
 * bubbles draw from.
 *
 * `GET /stickers` is complete on every response (the folders rule), so [refresh] replaces both
 * tables inside one transaction — a pack removed server-side disappears because it is not in
 * the next array, and a half-replaced catalog is never observable.
 */
class StickerRepository(
    private val db: SkeinDb,
    private val write: TransactionRunner,
    private val api: SkeinApi,
    private val media: MediaPlatform,
) {
    /** Per-sticker (and file/thumb) single flight. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = Mutex()
    private val fetches = mutableMapOf<String, Deferred<String?>>()

    fun packsFlow() = db.stickerQueries.packsInOrder().asFlow().mapToList(Dispatchers.IO)

    suspend fun stickersFor(packId: String): List<StickersForPack> = write.write {
        db.stickerQueries.stickersForPack(packId).executeAsList()
    }

    fun stickersForFlow(packId: String): Flow<List<StickersForPack>> =
        db.stickerQueries.stickersForPack(packId).asFlow().mapToList(Dispatchers.IO)

    /**
     * Pull the catalog and replace the mirror whole. Failures are silence — the mirror stands.
     */
    suspend fun refresh() {
        val catalog = runCatching { api.stickers() }.getOrNull() ?: return

        write.transaction {
            db.stickerQueries.clearStickers()
            db.stickerQueries.clearPacks()
            catalog.packs.forEachIndexed { packIndex, pack ->
                db.stickerQueries.insertPack(
                    pack.id,
                    pack.key,
                    pack.title,
                    packIndex.toLong(),
                    pack.attribution,
                    pack.licenseUrl,
                    pack.licenseText,
                )
                pack.stickers.forEachIndexed { index, sticker ->
                    db.stickerQueries.insertSticker(
                        sticker.id,
                        pack.id,
                        index.toLong(),
                        sticker.width,
                        sticker.height,
                        sticker.emoji,
                        if (sticker.animated) 1L else 0L,
                    )
                }
            }
        }
    }

    /**
     * The local path holding this sticker's full-quality bytes, downloading them first if the
     * cache does not: null only when the fetch failed, which the bubble renders as the sized
     * empty box (the media rule).
     */
    suspend fun pathFor(stickerId: String): String? = cached(stickerId, thumb = false)

    /**
     * The 192 px static thumbnail's own cache/fetch, [pathFor]'s twin for the picker grid and
     * for a reduced-motion sticker bubble's still frame.
     */
    suspend fun thumbPathFor(stickerId: String): String? = cached(stickerId, thumb = true)

    private fun cachePath(stickerId: String, thumb: Boolean) = "${media.cacheDir()}/stickers/$stickerId${if (thumb) ".thumb" else ""}"

    private suspend fun cached(stickerId: String, thumb: Boolean): String? {
        val path = cachePath(stickerId, thumb)
        if (media.size(path) > 0) return path

        val key = if (thumb) "t:$stickerId" else stickerId
        val deferred = inFlight.withLock {
            fetches[key]?.takeIf { it.isActive } ?: scope.async { download(path, stickerId, thumb) }.also { fetches[key] = it }
        }
        return try {
            deferred.await()
        } finally {
            withContext(NonCancellable) { inFlight.withLock { if (fetches[key] === deferred) fetches.remove(key) } }
        }
    }

    /**
     * The download itself, on a scope independent of every caller (see the class docblock):
     * lands on a TEMP path and is renamed into place, because a cancellation mid-stream would
     * otherwise leave a truncated file at the FINAL path — which `media.size(path) > 0` above
     * would then trust forever, since this cache keeps no row of its own. The final path
     * exists complete or not at all, and a failed or cancelled fetch deletes its own partial
     * in the `finally`.
     */
    private suspend fun download(path: String, stickerId: String, thumb: Boolean): String? {
        if (media.size(path) > 0) return path
        val partial = "$path.part"
        try {
            try {
                api.downloadSticker(stickerId, thumb) { channel -> media.sink(partial, channel) }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                return null
            }
            if (media.size(partial) <= 0) return null
            return if (media.move(partial, path)) path else null
        } finally {
            withContext(NonCancellable) { runCatching { media.delete(partial) } }
        }
    }
}
