package chat.skein.data

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import chat.skein.net.SkeinApi
import chat.skein.net.SkeinApiException
import chat.skein.net.WireUser
import kotlinx.coroutines.CancellationException

/**
 * What a handle lookup actually answered.
 *
 * A type rather than a nullable, because the two refusals are not the same sentence and the
 * screen that renders them must say so. `GET /users?username=` answering 404 is the server
 * telling us there is nobody by that name; a timeout, a DNS failure, a 5xx or the endpoint's
 * 60-per-minute 429 is us never having asked successfully at all. Collapsing both into `null`
 * made an offline phone report a real, resolvable account as "No one by that name" — a lie in
 * the one direction that matters, because the reader concludes the handle they were given is
 * wrong and the screen offers nothing to retry.
 */
sealed interface UserLookup {
    /**
     * The endpoint answered with a profile, which has also been written to the local `user`
     * row.
     */
    data class Found(val user: WireUser) : UserLookup

    /**
     * The endpoint's own `404`, verbatim rather than inferred.
     *
     * It means "no one by that name" and nothing more specific: the same refusal comes back
     * for a provisional account, and the client is not the oracle that tells the two apart.
     */
    data object Missing : UserLookup

    /** No answer at all — offline, timed out, refused, rate-limited, or a 5xx. */
    data object Unreachable : UserLookup
}

/**
 * Profile resolution.
 *
 * Two lookups, both of which write straight into the local `user` table so that every consumer
 * — bubbles, event rows, the member list, the notifier — reads names from the one place it
 * already reads them from, as a Flow, and updates in place when a name lands. This repository
 * holds no cache of its own; there is one store and it is SQLite.
 */
class UserRepository(private val db: chat.skein.db.SkeinDb, private val write: TransactionRunner, private val api: SkeinApi) {

    /** Every held profile, live — the contact-card picker's list. */
    fun allFlow(): kotlinx.coroutines.flow.Flow<List<chat.skein.db.User>> =
        db.userQueries.allUsers().asFlow().mapToList(kotlinx.coroutines.Dispatchers.IO)

    /**
     * Exact, case-insensitive username lookup for the member picker.
     *
     * The lenient face of [lookup]: a search box wants one question answered — *is there a row
     * to show?* — and every reason for "no" reads the same in an empty result list. A caller
     * that has to TELL THE READER why there is nothing (the profile preview, which must not
     * say "No one by that name" about an account it merely failed to reach) calls [lookup]
     * instead.
     */
    suspend fun findByUsername(username: String): WireUser? = (lookup(username) as? UserLookup.Found)?.user

    /**
     * The same request, with its refusal intact.
     *
     * Total by construction — it answers with a [UserLookup] for every outcome and throws
     * nothing but [CancellationException], so a caller's `viewModelScope.launch` cannot die
     * with an uncaught throwable and leave a screen spinning forever.
     */
    suspend fun lookup(username: String): UserLookup {
        val cleaned = username.trim().removePrefix("@")
        if (cleaned.isEmpty()) return UserLookup.Missing
        val user = runCatching { api.userByUsername(cleaned) }.getOrElse { failure ->
            if (failure is CancellationException) throw failure
            val notFound = failure is SkeinApiException && failure.status == HTTP_NOT_FOUND
            return if (notFound) UserLookup.Missing else UserLookup.Unreachable
        }
        runCatching { persist(listOf(user)) }.onFailure { if (it is CancellationException) throw it }
        return UserLookup.Found(user)
    }

    /**
     * Batched profile fetch for ids this device holds no row for.
     *
     * Capped at the endpoint's 100 ids by the caller. The server scopes the answer to users
     * sharing a conversation with the requester and silently omits the rest, so a partial
     * answer is normal and is not an error: the ids that came back are written, the ones that
     * did not stay unresolved and simply render without a name.
     */
    suspend fun resolve(ids: List<String>) {
        if (ids.isEmpty()) return
        persist(api.usersByIds(ids))
    }

    private suspend fun persist(users: List<WireUser>) {
        if (users.isEmpty()) return
        write.transaction {
            users.forEach { wire ->
                val u = wire.toLocal()
                db.userQueries.upsertUser(u.id, u.username, u.displayName, u.avatarUrl, u.about, if (u.deleted) 1L else 0L)
            }
        }
    }

    private companion object {
        /**
         * The one status that means "there is nobody by that name" rather than "we failed to
         * ask".
         */
        const val HTTP_NOT_FOUND = 404
    }
}
