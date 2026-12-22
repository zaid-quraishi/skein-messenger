package chat.skein

/**
 * The client half of the trace.
 *
 * `client_id` is the trace id on both sides. Not a request id and not W3C `traceparent`: a
 * request id changes on retry, and with a durable offline outbox the retry IS the story.
 * `client_id` is minted here, at compose time, is already in the envelope, and is stable across
 * every attempt of one logical send -- which is what makes `grep <client_id>` return the whole
 * path from a user tapping send to the peer's device rendering it.
 */
object ClientLog {

    const val TAG_OUTBOX = "SkeinOutbox"

    const val TAG_SYNC = "SkeinSync"

    const val TAG_PUSH = "SkeinPush"

    /** The store's own tag. */
    const val TAG_DB = "SkeinDb"

    /**
     * Search's own tag, carrying failed server calls only. A failed search is silent to the
     * user — the local half is already rendered and correct as far as it goes — so this line is
     * the only thing that distinguishes "the server half always failed" from "the server half
     * ran and found nothing", which is the distinction `SyncEngine`'s `runCatching` blocks were
     * given logging for.
     *
     * The query never appears on it.
     */
    const val TAG_SEARCH = "SkeinSearch"

    /**
     * Replaced by the Android application with one that writes to `android.util.Log`. A no-op
     * by default, so the JVM target and every unit test pay nothing and need no logging
     * framework on the classpath.
     */
    var sink: (tag: String, line: String) -> Unit = { _, _ -> }

    fun outboxEnqueued(clientId: String, cid: String, op: String) {
        write(TAG_OUTBOX, "outbox.enqueued", clientId, "cid=$cid", "op=$op")
    }

    fun outboxAttempt(clientId: String, cid: String, attempt: Long, nextDelayMs: Long? = null) {
        write(
            TAG_OUTBOX,
            "outbox.attempt",
            clientId,
            "cid=$cid",
            "attempt=$attempt",
            nextDelayMs?.let { "next_delay_ms=$it" },
        )
    }

    fun outboxAcked(clientId: String, cid: String, seq: Long?, rttMs: Long?) {
        write(TAG_OUTBOX, "outbox.acked", clientId, "cid=$cid", seq?.let { "seq=$it" }, rttMs?.let { "rtt_ms=$it" })
    }

    /** Permanent, not transient: the row is parked and will not be retried. */
    fun outboxFailed(clientId: String, cid: String, code: String) {
        write(TAG_OUTBOX, "outbox.failed", clientId, "cid=$cid", "code=$code")
    }

    /**
     * A send ack landed more than one past the local frontier: a fan-out frame between them
     * was lost, and the conversation is being resynced to fill the hole. One line per
     * detection so a rig or a field report can count how often frames actually drop.
     */
    fun seqGapDetected(cid: String, clientId: String) {
        write(TAG_SYNC, "sync.seq_gap", clientId, "cid=$cid")
    }

    /** No client_id: a wake is content-free and names only a conversation. */
    fun pushReceived(cid: String) {
        write(TAG_PUSH, "push.received", null, "cid=$cid")
    }

    fun syncApplied(cid: String, applied: Int, lastRev: Long, hasMore: Boolean) {
        write(TAG_SYNC, "sync.applied", null, "cid=$cid", "applied=$applied", "last_rev=$lastRev", "has_more=$hasMore")
    }

    fun deliveredAdvanced(cid: String, seq: Long) {
        write(TAG_SYNC, "delivered.advanced", null, "cid=$cid", "seq=$seq")
    }

    /** The FTS5 gate's one line. */
    fun dbFts5(present: Boolean, sqliteVersion: String, compileOption: String) {
        write(TAG_DB, "db.fts5", null, "present=$present", "sqlite=$sqliteVersion", "compile_option=$compileOption")
    }

    private fun write(tag: String, event: String, clientId: String?, vararg fields: String?) {
        val parts = buildList {
            add(event)
            if (clientId != null) add("client_id=$clientId")
            fields.filterNotNull().forEach(::add)
        }

        sink(tag, parts.joinToString(" "))
    }
}
