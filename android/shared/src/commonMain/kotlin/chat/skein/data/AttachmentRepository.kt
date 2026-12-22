package chat.skein.data

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import app.cash.sqldelight.coroutines.mapToOneOrNull
import chat.skein.db.Attachment
import chat.skein.db.ConversationGallery
import chat.skein.db.SkeinDb
import chat.skein.net.ErrorCode
import chat.skein.net.SkeinApi
import chat.skein.net.SkeinApiException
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
 * Reads attachment rows, fetches the bytes behind them, and keeps `filesDir/outbox` honest.
 */
class AttachmentRepository(
    private val db: SkeinDb,
    private val write: TransactionRunner,
    private val api: SkeinApi,
    private val media: MediaPlatform,
    /** The staged files a composer holds and has not sent: never garbage. */
    private val held: () -> Set<String> = { emptySet() },
) {
    suspend fun byLocalId(localId: String): Attachment? = write.write {
        db.attachmentQueries.byLocalId(localId).executeAsOneOrNull()
    }

    /**
     * The one row as a Flow, for the full-screen viewer.
     *
     * The viewer opens on whatever is held — the thumbnail, typically — and swaps to the
     * original the moment [download] writes `local_path`. Observing the row rather than
     * returning the download's result is what makes that a re-render instead of a second state
     * machine in the viewer: SQLDelight is the only thing the UI reads, here as everywhere
     * else.
     */
    fun byLocalIdFlow(localId: String): Flow<Attachment?> = db.attachmentQueries.byLocalId(localId).asFlow().mapToOneOrNull(Dispatchers.IO)

    suspend fun byServerId(serverId: String): Attachment? = write.write {
        db.attachmentQueries.byServerId(serverId).executeAsOneOrNull()
    }

    /**
     * The local original is gone from under this device — Coil failed to load it, which means
     * the OS reclaimed `cacheDir/media` — so `local_path` is cleared. `local_path IS NULL`
     * already means "fetchable" ([AttachmentState]'s own derivation), so this needs no
     * companion flag: the 3 MB rule simply fetches it again the next time the bubble is on
     * screen.
     */
    suspend fun clearLocalPath(localId: String) = write.write { db.attachmentQueries.setLocalPath(null, localId) }

    /**
     * One conversation's attachments of the given kinds, newest first, as a live Flow — the
     * gallery's only read.
     *
     * A view, never a second store. It copies nothing, re-keys nothing and caches nothing: the
     * rows come straight out of `attachment` joined to `message`, so a tombstone arriving
     * through sync removes an entry with no wiring, and a download landing repaints one for the
     * same reason. It issues no request — the device already holds every attachment row of
     * every conversation it participates in, because it holds every message gaplessly — so the
     * gallery renders with no connectivity.
     */
    fun galleryFlow(
        cid: String,
        kinds: Collection<String>,
        limit: Long,
        beforeSeq: Long? = null,
        beforeId: String? = null,
    ): Flow<List<ConversationGallery>> = db.attachmentQueries
        .conversationGallery(cid, kinds, beforeSeq, beforeId, limit)
        .asFlow()
        .mapToList(Dispatchers.IO)

    /**
     * Fetches the original into `cacheDir/media/{serverId}` and records the path.
     *
     * Returns the resulting [AttachmentState], so a caller can render from the answer without a
     * second read. Idempotent and cheap to call twice: a row already [AttachmentState.HELD] or
     * [AttachmentState.EVICTED] short-circuits before any request.
     *
     * A transient failure (no network, 5xx) propagates: there is no retry loop here on purpose.
     */
    suspend fun download(localId: String): AttachmentState = fetch(localId, thumb = false)

    /**
     * Fetches the thumbnail into `cacheDir/media/{serverId}.t`.
     *
     * Never returns [AttachmentState.EVICTED] from the server's answer, because the thumbnail
     * route cannot produce one; an already-evicted row still fetches its picture, which is the
     * entire point of the retention split.
     */
    suspend fun downloadThumb(localId: String): Boolean {
        val row = byLocalId(localId) ?: return false
        val serverId = row.server_id ?: return false
        if (row.thumb_path != null) return true
        val path = MediaPaths.cachedThumb(media, serverId)
        api.downloadAttachment(serverId, thumb = true) { channel -> media.sink(path, channel) }
        write.write { db.attachmentQueries.setThumbPath(path, localId) }
        return true
    }

    /** Per-[localId] (and thumb/original) single flight, reference-counted. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = Mutex()
    private class Flight(val deferred: Deferred<AttachmentState>, var refs: Int)
    private val fetches = mutableMapOf<String, Flight>()

    private suspend fun fetch(localId: String, thumb: Boolean): AttachmentState {
        val key = if (thumb) "t:$localId" else localId
        val flight = inFlight.withLock {
            val existing = fetches[key]?.takeIf { it.deferred.isActive }
            if (existing != null) {
                existing.refs++
                existing
            } else {
                Flight(scope.async { fetchOnce(localId, thumb) }, refs = 1).also { fetches[key] = it }
            }
        }
        try {
            return flight.deferred.await()
        } finally {
            // NonCancellable, or a cancelled bubble's own cleanup would itself be cancelled at
            // the first suspension (the mutex) and strand its ref count forever —
            // `StickerRepository.pathFor`'s own lesson, applied here.
            withContext(NonCancellable) {
                inFlight.withLock {
                    flight.refs--
                    if (flight.refs <= 0) {
                        fetches.remove(key)
                        flight.deferred.cancel()
                    }
                }
            }
        }
    }

    private suspend fun fetchOnce(localId: String, thumb: Boolean): AttachmentState {
        val row = byLocalId(localId) ?: return AttachmentState.FETCHABLE
        when (row.state()) {
            AttachmentState.HELD -> return AttachmentState.HELD
            AttachmentState.EVICTED -> return AttachmentState.EVICTED
            AttachmentState.FETCHABLE -> Unit
        }
        val serverId = row.server_id ?: return AttachmentState.FETCHABLE
        val path = MediaPaths.cached(media, serverId)
        try {
            api.downloadAttachment(serverId, thumb = thumb) { channel -> media.sink(path, channel) }
        } catch (e: SkeinApiException) {
            if (e.apiError.errorCode != ErrorCode.ATTACHMENT_EVICTED) throw e
            /*
             * The budget reclaimed it. Record that locally and stop asking: `setEvicted` is
             * `MAX(evicted, 1)` for the same reason `setRead` is monotonic — a state the user
             * has been shown must never regress, and un-evicting a photo whose bytes the
             * server has already unlinked renders a tap that can only 410 again.
             *
             * Deliberately NOT treated as an error the caller has to interpret: 410 here is a
             * fact about the attachment, not a failure of the request.
             */
            write.write { db.attachmentQueries.setEvicted(localId) }
            // A partial body may have been written before the status was read on a slower
            // path; leaving it would make `local_path` look plausible to a future reader.
            runCatching { media.delete(path) }
            return AttachmentState.EVICTED
        }
        write.write { db.attachmentQueries.setLocalPath(path, localId) }
        return AttachmentState.HELD
    }

    /**
     * The client-side mirror of the server's orphan sweep, run once on boot.
     *
     * `filesDir/outbox` is the one directory the OS will never reclaim — deliberately, since a
     * queued photo living somewhere reclaimable turns a low-storage device into one that
     * silently loses messages it has already been shown as pending. The cost of that choice is
     * that nothing else cleans it, so a process killed between staging a file and committing
     * its outbox row leaves a 25 MB video on disk forever.
     */
    suspend fun sweepStagedFiles(): Int {
        val claimed = write.write {
            db.attachmentQueries.claimedPaths().executeAsList().flatMap { listOfNotNull(it.local_path, it.thumb_path) }
        }.toSet()
        val keep = claimed + held()
        val stale = media.list(media.outboxDir()).filterNot { it in keep }
        stale.forEach { media.delete(it) }
        return stale.size
    }
}
