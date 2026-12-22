package chat.skein.ui

import chat.skein.data.AttachmentKind
import chat.skein.data.SystemEvent
import chat.skein.db.User
import chat.skein.format.Markdown

/*
 * Everything that turns a machine-readable marker into English.
 *
 * The server stores `{k,a,t,r,v}` bodies and `kind` previews precisely so that the reading
 * client decides the words.
 */

const val EVENT_PLACEHOLDER: String = "Conversation updated"

/**
 * A person whose profile this device does not hold yet. A system row degrades to this rather
 * than disappearing; a *bubble* does not.
 *
 * `internal` rather than `private` since the conversation export needs the same word for the
 * same case: an exported line whose author cannot be resolved must degrade to a stable
 * placeholder and never to the raw identifier, and one placeholder written twice is two words
 * for one idea.
 */
internal const val SOMEONE = "Someone"
private const val SOMEONE_MID = "someone"

/**
 * The tombstone, wherever a name is resolved through the `(String) -> String?` idiom this file
 * and `ExportText.kt` share — a bubble's sender, a system-message actor or target, a search or
 * starred hit, an export line. English and hardcoded like the rest of this file's words, on the
 * same rule [SOMEONE] states: nothing downstream of `systemEventText` or `exportLine` is
 * localised, so a translated marker here would be the one word in a transcript that changed
 * language while everything beside it did not.
 */
internal const val DELETED_ACCOUNT = "Deleted account"

/**
 * The one way a person is named from the local `user` table, for a system line, a sender label
 * or a chat-list preview: the tombstone for a deleted account, the display name, else null —
 * "not held yet", which a caller fetches and a system line renders as [SOMEONE]. Blank is "not
 * held" too: `WireUser.toLocal` stores "" when the server named nobody.
 */
fun profileName(byId: Map<String, User>): (String) -> String? =
    { id -> byId[id]?.let { if (it.deleted == 1L) DELETED_ACCOUNT else it.display_name.ifBlank { null } } }

/**
 * Beyond this many named targets the tail collapses to "and N others" — a group operation can
 * name up to 499 people and a chat transcript is not a roster.
 */
private const val MAX_NAMED_TARGETS = 3

/*
 * `Preview::MARKER` server-side — U+0001, START OF HEADING.
 *
 * Written as an ESCAPE, never as a literal control character: a raw U+0001 in source is
 * invisible in every editor and every diff, and a well-meaning "strip non-printables" pass
 * would silently turn this constant into the empty string -- after which startsWith("") is
 * true for every preview and the entire chat list reads "Conversation updated".
 */
private const val PREVIEW_MARKER = "\u0001"

/**
 * One system message's rendered line.
 *
 * @param body the stored `{k,a,t,r,v}` descriptor.
 * @param name resolves a user id to a display name from the local `user` table, at
 *  render time. That is what keeps history honest: a later display-name change is reflected
 *  everywhere without rewriting a single stored body, which pre-rendered English could not
 *  do.
 * @return the line to render, or [EVENT_PLACEHOLDER] for an unknown kind, an unparseable
 *  body, or a known kind whose payload is missing what it needs to say anything true.
 */
fun systemEventText(body: String?, name: (String) -> String?): String {
    val event = SystemEvent.parse(body) ?: return EVENT_PLACEHOLDER
    if (!event.known) return EVENT_PLACEHOLDER

    // `a` null means the SERVER acted (succession). Every other absence is a profile this
    // device has not synced yet, which degrades to a neutral word rather than a blank row.
    val actor = event.actor?.let { name(it) ?: SOMEONE }
    val targets = event.targets.map { name(it) ?: SOMEONE_MID }
    if (event.kind !in TARGETLESS && targets.isEmpty()) return EVENT_PLACEHOLDER

    val by = actor ?: SOMEONE
    val who = if (targets.isEmpty()) "" else joinNames(targets)
    return when (event.kind) {
        SystemEvent.GROUP_CREATED -> event.value?.let { "$by created \"$it\"" } ?: "$by created the group"

        SystemEvent.MEMBER_ADDED -> "$by added $who"

        SystemEvent.MEMBER_REMOVED -> "$by removed $who"

        // `member_left` names no target: the ACTOR is the leaver. A null actor would mean the
        // server acted, which it never does for a leave, so that is the placeholder rather
        // than a guess about who left.
        SystemEvent.MEMBER_LEFT -> actor?.let { "$it left" } ?: EVENT_PLACEHOLDER

        SystemEvent.MEMBER_PROMOTED, SystemEvent.MEMBER_DEMOTED -> roleChangeText(event.kind, actor, who)

        // `member_joined` names the ACTOR alone for `member_left`'s reason at the opposite
        // door: nobody added them, so there is no target, and a null actor would describe an
        // operation that does not exist.
        SystemEvent.MEMBER_JOINED -> actor?.let { "$it joined via invite link" } ?: EVENT_PLACEHOLDER

        // Everything that changes the room rather than its membership. Split out so this
        // `when` stays a readable table of WHO-did-WHAT-to-WHOM: five metadata kinds, three
        // of which have to reason about a `v` they may not be able to parse, is a different
        // job from naming a person, and detekt's complexity ceiling is where that showed.
        else -> metadataEventText(event, by)
    }
}

/** The metadata kinds: title, avatar, timer, description, permissions. */
private fun metadataEventText(event: SystemEvent, by: String): String = when (event.kind) {
    SystemEvent.TITLE_CHANGED -> event.value?.let { "$by changed the name to \"$it\"" } ?: "$by changed the group name"

    SystemEvent.AVATAR_CHANGED -> "$by changed the group photo"

    // Carries no `v` for `avatar_changed`'s reason: the description is fetched with the
    // roster, never replayed out of history.
    SystemEvent.DESCRIPTION_CHANGED -> "$by changed the group description"

    // `v` is machine-readable seconds. '' is off; an unparseable value degrades to the
    // on-wording with no duration.
    SystemEvent.TIMER_CHANGED -> when {
        event.value.isNullOrEmpty() -> "$by turned off disappearing messages"

        else -> event.value.toLongOrNull()?.let { "$by set messages to disappear after ${durationWords(it)}" }
            ?: "$by turned on disappearing messages"
    }

    // `v` is `"<setting>=on|off"`. An unrecognised setting degrades to the neutral sentence
    // rather than the placeholder.
    SystemEvent.PERMISSIONS_CHANGED -> permissionText(by, event.value)

    else -> EVENT_PLACEHOLDER
}

private fun permissionText(by: String, value: String?): String {
    val setting = value?.substringBefore('=')
    val on = value?.substringAfter('=', "") == "on"
    return when (setting) {
        SystemEvent.MEMBERS_CAN_SEND ->
            if (on) "$by allowed all members to send messages" else "$by allowed only admins to send messages"

        SystemEvent.MEMBERS_CAN_EDIT_INFO ->
            if (on) "$by allowed all members to edit group info" else "$by allowed only admins to edit group info"

        else -> "$by changed the group settings"
    }
}

/**
 * A null actor means the SERVER acted — succession, when the last admin leaves. The wording
 * changes with it, and neutrally: "X is now an admin", never "Y promoted X", because there is
 * no Y and inventing one would put words in a departed member's mouth.
 */
private fun roleChangeText(kind: String, actor: String?, who: String): String {
    val promoted = kind == SystemEvent.MEMBER_PROMOTED
    return when {
        actor == null && promoted -> "${capitalise(who)} is now an admin"
        actor == null -> "${capitalise(who)} is no longer an admin"
        promoted -> "$actor made $who an admin"
        else -> "$actor removed $who as an admin"
    }
}

/**
 * The kinds that name nobody: the actor is the whole story, or there is no person at all.
 */
private val TARGETLESS = setOf(
    SystemEvent.GROUP_CREATED,
    SystemEvent.MEMBER_LEFT,
    SystemEvent.TITLE_CHANGED,
    SystemEvent.AVATAR_CHANGED,
    SystemEvent.TIMER_CHANGED,
    SystemEvent.MEMBER_JOINED,
    SystemEvent.DESCRIPTION_CHANGED,
    SystemEvent.PERMISSIONS_CHANGED,
)

/**
 * Seconds to the words the timer sheet offers: exact days and hours only, because the
 * permitted set is enumerable and a fuzzy formatter would promise granularity the product does
 * not offer. A value outside the clean multiples — possible, since the column deliberately
 * carries no CHECK — rounds down to days or hours rather than lying in units the sheet never
 * speaks.
 */
internal fun durationWords(seconds: Long): String = when {
    seconds % 86_400L == 0L && seconds >= 86_400L -> {
        val days = seconds / 86_400L
        if (days == 1L) "24 hours" else "$days days"
    }

    seconds >= 3_600L -> {
        val hours = seconds / 3_600L
        if (hours == 1L) "1 hour" else "$hours hours"
    }

    else -> {
        val minutes = (seconds / 60L).coerceAtLeast(1L)
        if (minutes == 1L) "1 minute" else "$minutes minutes"
    }
}

/** "Asha", "Asha and Priya", "Asha, Priya and Ravi", "Asha, Priya and 3 others". */
private fun joinNames(names: List<String>): String = when {
    names.size == 1 -> names[0]
    names.size <= MAX_NAMED_TARGETS -> names.dropLast(1).joinToString(", ") + " and " + names.last()
    else -> names.take(2).joinToString(", ") + " and ${names.size - 2} others"
}

private fun capitalise(text: String): String = text.replaceFirstChar(Char::uppercaseChar)

/** The chat-list preview. */
fun previewText(preview: String?, name: (String) -> String? = { null }): String? {
    if (preview == null) return null
    /*
     * Defence for a preview that is a RAW system-message body rather than a marker — older
     * rows synced before the marker grammar, and any server path that copied the body
     * verbatim. Rendering `{"k":"member_added",...}` in a chat list is wire data on screen;
     * the same parser the transcript uses turns it into its generic line.
     */
    if (!preview.startsWith(PREVIEW_MARKER)) {
        return if (preview.startsWith("{\"k\":")) systemEventText(preview, name) else isolateLinks(Markdown.plain(preview))
    }
    /*
     * The grammar is the server's, reproduced rather than invented: the marker, then a single
     * space, then the caption where one was sent. `Preview::forKind` composes it and
     * `data/Preview.kt` produces the byte-identical local placeholder, so the chat list does
     * not visibly rewrite itself between compose and ack.
     *
     * `substringBefore(' ')` is therefore the whole parse, and it is correct for every marker
     * that pre-dates captions — `deleted`, `voice` and the nine system kinds — because none of
     * them contains a space or is followed by one.
     */
    val payload = preview.removePrefix(PREVIEW_MARKER)
    val marker = payload.substringBefore(' ')
    val caption = payload.substringAfter(' ', "").ifEmpty { null }
    val label = markerLabel(marker)
    // A caption belongs to a media marker and to no other.
    return if (caption != null && marker in CAPTIONABLE_MARKERS) {
        "$label $CAPTION_SEPARATOR ${isolateLinks(Markdown.plain(caption))}"
    } else {
        label
    }
}

/** The word for one attachment kind, in the reading user's language. */
fun mediaKindLabel(kind: String?): String = when (kind) {
    AttachmentKind.IMAGE -> "Photo"
    AttachmentKind.VIDEO -> "Video"
    AttachmentKind.VOICE -> "Voice message"
    AttachmentKind.DOCUMENT -> "Document"
    else -> "Attachment"
}

fun mediaKindLabel(kind: String?, animated: Boolean, borderless: Boolean): String = when {
    borderless -> "Sticker"
    animated -> "GIF"
    else -> mediaKindLabel(kind)
}

/**
 * The tombstone line — in the bubble, and inside a quotation of a deleted parent.
 *
 * One constant with two readers, for the reason [mediaKindLabel] gives for its own: both are
 * stating the same fact, and a second copy of the sentence is a second place for the two to
 * disagree about what a deletion looks like.
 */
const val MESSAGE_DELETED: String = "This message was deleted"

/**
 * A quotation whose parent this device does not hold.
 *
 * Neutral, and transient rather than a steady state: local history is contiguous from `seq =
 * 1` by construction, so the only window in which the quote join yields no row is between the
 * batch carrying the reply and the batch carrying its parent.
 */
const val QUOTE_UNAVAILABLE: String = "Original message"

/**
 * One line of quoted parent, from the live join `messagePage` makes.
 *
 * The branch order is the whole point. A tombstoned parent is answered before the body is ever
 * consulted, so no path exists through this function that can print content its author
 * destroyed — and the input it reads, `deleted_at`, is re-read from the parent row on every
 * emission rather than snapshotted onto the reply.
 */
fun quoteText(quote: BubbleQuote): String {
    val body = quote.body
    return when {
        quote.deleted -> MESSAGE_DELETED

        quote.type == null -> QUOTE_UNAVAILABLE

        quote.attachmentKind != null -> {
            val label = mediaKindLabel(quote.attachmentKind, quote.attachmentAnimated, quote.attachmentBorderless)
            // The server's own preview grammar, reused rather than reinvented: a quoted photo
            // with a caption reads "Photo · dinner", which is what the chat-list row for the
            // same message already says.
            if (body.isNullOrBlank()) label else "$label $CAPTION_SEPARATOR $body"
        }

        quote.type in BODYLESS_QUOTE_TYPES -> markerLabel(quote.type)

        !body.isNullOrBlank() -> body

        else -> QUOTE_UNAVAILABLE
    }
}

/**
 * The `@handle` runs in a body, as ranges into it.
 *
 * A VISUAL affordance only, which is why a pure regex is honest here: the server resolved who
 * was actually mentioned at send time and the wire carries the ids, so nothing about
 * notification or meaning hangs on this function. It exists so a handle reads as a handle, and
 * its pattern is the server's candidate extractor — username-shaped, bounded by lookarounds so
 * an email tail (`a@b`) and an over-long run are text, not highlights.
 */
private val MENTION_RUN = Regex("(?<![A-Za-z0-9_@])@[A-Za-z][A-Za-z0-9_]{1,28}[A-Za-z0-9](?![A-Za-z0-9_])")

fun mentionRuns(body: String): List<IntRange> = if ('@' !in body) {
    emptyList()
} else {
    MENTION_RUN.findAll(body).map { it.range }.filter { "__" !in body.substring(it) }.toList()
}

/**
 * "19.076000, 72.877700" → "19.0760, 72.8777": four decimals is ~11m, plenty for a chat card,
 * and the full precision still rides the hand-off. A function here for this file's standing
 * testability rule.
 */
fun formatCoordinate(lat: Double, lng: Double): String {
    fun Double.four(): String {
        val scaled = kotlin.math.round(this * 10_000.0) / 10_000.0
        return scaled.toString()
    }
    return "${lat.four()}, ${lng.four()}"
}

/**
 * The one line under a poll's options: how many votes, and the two facts that qualify that
 * number.
 *
 * A function here rather than an expression inside the composable, on this file's established
 * rule — the wording has one statement, and the derivation the screen draws from is the one
 * under test.
 *
 * The order of the qualifiers is deliberate: closed beats multi.
 */
fun pollFooterText(votes: Long, multi: Boolean, closed: Boolean): String {
    val counted = if (votes == 1L) "1 vote" else "$votes votes"
    val qualifier = when {
        closed -> "Closed"
        multi -> "Choose more than one"
        else -> null
    }
    return if (qualifier == null) counted else "$counted · $qualifier"
}

/** The small label beside an evicted attachment's thumbnail. */
const val NOT_AVAILABLE: String = "Not available"

/** What the tap on an evicted attachment says. */
fun evictedNoticeText(kind: String?): String = when (kind) {
    AttachmentKind.IMAGE -> "This photo is no longer available"
    AttachmentKind.VIDEO -> "This video is no longer available"
    AttachmentKind.VOICE -> "This voice message is no longer available"
    else -> "This file is no longer available"
}

/**
 * The four-or-fewer characters on a document's tile — "PDF", "ZIP", "PNG" — derived from `mime`
 * and from nothing else.
 *
 * Derived rather than looked up, because there is no filename to take an extension from: the
 * wire carries none and the store has no column for one. `application/pdf` is the case that
 * matters and reads exactly right; a long vendor type degrades to its last dotted segment,
 * which is still a better tile than a paperclip that says nothing.
 */
fun fileGlyph(mime: String): String {
    val tail = mime.substringAfterLast('/').substringAfterLast('.').substringBefore('+')
    return tail.filter(Char::isLetterOrDigit).take(GLYPH_CHARS).uppercase().ifEmpty { "FILE" }
}

private const val GLYPH_CHARS = 4

/** `1:04`, `12:07`, `1:02:03` — a running time, never a byte count. */
fun formatDuration(millis: Long?): String {
    val total = ((millis ?: 0L).coerceAtLeast(0L) + MILLIS_PER_SECOND / 2) / MILLIS_PER_SECOND
    val seconds = total % SECONDS_PER_MINUTE
    val minutes = total / SECONDS_PER_MINUTE % SECONDS_PER_MINUTE
    val hours = total / SECONDS_PER_MINUTE / SECONDS_PER_MINUTE
    val tail = "${if (minutes < 10 && hours > 0) "0" else ""}$minutes:${if (seconds < 10) "0" else ""}$seconds"
    return if (hours > 0) "$hours:$tail" else tail
}

/**
 * `842 kB`, `2.4 MB` — the size on a document row, and the numbers inside "Video is too large
 * to send: 35.7 MB (max 26.2 MB)".
 *
 * SI units, kB and MB of 1000, as Android's own `Formatter.formatShortFileSize` has been since
 * Android 8 and its Files app reads a file.
 */
fun formatBytes(bytes: Long): String {
    val safe = bytes.coerceAtLeast(0L)
    return when {
        safe < KB -> "$safe B"

        safe < MB -> "${safe / KB} kB"

        else -> {
            val tenths = safe * 10 / MB
            "${tenths / 10}.${tenths % 10} MB"
        }
    }
}

/**
 * What a search result says about a hit this device does not hold yet.
 *
 * The row stays tappable: hiding results the device cannot immediately render would make the
 * server half of a *hybrid* search invisible exactly when it is doing its job — a search over
 * history a partially drained conversation has not reached is precisely what the server half
 * is for. The note says why the tap will take a moment; it does not withhold the result.
 */
const val NOT_ON_THIS_DEVICE: String = "Not on this device yet"

/**
 * The one line a jump adds to the conversation screen while its target is still arriving.
 *
 * It says what is happening rather than blocking on it: the conversation is real, it is at its
 * newest, and the tapped message appears the moment `syncConversation` delivers it. Nothing
 * spins, so if sync never completes the user is looking at a working conversation instead of a
 * spinner — which is the whole argument for drain-to-target over a second history endpoint.
 */
const val STILL_CATCHING_UP: String = "Still catching up — the message you tapped will appear when it arrives"

/**
 * A search result's age, rounded down to the coarsest unit that is still true.
 *
 * Coarse deliberately: a result list is scanned, not read, and "3 d" answers "is this the
 * conversation I remember" while a wall-clock time makes the reader do the arithmetic. Beyond
 * a year it stops counting rather than inventing a calendar — a real date needs a locale and a
 * time zone, which is a formatter this app does not have and this row does not need.
 *
 * [now] is a parameter rather than a call to a clock, so this stays pure and its assertions
 * stay ordinary JVM tests — the rule this whole file is written under.
 */
fun relativeTimeText(createdAt: Long?, now: Long): String {
    val elapsed = now - (createdAt ?: return "")
    return when {
        elapsed < MILLIS_PER_MINUTE -> "now"
        elapsed < MILLIS_PER_HOUR -> "${elapsed / MILLIS_PER_MINUTE} m"
        elapsed < MILLIS_PER_DAY -> "${elapsed / MILLIS_PER_HOUR} h"
        elapsed < MILLIS_PER_YEAR -> "${elapsed / MILLIS_PER_DAY} d"
        else -> "over a year ago"
    }
}

private const val CAPTION_SEPARATOR = "·"

/**
 * The types [quoteText] names by their chat-list marker, [chat.skein.data.Preview]'s bodyless
 * set.
 */
private val BODYLESS_QUOTE_TYPES = setOf("sticker", "location", "contact")
private const val MILLIS_PER_SECOND = 1_000L
private const val SECONDS_PER_MINUTE = 60L
private const val MILLIS_PER_MINUTE = 60_000L
private const val MILLIS_PER_HOUR = 3_600_000L
private const val MILLIS_PER_DAY = 86_400_000L
private const val MILLIS_PER_YEAR = 365L * MILLIS_PER_DAY
private const val KB = 1_000L
private const val MB = 1_000_000L

/**
 * The markers whose preview may be followed by a caption. The four attachment kinds, plus
 * `gif` — `sticker` is deliberately absent, borderless or not: a frameless attachment carries
 * no caption at all, so its marker is never followed by one. No system kind carries prose and
 * `deleted` has nothing left to carry.
 */
private val CAPTIONABLE_MARKERS = setOf(
    AttachmentKind.IMAGE,
    AttachmentKind.VIDEO,
    AttachmentKind.VOICE,
    AttachmentKind.DOCUMENT,
    "gif",
)

private fun markerLabel(marker: String): String = when (marker) {
    "deleted" -> "This message was deleted"

    "contact" -> "👤 Contact"

    "location" -> "📍 Location"

    "sticker" -> "🩵 Sticker"

    "gif" -> "GIF"

    // The four attachment kinds, sharing one table with the notification line so a photo is
    // called the same thing in both places.
    AttachmentKind.IMAGE, AttachmentKind.VIDEO, AttachmentKind.VOICE, AttachmentKind.DOCUMENT -> mediaKindLabel(marker)

    SystemEvent.GROUP_CREATED -> "Group created"

    SystemEvent.MEMBER_ADDED -> "Member added"

    SystemEvent.MEMBER_REMOVED -> "Member removed"

    SystemEvent.MEMBER_LEFT -> "Member left"

    SystemEvent.MEMBER_PROMOTED -> "New admin"

    SystemEvent.MEMBER_DEMOTED -> "Admin removed"

    SystemEvent.TITLE_CHANGED -> "Group name changed"

    SystemEvent.AVATAR_CHANGED -> "Group photo changed"

    SystemEvent.TIMER_CHANGED -> "Disappearing messages changed"

    SystemEvent.MEMBER_JOINED -> "Member joined"

    SystemEvent.DESCRIPTION_CHANGED -> "Group description changed"

    SystemEvent.PERMISSIONS_CHANGED -> "Group settings changed"

    else -> EVENT_PLACEHOLDER
}
