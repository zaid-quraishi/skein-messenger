package chat.skein.data

import kotlinx.coroutines.delay

/**
 * Cross-device drafts: the two decisions behind newest wins, and never under your fingers.
 *
 * Both decisions are made in places a test cannot easily reach — one inside
 * `ConversationRepository.applyDelta`'s transaction, one inside a `LaunchedEffect` in
 * `ConversationScreen` — and both are the kind of rule that fails silently.
 */
object DraftSync {

    const val SAVE_QUIET_MS = 500L

    const val PUT_QUIET_MS = 1_500L

    /** What a delta's conversation row means for the draft already on this device. */
    sealed interface Decision {
        /** The served draft is newer and nothing is being typed into: take it, stamp and all. */
        data class Apply(val draft: String, val updatedAt: Long) : Decision

        /**
         * The delta served NO draft for a row the server is known to have held one for: a send
         * emptied it (`SendMessage`'s step 3b, inside the send transaction) or another device
         * cleared it. Takes the stamp with the text rather than leaving a tombstone — see
         * `Conversation.sq::applyDraft` for what a tombstone would cost.
         */
        data object Clear : Decision

        /** Nothing to do — the local draft stands, whatever it is. */
        data object Keep : Decision
    }

    /**
     * @param served the `draft` the delta carried, or null when it carried none. Absence is
     *  the clear signal — the serialiser omits both keys rather than emitting nulls, so there
     *  is exactly one spelling of "no draft" to read.
     * @param servedAt the `draft_updated_at` beside it, epoch ms. Null with a non-null [served]
     *  is a payload no current server produces (the two keys are emitted together or not at
     *  all), and it is answered with [Decision.Keep] rather than with an assumed stamp: a draft
     *  whose age is unknown cannot be shown to be newer, and guessing would overwrite the
     *  user's text on the strength of a malformed row.
     * @param localAt `conversation.draft_updated_at` — the stamp minted beside the local TEXT.
     *  Null is a draft written before schema v17, and it loses every comparison it takes part
     *  in, which is exactly right: a stamp nobody minted cannot be newer than one somebody did.
     * @param localSynced `conversation.draft_synced` — whether the server is KNOWN to hold a
     *  draft for this row. The clear arm's only gate: absence can mean "the server dropped it"
     *  just for a draft the server was ever told about, so one this device typed and never
     *  managed to push survives the server's silence.
     */
    fun decide(served: String?, servedAt: Long?, localAt: Long?, localSynced: Boolean, focused: Boolean): Decision = when {
        focused -> Decision.Keep

        served == null -> if (localSynced) Decision.Clear else Decision.Keep

        servedAt == null -> Decision.Keep

        // Strictly newer, so an EQUAL stamp is a refusal — the server's own rule for the same
        // comparison, and the same stamp is the same draft. The common case for equality is
        // this device's own draft coming back on the next delta, and re-applying it would be a
        // write per poll forever.
        localAt != null && servedAt <= localAt -> Decision.Keep

        else -> Decision.Apply(served, servedAt)
    }

    /**
     * What a push carries: the text as it is STORED, and the stamp minted beside it.
     *
     * Read back when the request is made rather than captured when the debounce was armed —
     * the two are the same text, and reading it back is what makes the stamp on the wire the
     * stamp that is stored. The web's `pushDraft` says the same of its own store.
     */
    data class Push(val draft: String?, val updatedAt: Long)

    suspend fun afterKeystroke(save: suspend () -> Unit, push: suspend () -> Unit) {
        delay(SAVE_QUIET_MS)
        save()
        delay(PUT_QUIET_MS - SAVE_QUIET_MS)
        push()
    }
}
