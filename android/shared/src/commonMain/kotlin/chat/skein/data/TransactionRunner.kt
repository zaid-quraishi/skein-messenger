package chat.skein.data

import chat.skein.db.SkeinDb
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * Every mutation in the app goes through here.
 *
 * All writes run on `Dispatchers.IO.limitedParallelism(1)` because WAL permits exactly one
 * writer; serialising in Kotlin deletes the entire retry-on-`SQLITE_BUSY` code path.
 */
class TransactionRunner(private val db: SkeinDb, private val writeDispatcher: CoroutineDispatcher) {
    suspend fun <T> write(block: () -> T): T = withContext(writeDispatcher) { block() }

    /** One transaction, no suspension points inside. */
    suspend fun <T> transaction(block: () -> T): T = withContext(writeDispatcher) { db.transactionWithResult { block() } }
}
