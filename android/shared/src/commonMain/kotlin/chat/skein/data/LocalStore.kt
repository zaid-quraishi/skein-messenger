package chat.skein.data

import chat.skein.db.SkeinDb
import chat.skein.platform.MediaPlatform
import kotlinx.coroutines.CancellationException

/**
 * The copy of one account that this handset holds, and the one operation that removes it.
 *
 * `skein.db` is a single file with no account in its name — `AndroidPlatform` opens
 * `"skein.db"` and always has — so the store is only ever correct while exactly one account
 * owns it. Nothing enforced that. [SessionStore.clear] removed six keys from `sync_state`,
 * which forgets a credential and leaves every conversation, message, attachment and contact of
 * the account that just left sitting in a database the next person to sign in reads.
 */
class LocalStore(private val db: SkeinDb, private val write: TransactionRunner, private val media: MediaPlatform) {
    /**
     * Every row of the account's tables, then every file they named.
     *
     * `sync_state` is untouched by the statement itself on purpose — it is the one table
     * holding facts about the HANDSET rather than the account, and [SessionStore.clear] owns
     * that division key by key. [inSameTransaction] is how the account-scoped HALF of that
     * division still commits atomically with the rows: [SessionStore.endSession] passes its own
     * key removals in, so the two cannot be separated by a process death.
     */
    suspend fun wipe(inSameTransaction: () -> Unit = {}) {
        write.transaction {
            db.wipeQueries.wipeAccountData()
            inSameTransaction()
        }
        purgeMedia()
    }

    /** The bytes, in the four flat directories this app writes the ACCOUNT's to. */
    suspend fun purgeMedia() {
        runCatching {
            val cache = media.cacheDir()
            for (dir in listOf(media.outboxDir(), cache, "$cache/stories", MediaPaths.exports(media))) {
                runCatching { media.list(dir).forEach { media.delete(it) } }
                    .onFailure { if (it is CancellationException) throw it }
            }
        }.onFailure { if (it is CancellationException) throw it }
    }
}
