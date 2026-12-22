package chat.skein.debug

object HaltPoints {
    const val RENDERED: String = "rendered"
    const val OUTBOX_COMMITTED: String = "outbox_committed"
    const val ACK_RECEIVED: String = "ack_received"
    const val SYNC_BATCH_RECEIVED: String = "sync_batch_received"
    const val SYNC_BATCH_COMMITTED: String = "sync_batch_committed"

    /** All five, for a test to assert against without hand-copying the list. */
    val ALL: Set<String> = setOf(RENDERED, OUTBOX_COMMITTED, ACK_RECEIVED, SYNC_BATCH_RECEIVED, SYNC_BATCH_COMMITTED)

    /** Replaced wholesale by the debug receiver when it arms a point; a no-op otherwise. */
    @Volatile
    var hook: (String) -> Unit = {}

    /** Called at each of the five real code sites. A no-op unless [hook] was armed. */
    fun haltIfArmed(point: String) = hook(point)
}
