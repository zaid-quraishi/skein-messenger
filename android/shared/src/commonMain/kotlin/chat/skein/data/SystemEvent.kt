package chat.skein.data

import chat.skein.db.SkeinDb
import chat.skein.net.SkeinJson
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The decoded `{k,a,t,r,v}` body of a `system` message.
 *
 * The body is compact, machine-readable and language-neutral — never pre-rendered English.
 * Three reasons, ascending: localisation later needs no migration; display names change, and
 * pre-rendered text would freeze "Ravi added Asha" into history so that Ravi renaming himself
 * makes his own group's history lie about him; and it is ~45 bytes rather than ~40 growing
 * characters.
 */
@Serializable
data class SystemEvent(
    @SerialName("k") val kind: String,
    @SerialName("a") val actor: String? = null,
    @SerialName("t") val targets: List<String> = emptyList(),
    @SerialName("r") val role: String? = null,
    @SerialName("v") val value: String? = null,
) {
    val known: Boolean get() = kind in KINDS

    /**
     * The role a role-change kind puts the target into. Prefers the wire's `r`; derives it
     * from the kind when absent, so the two can never disagree in a way that matters.
     */
    val roleFor: String?
        get() = when (kind) {
            MEMBER_PROMOTED -> role ?: ADMIN
            MEMBER_DEMOTED -> role ?: MEMBER
            else -> null
        }

    companion object {
        const val GROUP_CREATED = "group_created"
        const val MEMBER_ADDED = "member_added"
        const val MEMBER_REMOVED = "member_removed"
        const val MEMBER_LEFT = "member_left"
        const val MEMBER_PROMOTED = "member_promoted"
        const val MEMBER_DEMOTED = "member_demoted"
        const val TITLE_CHANGED = "title_changed"
        const val AVATAR_CHANGED = "avatar_changed"

        /** The disappearing timer changed: `v` is seconds as a string, '' for off. */
        const val TIMER_CHANGED = "timer_changed"

        /** An arrival through an invite link: the JOINER is the actor. */
        const val MEMBER_JOINED = "member_joined"

        /** The description changed: no `v` — the text rides the roster read. */
        const val DESCRIPTION_CHANGED = "description_changed"

        /** A permission changed: `v` is `"<setting>=on|off"`. */
        const val PERMISSIONS_CHANGED = "permissions_changed"

        const val MEMBERS_CAN_SEND = "members_can_send"
        const val MEMBERS_CAN_EDIT_INFO = "members_can_edit_info"

        const val ADMIN = "admin"
        const val MEMBER = "member"

        /** The eight permitted kinds. */
        val KINDS: Set<String> = setOf(
            GROUP_CREATED,
            MEMBER_ADDED,
            MEMBER_REMOVED,
            MEMBER_LEFT,
            MEMBER_PROMOTED,
            MEMBER_DEMOTED,
            TITLE_CHANGED,
            AVATAR_CHANGED,
            TIMER_CHANGED,
            MEMBER_JOINED,
            DESCRIPTION_CHANGED,
            PERMISSIONS_CHANGED,
        )

        fun parse(body: String?): SystemEvent? {
            if (body.isNullOrBlank()) return null
            return runCatching { SkeinJson.decodeFromString(serializer(), body) }.getOrNull()
        }
    }
}

/**
 * Applies the roster-affecting kinds of one committed batch to the local `participant` table,
 * in `seq` order.
 *
 * Order matters and batch order is not it: a sync batch is ordered by `rev`, so an
 * `member_removed` at seq 12 can arrive after a `member_added` at seq 501 and replaying it in
 * arrival order would resurrect a departed member. Sorting by `seq` here is the whole fix; rows
 * with no `seq` are unacknowledged local sends and can never be system messages.
 */
fun SkeinDb.applySystemEvents(cid: String, messages: List<LocalMessage>, now: Long) {
    messages.asSequence()
        .filter { it.type == "system" && it.seq != null }
        .sortedBy { it.seq }
        .mapNotNull { SystemEvent.parse(it.body) }
        .forEach { applyRosterEffect(cid, it, now) }
}

/**
 * Whether any of these system-message [bodies] in group [cid] names a person this device holds
 * no `user` row for. Such a line — and the chat-list preview drawn from the same body — can
 * only say "Someone" until the roster fetch brings the profile. One rule for both arrival
 * paths, the live frame and the sync batch. Runs inside the caller's read.
 */
fun SkeinDb.namesUnknownUser(cid: String, bodies: List<String?>): Boolean {
    val ids = bodies.mapNotNull { SystemEvent.parse(it) }.flatMap { listOfNotNull(it.actor) + it.targets }
    return ids.isNotEmpty() &&
        conversationQueries.byId(cid).executeAsOneOrNull()?.type == "group" &&
        ids.any { userQueries.byId(it).executeAsOneOrNull() == null }
}

/**
 * One event's effect on the local roster. An unrecognised `k` changes no state and is not an
 * error — the forward-compatibility rule, enforced here rather than trusted to the `when`'s
 * else branch happening to be empty.
 */
private fun SkeinDb.applyRosterEffect(cid: String, event: SystemEvent, now: Long) {
    when (event.kind) {
        // Added with role `member` always: an ex-admin who is re-added returns as a member,
        // and the server never mints `member_added` carrying a role.
        SystemEvent.MEMBER_ADDED -> event.targets.forEach {
            participantQueries.upsertRosterMember(cid, it, SystemEvent.MEMBER, now)
        }

        SystemEvent.MEMBER_REMOVED -> event.targets.forEach { participantQueries.deleteMember(cid, it) }

        // `member_left` names no target — the actor IS the leaver. A null actor would mean the
        // server acted, which it never does for a leave, so the null case is a no-op rather
        // than a guess.
        SystemEvent.MEMBER_LEFT -> event.actor?.let { participantQueries.deleteMember(cid, it) }

        // `member_joined` is `member_left` at the opposite door: the ACTOR is the arrival and
        // there is no target, so it must not be read as targetless. Missing it left a member
        // who came in through an invite link absent from the local roster until the next
        // snapshot — invisible to the mention picker and to sender attribution, which is
        // exactly what this log exists to narrow.
        SystemEvent.MEMBER_JOINED ->
            event.actor?.let { participantQueries.upsertRosterMember(cid, it, SystemEvent.MEMBER, now) }

        SystemEvent.MEMBER_PROMOTED, SystemEvent.MEMBER_DEMOTED -> {
            val role = event.roleFor ?: return
            event.targets.forEach { participantQueries.setParticipantRole(role, cid, it) }
        }

        else -> Unit
    }
    // `member_count` is deliberately NOT touched here. It has two authoritative sources — the
    // delta's aggregate and the roster snapshot — and the log must not become a third.
    // Re-deriving it from `count(*)` would be actively wrong: the local participant set is only
    // a subset until the first snapshot lands (a group's delta row carries just the requester),
    // so a `member_added` arriving first would overwrite a correct server count of 500 with a
    // local count of 2. Every membership change advances the metadata delta cursor by
    // construction, so the count is never more than one poll stale.
}
