package chat.skein.ui

import androidx.compose.runtime.Immutable
import chat.skein.data.AttachmentKind
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.math.abs
import kotlin.time.Instant

/** Where a message sits in its run of messages from one sender, chronologically. */
enum class RunPosition { Single, First, Middle, Last }

data class UnreadMarker(val firstUnreadSeq: Long, val count: Long)

/**
 * One item of the transcript list. Newest first, like the list itself.
 *
 * @property key the bubble's `localId`, stable across its acknowledgement; for an album, its
 *  OLDEST member's, which does not change as newer members join.
 * @property bubble for an album, the NEWEST member: its time and its tick lead.
 * @property album four or more members, chronological; null for a single message.
 * @property showName a group, not mine, the first of its run.
 * @property showAvatar a group, not mine, the last of its run.
 * @property avatarGutter a group, not mine: the gutter is kept even without an avatar, so a run's
 *  bubbles line up.
 * @property dayBreak the `createdAt` of the day this row opens, or null.
 * @property unreadDivider the unread count, on the first unread row only.
 * @property jumbo 1 to 3 for an emoji-only body, drawn large with no bubble; null otherwise.
 */
@Immutable // Built once per emission and never changed, so a row equal to the last one skips.
data class TranscriptRow(
    val key: String,
    val bubble: Bubble,
    val album: List<Bubble>? = null,
    val run: RunPosition,
    val showName: Boolean,
    val showAvatar: Boolean,
    val avatarGutter: Boolean,
    val dayBreak: Long?,
    val unreadDivider: Long?,
    val jumbo: Int?,
) {
    /** Every message this row draws, chronological: the album's members, or the one bubble. */
    val members: List<Bubble> get() = album ?: listOf(bubble)
}

/** The last emission's rows, handed back while a new emission's are equal. */
internal class SameRows {
    private var last: List<TranscriptRow> = emptyList()

    fun of(rows: List<TranscriptRow>): List<TranscriptRow> = (if (rows == last) last else rows).also { last = it }
}

/** How many times [transcriptRows] ran: a test seam for the pipeline's cost. */
internal var transcriptRowsRuns = 0

/**
 * The transcript's rows, computed once per emission in the ViewModel so the screen stays pure
 * layout and every rule is a `TranscriptRowsTest` case.
 *
 * @param bubbles newest first, as `ConversationUi.bubbles`.
 * @return newest first.
 */
internal fun transcriptRows(bubbles: List<Bubble>, isGroup: Boolean, marker: UnreadMarker?, zone: TimeZone): List<TranscriptRow> {
    transcriptRowsRuns++
    if (bubbles.isEmpty()) return emptyList()
    val units = albums(bubbles.asReversed())
    val dividerAt =
        marker?.let { m ->
            units.indexOfFirst { unit ->
                unit.any {
                    !it.mine && (it.seq ?: Long.MAX_VALUE) >= m.firstUnreadSeq &&
                        it.seq != null
                }
            }
        }
            ?: -1
    val days = units.map { it.first().createdAt.localDate(zone) }
    val joined = BooleanArray(units.size) { i ->
        i > 0 && i != dividerAt && days[i] == days[i - 1] && sameRun(units[i - 1].last(), units[i].first())
    }
    val rows = units.mapIndexed { i, unit ->
        val toPrev = joined[i]
        val toNext = i + 1 < units.size && joined[i + 1]
        val run = when {
            toPrev && toNext -> RunPosition.Middle
            toPrev -> RunPosition.Last
            toNext -> RunPosition.First
            else -> RunPosition.Single
        }
        val lead = unit.last()
        val others = isGroup && !lead.mine && !lead.system
        TranscriptRow(
            key = unit.first().localId,
            bubble = lead,
            album = unit.takeIf { it.size >= ALBUM_MIN },
            run = run,
            showName = others && (run == RunPosition.First || run == RunPosition.Single),
            showAvatar = others && (run == RunPosition.Last || run == RunPosition.Single),
            avatarGutter = others,
            dayBreak = unit.first().createdAt.takeIf { i == 0 || days[i] != days[i - 1] },
            unreadDivider = marker?.count?.takeIf { i == dividerAt },
            jumbo = lead.takeIf { unit.size == 1 }?.let(::jumboOf),
        )
    }
    return rows.asReversed()
}

/** Two chronologically adjacent messages are one run. */
private fun sameRun(earlier: Bubble, later: Bubble): Boolean = !earlier.system &&
    !later.system &&
    earlier.senderId == later.senderId &&
    // Absolute: two messages a second apart can carry server stamps a hair out of `seq` order.
    abs(later.createdAt - earlier.createdAt) <= RUN_GAP_MS

/**
 * Groups [chronological] into units: four or more consecutive album-eligible photos or videos
 * from one sender, each within [ALBUM_GAP_MS] of the one before, become one unit; everything
 * else is a unit of one.
 */
private fun albums(chronological: List<Bubble>): List<List<Bubble>> {
    val out = ArrayList<List<Bubble>>(chronological.size)
    var i = 0
    while (i < chronological.size) {
        var j = i + 1
        if (albumEligible(chronological[i])) {
            while (j < chronological.size && joinsAlbum(chronological[j - 1], chronological[j])) j++
        }
        if (j - i >= ALBUM_MIN) {
            out += chronological.subList(i, j).toList()
        } else {
            for (k in i until j) out += listOf(chronological[k])
        }
        i = j
    }
    return out
}

private fun joinsAlbum(previous: Bubble, next: Bubble): Boolean = albumEligible(next) &&
    next.senderId == previous.senderId &&
    when {
        previous.albumId != null || next.albumId != null -> previous.albumId == next.albumId
        else -> abs(next.createdAt - previous.createdAt) <= ALBUM_GAP_MS
    }

private fun albumEligible(bubble: Bubble): Boolean {
    val attachment = bubble.attachment ?: return false
    return !bubble.deleted &&
        !bubble.system &&
        bubble.sendState != SendState.Failed &&
        (attachment.kind == AttachmentKind.IMAGE || attachment.kind == AttachmentKind.VIDEO) &&
        !attachment.animated &&
        !attachment.borderless &&
        bubble.body.isNullOrEmpty() &&
        bubble.quote == null &&
        bubble.reactions.isEmpty()
}

private fun jumboOf(bubble: Bubble): Int? {
    val plain = !bubble.deleted &&
        !bubble.system &&
        bubble.attachment == null &&
        bubble.quote == null &&
        bubble.preview == null &&
        bubble.poll == null &&
        bubble.sticker == null &&
        bubble.contact == null &&
        bubble.location == null
    return if (plain) jumboEmojiCount(bubble.body) else null
}

private fun Long.localDate(zone: TimeZone): LocalDate = Instant.fromEpochMilliseconds(this).toLocalDateTime(zone).date

private const val RUN_GAP_MS = 5 * 60_000L
private const val ALBUM_GAP_MS = 60_000L
private const val ALBUM_MIN = 4
