package chat.skein.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import chat.skein.data.Presence
import chat.skein.net.SocketState
import chat.skein.platform.NetworkStatus
import chat.skein.resources.Res
import chat.skein.resources.connection_connecting
import chat.skein.resources.connection_waiting
import chat.skein.resources.date_day_month
import chat.skein.resources.date_day_month_year
import chat.skein.resources.header_last_seen_date
import chat.skein.resources.header_last_seen_today
import chat.skein.resources.header_last_seen_yesterday
import chat.skein.resources.header_members
import chat.skein.resources.header_online
import chat.skein.resources.header_typing
import chat.skein.resources.header_typing_many
import chat.skein.resources.header_typing_one
import chat.skein.resources.header_typing_two
import kotlinx.coroutines.delay
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.TimeZone
import kotlinx.datetime.minus
import kotlinx.datetime.toLocalDateTime
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import kotlin.time.Instant

sealed interface HeaderLine {
    data class Connection(val title: ConnectionTitle) : HeaderLine

    /**
     * Who is typing: first names in a group, oldest first; nobody named in a one-to-one chat.
     */
    data class Typing(val names: List<String>) : HeaderLine

    data object Online : HeaderLine

    data class LastSeen(val at: Long) : HeaderLine

    data class Members(val count: Long) : HeaderLine

    data class About(val text: String) : HeaderLine

    data object None : HeaderLine
}

/** The connection in words: the radio is gone, or the socket is taking its time. */
enum class ConnectionTitle { Waiting, Connecting }

fun headerLine(state: ConversationUi, presence: Presence, connection: ConnectionTitle?): HeaderLine = when {
    connection != null -> HeaderLine.Connection(connection)
    state.typingUserIds.isNotEmpty() -> HeaderLine.Typing(if (state.isGroup) state.typingNames else emptyList())
    state.isGroup -> HeaderLine.Members(state.memberCount)
    presence is Presence.Online -> HeaderLine.Online
    presence is Presence.LastSeen && presence.at > 0 -> HeaderLine.LastSeen(presence.at)
    !state.peerAbout.isNullOrEmpty() -> HeaderLine.About(state.peerAbout)
    else -> HeaderLine.None
}

/**
 * [line] in words. Minutes at most, never seconds: the instant arrives floored to the minute.
 */
@Composable
internal fun headerLineText(line: HeaderLine, isGroup: Boolean, now: Long, zone: TimeZone): String = when (line) {
    is HeaderLine.Connection -> stringResource(
        if (line.title == ConnectionTitle.Waiting) Res.string.connection_waiting else Res.string.connection_connecting,
    )

    is HeaderLine.Typing -> typingPhrase(line.names, isGroup)

    HeaderLine.Online -> stringResource(Res.string.header_online)

    is HeaderLine.LastSeen -> lastSeenText(line.at, now, zone)

    is HeaderLine.Members -> pluralStringResource(Res.plurals.header_members, line.count.toInt(), line.count.toInt())

    is HeaderLine.About -> line.text

    HeaderLine.None -> ""
}

/**
 * Who is typing, in words: "typing…" in a one-to-one chat; in a group "Priya is typing…",
 * "Priya and Kabir are typing…", "3 people are typing…". Reusable on purpose: the chat list's
 * row words typing through this too, so the two never disagree.
 */
@Composable
internal fun typingPhrase(names: List<String>, isGroup: Boolean): String = when {
    !isGroup || names.isEmpty() -> stringResource(Res.string.header_typing)
    names.size == 1 -> stringResource(Res.string.header_typing_one, names[0])
    names.size == 2 -> stringResource(Res.string.header_typing_two, names[0], names[1])
    else -> stringResource(Res.string.header_typing_many, names.size)
}

/**
 * "last seen today at 00:28", "yesterday at 21:10", "20 September", "20 September 2025".
 */
@Composable
private fun lastSeenText(at: Long, now: Long, zone: TimeZone): String {
    val seen = Instant.fromEpochMilliseconds(at).toLocalDateTime(zone)
    val today = Instant.fromEpochMilliseconds(now).toLocalDateTime(zone).date
    val time = "${seen.hour.toString().padStart(2, '0')}:${seen.minute.toString().padStart(2, '0')}"
    return when {
        seen.date == today -> stringResource(Res.string.header_last_seen_today, time)

        seen.date == today.minus(1, DateTimeUnit.DAY) -> stringResource(Res.string.header_last_seen_yesterday, time)

        seen.year == today.year -> stringResource(
            Res.string.header_last_seen_date,
            stringResource(Res.string.date_day_month, seen.day, stringResource(monthName(seen.month))),
        )

        else -> stringResource(
            Res.string.header_last_seen_date,
            stringResource(Res.string.date_day_month_year, seen.day, stringResource(monthName(seen.month)), seen.year),
        )
    }
}

/** A person's first name, as the typing line names them: the display name's first word. */
internal fun firstName(name: String): String = name.trim().split(WHITESPACE).first()

/**
 * The connection in words: the radio gone says so at once; the socket weaving says
 * "Connecting…" only after [CONNECTING_AFTER_MS], so it does not flash on every resume; live
 * says nothing.
 */
fun connectionTitle(state: ThreadState, sinceMillis: Long): ConnectionTitle? = when (state) {
    ThreadState.Frayed -> ConnectionTitle.Waiting
    ThreadState.Weaving -> if (sinceMillis > CONNECTING_AFTER_MS) ConnectionTitle.Connecting else null
    ThreadState.Live -> null
}

/**
 * [connectionTitle] for a live [state]: it re-reads once the weave has lasted long enough.
 */
@Composable
internal fun rememberConnectionTitle(state: ThreadState): ConnectionTitle? {
    var since by remember(state) { mutableLongStateOf(0L) }
    LaunchedEffect(state) {
        if (state == ThreadState.Weaving) {
            delay(CONNECTING_AFTER_MS + 1)
            since = CONNECTING_AFTER_MS + 1
        }
    }
    return connectionTitle(state, since)
}

/**
 * What the [SyncThread] shows, for every screen: subscribed is live; a radio that is gone
 * frays; anything on the way weaves. The decoy never subscribes, so under it the line follows
 * the network itself: flat on a validated network, as the real app's goes flat within a
 * second. Weaving for ever would be a tell on the first screen.
 */
fun threadStateOf(socket: SocketState, net: NetworkStatus, isDecoy: Boolean): ThreadState = when {
    socket == SocketState.Subscribed -> ThreadState.Live
    net is NetworkStatus.Offline -> ThreadState.Frayed
    isDecoy && net is NetworkStatus.Validated -> ThreadState.Live
    else -> ThreadState.Weaving
}

private const val CONNECTING_AFTER_MS = 1_500L

private val WHITESPACE = Regex("\\s+")
