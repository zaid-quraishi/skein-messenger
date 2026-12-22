package chat.skein.data

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import chat.skein.ClientLog
import chat.skein.db.ChatList
import chat.skein.db.LocalSearch
import chat.skein.db.SkeinDb
import chat.skein.net.SkeinApi
import chat.skein.net.WireSearchHit
import chat.skein.search.ParsedSearch
import chat.skein.search.SearchCandidate
import chat.skein.search.SearchQuery
import chat.skein.search.SearchQueryParser
import chat.skein.search.SearchResolution
import chat.skein.search.SearchResolver
import chat.skein.search.toFts5Match
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.transformLatest

/**
 * One row in a search result, from either executor.
 *
 * [key] is `serverId ?: localId` and is the dedupe key of the hybrid merge. A collision is
 * impossible in the direction that matters: a server result always carries a server id, and a
 * local row without one is a pending row this device composed, which the server has not
 * acknowledged and therefore cannot possibly be returning.
 */
data class SearchHit(
    val key: String,
    val conversationId: String,
    val localId: String? = null,
    val serverId: String? = null,
    val senderId: String? = null,
    val body: String? = null,
    val createdAt: Long? = null,
    val seq: Long? = null,
)

/**
 * One point in the input stream: the query as parsed, and whether the user has just submitted
 * it.
 *
 * [submit] does exactly one thing — it removes the idle wait before the server is consulted.
 * It never causes a second consultation of a query already consulted; see
 * [SearchRepository.hits].
 */
data class SearchIntent(val query: SearchQuery, val submit: Boolean = false)

/**
 * The client half of search: parse, the local index, the server call, and the merge.
 *
 * The outbox exists for operations whose durability the user was promised by seeing a pending
 * bubble. A failed search is a failed read: the local results are still on screen, the user can
 * type again, and a queued search draining three hours later against a corpus that has moved is
 * worse than nothing. [chat.skein.outbox.Sender], `OutboxReducer`, `OpType` and `Outbox.sq` are
 * untouched by this whole change.
 */
class SearchRepository(
    private val db: SkeinDb,
    private val write: TransactionRunner,
    private val api: SkeinApi,
    private val session: SessionStore,
    /**
     * The conversations locked on this device.
     *
     * Search is where the lock leaked worst and where the filter matters most: the server half
     * of every query returns message bodies this device may not even hold, so a filter applied
     * to the local mirror alone would still print a locked chat's words.
     */
    private val locked: StateFlow<Set<String>> = MutableStateFlow(emptySet()),
    /**
     * `true` while a decoy session is open — see [ConversationRepository]'s identical
     * parameter for the full argument. Defaulted to a constant `false` flow so every existing
     * construction is unchanged.
     */
    private val decoy: Flow<Boolean> = MutableStateFlow(false),
    /**
     * The same fact as [decoy], as a synchronous read for [remote] — a suspend function that
     * needs one snapshot rather than a reactive subscription. Defaulted `{ false }`.
     */
    private val isDecoy: () -> Boolean = { false },
) {

    /**
     * Parses raw input into the one struct both executors take, resolving `from:` and `in:`
     * against locally held rows.
     *
     * Both resolvers read the whole (small) table once per parse and match in Kotlin — see
     * `User.sq`'s `searchNames` for why not a SQL `LIKE`. Neither issues a network request, so
     * the grammar works offline exactly as it works online.
     */
    suspend fun parse(raw: String, chosen: Map<String, String> = emptyMap(), dismissed: Set<String> = emptySet()): ParsedSearch {
        val me = session.peek()?.userId
        val empty = decoy.first() || isDecoy()
        val users = if (empty) emptyList() else write.write { db.userQueries.searchNames().executeAsList() }
        val conversations = if (me == null || empty) emptyList() else write.write { chatListRows(me) }
        return SearchQueryParser.parse(
            raw = raw,
            users = resolver(users.map { SearchCandidate(it.id, it.display_name) to listOf(it.username, it.display_name) }),
            conversations = resolver(conversations.map { SearchCandidate(it.id, it.display_title.orEmpty()) to listOf(it.display_title) }),
            chosen = chosen,
            dismissed = dismissed,
        )
    }

    /**
     * The local half: a SQLDelight Flow over `Search.sq`'s `localSearch`, answering every
     * keystroke with no guards and no network.
     */
    fun localFlow(q: SearchQuery, limit: Long = PAGE): Flow<List<SearchHit>> {
        if (!q.isRunnable) return flow { emit(emptyList()) }
        return db.searchQueries.localSearch(
            match = q.terms.toFts5Match(),
            cid = q.conversationId,
            from = q.fromUserId,
            after = q.afterMs,
            before = q.beforeMs,
            hasLink = if (q.hasLink) 1L else 0L,
            limit = limit,
        ).asFlow().mapToList(Dispatchers.IO).map { rows -> rows.map(LocalSearch::toHit) }
    }

    /**
     * One `GET /search`. No retry, no outbox, and no exception on failure.
     *
     * A failure returns an empty list, because the caller has the local half rendered and
     * correct as far as it goes; a red banner over a working list would teach users to distrust
     * a feature that is working.
     */
    suspend fun remote(q: SearchQuery, cursor: String? = null): List<SearchHit> {
        if (!q.isRunnable) return emptyList()
        if (isDecoy()) return emptyList()
        return runCatching {
            api.search(
                /*
                 * The terms, re-joined on a single space — which round-trips exactly. Every
                 * term is whitespace-free by construction (the parser's tokeniser is whitespace
                 * and nothing else), and the server re-splits `text` on `preg_split('/\s+/u')`,
                 * so `SearchTerms::tokens()` recovers this list element for element.
                 */
                text = q.terms.joinToString(" "),
                fromUserId = q.fromUserId,
                conversationId = q.conversationId,
                before = q.beforeMs?.let(Timestamps::formatIso),
                after = q.afterMs?.let(Timestamps::formatIso),
                hasLink = q.hasLink,
                cursor = cursor,
            ).results.map(WireSearchHit::toHit)
        }.onFailure {
            if (it is CancellationException) throw it
            ClientLog.sink(ClientLog.TAG_SEARCH, "search.remote failed: ${it::class.simpleName}: ${it.message}")
        }.getOrDefault(emptyList())
            .filter { it.conversationId !in locked.value }
    }

    /**
     * The whole client policy, as one Flow: local on every keystroke, server on intent.
     *
     * ```
     * keystroke → local FTS Flow (~ms, no network) ─────────────┐
     *           → 300 ms idle, or submit → GET /search ─────────┴→ merge → one list
     *
     * ```
     */
    fun hits(intents: StateFlow<SearchIntent>, limit: Long = PAGE): Flow<List<SearchHit>> {
        val local = intents.map { it.query }
            .distinctUntilChanged()
            .flatMapLatest { q -> localFlow(q, limit).map { q to it } }

        // `null` until the server has answered anything at all — not a sentinel query, which
        // would have to be a value no input can equal, a property nobody can check and the
        // next reader has to take on trust. Null cannot equal a parsed query and the compiler
        // says so. It is also what makes the FIRST emission the local half alone.
        val answers: Flow<Pair<SearchQuery, List<SearchHit>>?> = consultations(intents).mapLatest { q -> q to remote(q) }
        val server = answers.onStart { emit(null) }

        return local.combine(server) { (localQuery, localHits), answered ->
            if (answered != null && answered.first == localQuery) merge(localHits, answered.second) else localHits
        }.combine(locked) { hits, lockedIds ->
            /*
             * The lock, applied to both halves after they merge. A locked chat must not be
             * findable by its own contents, and the server half is the reason this cannot live
             * in the SQL: it returns bodies from rows this device may not hold, so only a
             * filter over the merged result covers both.
             */
            if (lockedIds.isEmpty()) hits else hits.filter { it.conversationId !in lockedIds }
        }.combine(decoy) { hits, isDecoy -> if (isDecoy) emptyList() else hits }
    }

    /**
     * The Conversations section: conversation titles matching the raw input.
     *
     * A filter over the rows `chatList` already produces for the chat list — the same statement
     * the screen behind this one is already running — so it issues no request of its own and
     * adds no query to the cold-start path. `display_title` is computed there (a group's own
     * title, a DM's peer's name), so this needs no second opinion about what a conversation is
     * called.
     */
    fun titleMatches(raw: String): Flow<List<ChatList>> {
        val needle = raw.trim()
        val me = session.peek()?.userId
        if (needle.isEmpty() || me == null) return flow { emit(emptyList()) }
        return db.conversationQueries.chatList(me, ACTIVE, NO_FOLDER, ALL_CONVERSATIONS, NOT_REQUESTS, CHAT_LIST_LIMIT)
            .asFlow()
            .mapToList(Dispatchers.IO)
            .combine(locked) { rows, lockedIds -> rows.filter { it.id !in lockedIds } }
            .combine(decoy) { rows, isDecoy -> if (isDecoy) emptyList() else rows }
            .map { rows -> rows.filter { it.display_title?.contains(needle, ignoreCase = true) == true } }
    }

    /**
     * Both readers of `chatList` here run it with the All tab's arguments: the active arm, no
     * folder, every conversation.
     *
     * That is a decision rather than a default. `in:` must resolve a conversation the user
     * archived or filed away — they are searching precisely because they cannot see it — and
     * the Conversations section is a way to find a chat, so filtering it by the tab the user
     * happens to be standing in would hide the answer they came for.
     */
    private fun chatListRows(me: String): List<ChatList> =
        db.conversationQueries.chatList(me, ACTIVE, NO_FOLDER, ALL_CONVERSATIONS, NOT_REQUESTS, CHAT_LIST_LIMIT)
            .executeAsList()
            .filter { it.id !in locked.value }

    /**
     * Case-insensitive, forgiving resolution over held rows: a value resolves when it prefixes
     * the record's username, its whole title, or any word of it — so `from:alice` finds "Alice
     * Smith" and `in:priya` finds a DM titled "Priya Nair" without the user typing a full
     * name.
     *
     * Being forgiving is what produces ambiguity, and ambiguity is the user's to settle: two
     * matches is a [SearchResolution.Many], never a guess. Kotlin's `ignoreCase` is
     * Unicode-aware, so this resolves in every script the corpus contains.
     */
    private fun resolver(records: List<Pair<SearchCandidate, List<String?>>>): SearchResolver = SearchResolver { value ->
        val matches = records.filter { (_, names) -> names.any { it != null && it.matchesPrefix(value) } }
            .map { (candidate, _) -> candidate }
            .distinctBy { it.id }
        when (matches.size) {
            0 -> SearchResolution.None
            1 -> SearchResolution.One(matches.first().id)
            else -> SearchResolution.Many(matches)
        }
    }

    private fun String.matchesPrefix(value: String): Boolean =
        startsWith(value, ignoreCase = true) || split(' ').any { it.startsWith(value, ignoreCase = true) }

    companion object {
        /**
         * 300 ms of idle before the server is consulted. The limiter is 60/min and a typist
         * produces ~5 keystrokes a second: the realistic worst case this permits is roughly
         * one query a second for a few seconds, which the bucket absorbs while still refusing
         * a script. The 60/min figure is a consequence of this number, not a guess made beside
         * it.
         */
        const val IDLE_MS: Long = 300

        /** See [hits]: a one-character prefix is a page of noise, on both executors. */
        const val MIN_TERM_CHARS: Int = 2

        /** Matches the server's `skein.search.page_size`, so neither half is the short one. */
        const val PAGE: Long = 30

        /**
         * The chat list's own bound, so the title section and `in:` see exactly the rows the
         * chat list sees. Shared rather than copied — see its declaration.
         */
        private const val CHAT_LIST_LIMIT: Long = ConversationRepository.CHAT_LIST_LIMIT

        /**
         * `chatList`'s tab arguments for the All tab — see [chatListRows] for why both readers
         * here take it and not the user's current tab.
         */
        private const val ACTIVE: Long = 0
        private const val ALL_CONVERSATIONS: Long = 0
        private val NO_FOLDER: String? = null

        private const val NOT_REQUESTS: Long = 0

        /**
         * When the server is consulted, and with what — the whole timing policy, as a pure
         * operator over the input stream. No I/O, no store and no dispatcher of its own, so it
         * is asserted entirely on `runTest`'s virtual clock (`SearchPolicyTest`).
         *
         * That separation is the point rather than a convenience.
         */
        fun consultations(intents: Flow<SearchIntent>): Flow<SearchQuery> = intents
            .transformLatest { intent ->
                if (!intent.submit) delay(IDLE_MS)
                emit(intent.query)
            }
            .distinctUntilChanged()
            .filter { q -> q.isRunnable && q.terms.any { it.length >= MIN_TERM_CHARS } }

        /**
         * The hybrid merge: one row per message, the local row wins, recency order.
         *
         * Deduplication is by `serverId ?: localId`. Where both sources produced the same
         * message the local row wins, because it carries `seq` (which jump-to-message needs)
         * and `local_id` (which the conversation screen is keyed on) — the server row carries
         * neither and would render a hit the device demonstrably holds as one it does not. A
         * pending local row cannot collide in the other direction: it has no server id, so the
         * server has not acknowledged it and cannot be returning it.
         */
        fun merge(local: List<SearchHit>, server: List<SearchHit>): List<SearchHit> {
            val byKey = LinkedHashMap<String, SearchHit>(local.size + server.size)
            server.forEach { byKey[it.key] = it }
            // Local second and unconditionally, so it overwrites: local wins by insertion
            // order rather than by a conditional anybody could invert.
            local.forEach { byKey[it.key] = it }
            return byKey.values.sortedWith(
                compareByDescending<SearchHit> { it.createdAt ?: Long.MIN_VALUE }.thenByDescending { it.key },
            )
        }
    }
}

private fun LocalSearch.toHit() = SearchHit(
    key = server_id ?: local_id,
    conversationId = conversation_id,
    localId = local_id,
    serverId = server_id,
    senderId = sender_id,
    body = body,
    createdAt = created_at,
    seq = seq,
)

/**
 * A server row. `localId` and `seq` are null by construction — this device does not hold it,
 * which is exactly what the results screen renders the "not on this device yet" affordance
 * from. If the device does hold it, [SearchRepository.merge] replaces this row with the local
 * one, which carries both.
 *
 * `cid` comes from the wrapper and goes in as `toLocal`'s `fallbackCid` does everywhere else:
 * the server sends the conversation id once per container, not on every message.
 */
private fun WireSearchHit.toHit() = SearchHit(
    key = message.id,
    conversationId = message.conversationId ?: cid,
    serverId = message.id,
    senderId = message.senderId,
    body = message.body,
    createdAt = Timestamps.parseMillis(message.createdAt),
)
