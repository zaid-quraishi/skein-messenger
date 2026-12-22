package chat.skein.data

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import chat.skein.db.RecentGifs
import chat.skein.db.RecentStickers
import chat.skein.db.SkeinDb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf

/**
 * The emoji panel's recents: the GIFs sent and received here, and my own last stickers. Both
 * are LIST PRODUCERS under the chat-lock rule, "enforce where the lists are produced": the
 * locked conversations and the unanswered requests are excluded in the query (`Panel.sq`), and
 * under the decoy both are empty, or a GIF from a locked chat would show in every other chat's
 * panel.
 */
class PanelRecents(
    private val db: SkeinDb,
    private val locked: StateFlow<Set<String>>,
    private val decoy: Flow<Boolean>,
    private val me: () -> String?,
) {
    fun gifs(): Flow<List<RecentGifs>> = locked
        .flatMapLatest { ids -> db.panelQueries.recentGifs(ids).asFlow().mapToList(Dispatchers.IO) }
        .combine(decoy) { rows, isDecoy -> if (isDecoy) emptyList() else rows }

    fun stickers(): Flow<List<RecentStickers>> {
        val self = me() ?: return flowOf(emptyList())
        return locked
            .flatMapLatest { ids -> db.panelQueries.recentStickers(self, ids).asFlow().mapToList(Dispatchers.IO) }
            .combine(decoy) { rows, isDecoy -> if (isDecoy) emptyList() else rows }
    }
}
