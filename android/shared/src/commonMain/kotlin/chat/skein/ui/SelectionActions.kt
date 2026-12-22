package chat.skein.ui

import chat.skein.resources.Res
import chat.skein.resources.action_pin
import chat.skein.resources.action_star
import chat.skein.resources.action_unpin
import chat.skein.resources.action_unstar
import kotlinx.datetime.TimeZone
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime
import org.jetbrains.compose.resources.StringResource
import kotlin.time.Instant

/**
 * What the selection bar offers for the selected messages: a flag per action, or the label to
 * draw for the two that have two (Star/Unstar, Pin/Unpin). A false or a null is not drawn —
 * hidden, not disabled, on the member list's rule that an affordance that cannot work should
 * not be there.
 */
data class SelectionActions(
    val reply: Boolean = false,
    val star: StringResource? = null,
    val copy: Boolean = false,
    val forward: Boolean = false,
    val delete: Boolean = false,
    val info: Boolean = false,
    val edit: Boolean = false,
    val pin: StringResource? = null,
    val report: Boolean = false,
    val closePoll: Boolean = false,
    val replyInThread: Boolean = false,
    val viewThread: ThreadCount? = null,
    val selectText: Boolean = false,
)

/**
 * How many replies "View thread (N)" names: derived from the local rows, and [atLeast] while
 * the chat is partially synced, when this device may not hold them all, which the label writes
 * as "N+".
 */
data class ThreadCount(val replies: Long, val atLeast: Boolean)

/** The selection bar's actions, as one pure function. */
fun selectionActions(
    selected: List<Bubble>,
    isGroup: Boolean,
    canPin: Boolean,
    pinnedIds: Set<String>,
    partiallySynced: Boolean = false,
    /** Whether the composer is there to reply from. */
    canReply: Boolean = true,
): SelectionActions {
    if (selected.isEmpty() || !selected.all { it.menuable() }) return SelectionActions()
    val any = SelectionActions(
        star = if (selected.all { it.starred }) Res.string.action_unstar else Res.string.action_star,
        copy = selected.all { !it.body.isNullOrEmpty() },
        forward = selected.none { it.system },
        delete = selected.all { it.mine },
    )
    val one = selected.singleOrNull() ?: return any
    val offer = oneOnly(any, one, isGroup, canPin, pinnedIds, partiallySynced)
    return if (canReply) offer else offer.copy(reply = false)
}

/**
 * [any] plus what only one selected message offers: every entry in the overflow, and Reply.
 */
private fun oneOnly(
    any: SelectionActions,
    one: Bubble,
    isGroup: Boolean,
    canPin: Boolean,
    pinnedIds: Set<String>,
    partiallySynced: Boolean,
): SelectionActions {
    val acknowledged = one.serverId != null
    val threaded = !one.system && acknowledged
    return any.copy(
        reply = one.asQuote() != null,
        info = one.mine && isGroup && acknowledged,
        edit = one.mine && editOffered(one),
        pin = if (canPin && threaded) {
            if (one.localId in pinnedIds) Res.string.action_unpin else Res.string.action_pin
        } else {
            null
        },
        report = !one.mine && one.senderId != null && acknowledged,
        closePoll = one.mine && acknowledged && one.poll?.closed == false,
        replyInThread = threaded,
        viewThread = if (threaded && one.replyCount > 0) ThreadCount(one.replyCount, partiallySynced) else null,
        selectText = !one.body.isNullOrEmpty(),
    )
}

internal fun copiedText(selected: List<Bubble>, you: String, zone: TimeZone): String {
    val single = selected.singleOrNull()
    if (single != null) return single.body.orEmpty()
    return selected.sortedBy { it.seq }.joinToString("\n") { b ->
        val at = Instant.fromEpochMilliseconds(b.createdAt).toLocalDateTime(zone)
        val stamp = "${two(at.day)}/${two(at.month.number)}, ${two(at.hour)}:${two(at.minute)}"
        val name = if (b.mine) you else b.authorName ?: b.senderName
        if (name == null) "[$stamp] ${b.body.orEmpty()}" else "[$stamp] $name: ${b.body.orEmpty()}"
    }
}

private fun two(n: Int) = n.toString().padStart(2, '0')

/**
 * Whether a long-press may select this message: [menuable], which is today's menu gate moved,
 * and not a system row. Queued and failed messages keep their inline Retry and Delete.
 */
internal fun Bubble.selectable(): Boolean = menuable() && !system

internal fun prunedSelection(ids: Set<String>, bubbles: List<Bubble>): Set<String> {
    if (ids.isEmpty()) return ids
    val live = bubbles.filter { it.selectable() }.mapTo(HashSet()) { it.localId }
    return ids.filterTo(LinkedHashSet()) { it in live }
}
