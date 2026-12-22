package chat.skein.data

import chat.skein.db.SkeinDb
import chat.skein.net.WireReaction

class ReactionRepository(private val db: SkeinDb, private val write: TransactionRunner, private val session: SessionStore) {
    /**
     * Set or replace one user's reaction. Re-reacting with a different emoji REPLACES rather
     * than accumulating — the one-per-user rule, held by the primary key on both sides.
     */
    fun upsertOne(localId: String, userId: String, emoji: String) = db.reactionQueries.upsertOne(localId, userId, emoji)

    /** Clear one named user's reaction. */
    fun deleteOne(localId: String, userId: String) = db.reactionQueries.deleteOne(localId, userId)

    /**
     * Replace a message's whole list from the wire, rev-gated against the rev the message
     * upsert has already settled. Must run after that upsert; see [replaceAll]'s definition in
     * `Mappers.kt` for why the ordering is load-bearing.
     */
    fun replaceAll(localId: String, reactions: List<WireReaction>, rev: Long?) = db.reactionQueries.replaceAll(localId, reactions, rev)

    /**
     * Remove this device's user's reaction on a message — the failure path.
     *
     * Every terminal outcome of a `msg.react` (`message_gone`, `not_reactable`, an invalid
     * emoji, a 404) means the server holds no reaction from me on that message, so "delete my
     * row" is correct in all of them with no case analysis. The chip vanishing IS the failure
     * signal; there is no failed-reaction UI.
     *
     * A no-op with no session: there is no "my row" to remove without a user id, and a cleared
     * session has already taken the whole store's meaning with it.
     */
    suspend fun dropMine(localId: String) {
        val me = session.peek()?.userId ?: return
        write.write { db.reactionQueries.dropMine(localId, me) }
    }
}
