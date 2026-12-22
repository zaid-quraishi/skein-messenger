package chat.skein.data

import chat.skein.net.SkeinApi
import chat.skein.net.UploadPart
import chat.skein.net.WireStory
import chat.skein.net.WireStorySnapshot
import chat.skein.net.WireStoryViewer
import chat.skein.platform.MediaPlatform
import chat.skein.platform.PickedMedia
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class StoryRepository(
    private val api: SkeinApi,
    private val media: MediaPlatform,
    /**
     * `true` while a decoy session is open. Defaulted so every existing construction is
     * unchanged.
     */
    private val isDecoy: () -> Boolean = { false },
) {
    private val _snapshot = MutableStateFlow<WireStorySnapshot?>(null)
    val snapshot: StateFlow<WireStorySnapshot?> = _snapshot

    private val fetching = Mutex()

    /** Drop the snapshot, because the session that fetched it has ended. */
    fun forget() {
        _snapshot.value = null
    }

    /**
     * Pull the world. Best-effort: on failure the last snapshot stands.
     *
     * Never lands under a decoy: a fetch a chat list started under the lock screen can still
     * be in the air when the decoy opens and forgets the snapshot, and writing its answer then
     * would draw the real contacts' rings in the decoy's strip.
     */
    suspend fun refresh() {
        runCatching { api.stories() }.getOrNull()?.let { if (!isDecoy()) _snapshot.value = it }
    }

    suspend fun postText(body: String, palette: Int): Boolean =
        runCatching { api.postTextStory(body, palette) }.isSuccess.also { if (it) refresh() }

    suspend fun postImage(picked: PickedMedia, caption: String?): Boolean = runCatching {
        api.postImageStory(
            UploadPart(picked.size, picked.mime) { media.source(picked.path) },
            caption,
        )
    }.isSuccess.also { if (it) refresh() }

    /** Marks locally too, so the ring settles without waiting for the refetch. */
    suspend fun view(story: WireStory) {
        runCatching { api.viewStory(story.id) }
        _snapshot.value = _snapshot.value?.let { snap ->
            snap.copy(
                peers = snap.peers.map { peer ->
                    peer.copy(stories = peer.stories.map { if (it.id == story.id) it.copy(viewed = true) else it })
                },
            )
        }
    }

    suspend fun viewers(id: Long): List<WireStoryViewer> = runCatching { api.storyViewers(id).viewers }.getOrDefault(emptyList())

    suspend fun delete(id: Long): Boolean = runCatching { api.deleteStory(id) }.isSuccess.also { if (it) refresh() }

    /**
     * The local path holding a story image's bytes, fetch-once for the story's lifetime —
     * which is bounded at 24 h, and `cacheDir` is OS-reclaimable, so "forever" here is honest
     * without any eviction of our own.
     */
    suspend fun pathFor(storyId: Long): String? {
        val path = "${media.cacheDir()}/stories/$storyId"

        if (media.size(path) > 0) return path

        fetching.withLock {
            if (media.size(path) > 0) return path
            val partial = "$path.part"
            try {
                try {
                    api.downloadStory(storyId) { channel -> media.sink(partial, channel) }
                } catch (cancelled: CancellationException) {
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
}
