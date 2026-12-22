package chat.skein.export

import chat.skein.data.AttachmentState
import chat.skein.data.attachmentState
import chat.skein.db.ExportPage
import chat.skein.ui.MESSAGE_DELETED
import chat.skein.ui.SOMEONE
import chat.skein.ui.mediaKindLabel
import chat.skein.ui.systemEventText
import kotlinx.datetime.TimeZone
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

/*
 * The transcript, as text.
 *
 * Everything here is a pure function of a row, with no clock, no file system, no coroutine and
 * no Compose — `EventText.kt`'s own rule, for its own reason: "a renderer that can only be
 * verified by looking at a screen is a renderer nobody verifies".
 */

/**
 * A message the export could not attribute. The same word `systemEventText` degrades to, from
 * the same constant, because an id in a transcript is worse than an honest placeholder.
 */
private const val UNKNOWN_SENDER = SOMEONE

/**
 * Appended to a message whose `edited_at` is set — the current content, marked as edited,
 * which is all the store holds: an edit replaces the body rather than versioning it.
 */
private const val EDITED_MARK = "(edited)"

private const val MEDIA_OPEN = "<media: "
private const val MEDIA_CLOSE = ">"

/**
 * What a marker says for an attachment whose bytes are not in the file — never downloaded,
 * reclaimed under the storage budget, gone since the query, or an export taken without media.
 * One form for all four, which is what makes a without-media export's transcript identical to
 * a with-media one for the attachments it could not include.
 */
private const val NOT_INCLUDED = ", not included"

/**
 * Four digits, so an archive lists in conversation order in any file manager, and so that
 * every entry name begins with a digit — which is on its own why none can be `..`, an absolute
 * path, or a dotfile.
 */
private const val ENTRY_INDEX_DIGITS = 4

/**
 * Enough to recognise a file by, short enough that a pathological name cannot dominate.
 */
private const val MAX_ENTRY_LABEL = 40

/** The file's own preamble. */
fun exportHeader(title: String?, exportedAt: Long, held: Long, firstAt: Long?, lastAt: Long?, zone: TimeZone): String {
    val range = if (held == 0L || firstAt == null || lastAt == null) {
        "no messages held on this device"
    } else {
        "$held ${if (held == 1L) "message" else "messages"} held on this device, " +
            "from ${exportStamp(firstAt, zone)} to ${exportStamp(lastAt, zone)}"
    }
    return buildString {
        appendLine("Skein chat export")
        appendLine("Conversation: ${title?.ifBlank { null } ?: "Untitled"}")
        appendLine("Exported: ${exportStamp(exportedAt, zone)}")
        appendLine("Contains: $range")
        appendLine(
            "This is a copy of what this device has synchronised for this conversation. It is not a backup and cannot be read back in.",
        )
        appendLine()
    }
}

/**
 * One message as one leading line (its content may add more of its own).
 *
 * @param name resolves a user id to a display name from the local `user` table, at export
 *  time. That is what keeps history honest and it is `User.sq`'s own rule: a pre-rendered name
 *  *"would freeze 'Ravi added Asha' into history so that Ravi renaming himself makes his own
 *  group's history lie about him."* The map it reads is deliberately unfiltered, because a
 *  bubble's author may be a departed member who is in no roster by definition.
 * @param mediaEntry the archive entry this message's attachment was written under, or null when
 *  it was not included. Decided by [ChatExporter], because "is the file still there" is not a
 *  question a pure function can answer.
 */
fun exportLine(row: ExportPage, name: (String) -> String?, mediaEntry: String?, zone: TimeZone): String {
    // The server clock where the message has been acknowledged, the device clock where it has
    // not — the same instant `exportRange` reports, so the header's range and the lines agree.
    val stamp = exportStamp(row.created_at ?: row.local_created_at, zone)
    val sender = row.sender_id
        // A conversation event is authored by the server and has no sender, so it carries no
        // name prefix — and it is rendered through `systemEventText`, which is pure and
        // Compose-free precisely so a non-UI caller can reach it, and whose unknown-kind
        // fallback is what keeps `{"k":"member_added",…}` out of a file a human will read.
        ?: return "[$stamp] ${systemEventText(row.body, name)}"
    return "[$stamp] ${name(sender)?.ifBlank { null } ?: UNKNOWN_SENDER}: ${messageContent(row, mediaEntry)}"
}

/**
 * The content half of a line, with the branch order carrying the meaning.
 *
 * A tombstone is answered before the body is consulted, so no path through this function can
 * print content its author destroyed — and there is nothing else it could print in any case:
 * `applyDelete` and `markDeletedLocally` both set `body = NULL`, so the row holds no former
 * content to leak.
 */
private fun messageContent(row: ExportPage, mediaEntry: String?): String {
    if (row.deleted_at != null) return MESSAGE_DELETED
    val marker = row.att_kind?.let { kind -> MEDIA_OPEN + (mediaEntry ?: (mediaKindLabel(kind) + NOT_INCLUDED)) + MEDIA_CLOSE }
    val body = row.body?.ifBlank { null }
    val text = listOfNotNull(marker, body).joinToString(" ")
    return if (row.edited_at == null) text else listOf(text, EDITED_MARK).filter { it.isNotEmpty() }.joinToString(" ")
}

/** An attachment's name inside the archive. */
fun archiveEntryName(index: Int, filename: String?, mime: String, kind: String?): String {
    // Basename FIRST and the sender's extension second, in that order:
    // `substringBeforeLast('.')` over a raw `../../secret` would cut at the dot inside `../`,
    // and the surviving `..` is the exact thing this is here to remove.
    val label = filename?.let { slug(basename(it).substringBeforeLast('.')) }
        ?: mediaKindLabel(kind).lowercase().replace(' ', '-')
    return "${index.toString().padStart(ENTRY_INDEX_DIGITS, '0')}-$label.${extensionFor(mime)}"
}

/**
 * The exported file's own name — `skein-asha-ravi-120820261433`, without an extension.
 *
 * It goes through the same sanitiser an archive entry does, and for a sharper reason: a
 * conversation title is a value another user chose, and this one is about to become a filename
 * in whatever application the user shares to. Lowercased with hyphens because that is what a
 * downloads folder should look like, and stamped because a second export of the same
 * conversation should be distinguishable there — nothing here depends on uniqueness.
 */
fun exportFileName(title: String?, at: Long, zone: TimeZone): String =
    "skein-${slug(basename(title.orEmpty()))?.lowercase()?.replace('_', '-')?.trim('-')?.ifBlank { null } ?: "chat"}" +
        "-${exportStamp(at, zone).filter(Char::isDigit)}"

/**
 * Everything after the last separator of either kind — a traversal reduced to its final
 * segment, before anything else looks at it.
 */
private fun basename(raw: String): String = raw.substringAfterLast('/').substringAfterLast('\\')

/**
 * Every character outside `[A-Za-z0-9-_]` becomes `_`, which is what removes what is left of a
 * separator, a dot segment or a control character. Null when nothing legible survives.
 */
private fun slug(raw: String): String? = raw
    .map { if (it.isLetterOrDigit() || it == '-' || it == '_') it else '_' }
    .joinToString("")
    .trim('_')
    .take(MAX_ENTRY_LABEL)
    .ifBlank { null }

/**
 * The extension an included file takes, derived from what the system determined the file to be
 * and from nothing a sender chose.
 *
 * The general rule is the subtype's last meaningful segment, which reads correctly for the
 * types that actually occur — `application/pdf` → `pdf`, `audio/ogg` → `ogg`, `video/mp4` →
 * `mp4`, `image/svg+xml` → `svg`. `jpeg` is the one alias, because every operating system,
 * camera and human on earth writes `.jpg`.
 */
private fun extensionFor(mime: String): String {
    val tail = mime.substringAfterLast('/').substringBefore(';').substringBefore('+').substringAfterLast('.')
    val clean = tail.filter(Char::isLetterOrDigit).lowercase().take(MAX_EXTENSION)
    return when {
        clean.isEmpty() -> "bin"
        clean == "jpeg" -> "jpg"
        else -> clean
    }
}

private const val MAX_EXTENSION = 8

/**
 * `12/08/2026, 14:33` — the instant in the reader's own zone, which is the one they will
 * compare against their memory of the conversation. [zone] is a parameter rather than a call
 * to a clock so this stays pure, which is the rule the whole file is written under.
 */
fun exportStamp(millis: Long, zone: TimeZone): String {
    val at = Instant.fromEpochMilliseconds(millis).toLocalDateTime(zone)
    return "${pad(at.day)}/${pad(at.month.number)}/${at.year}, ${pad(at.hour)}:${pad(at.minute)}"
}

private fun pad(value: Int): String = value.toString().padStart(2, '0')

/**
 * Whether this row's attachment is one the export may include: the bytes are on this device.
 *
 * `attachmentState` is the derivation `Attachment.sq` refuses to store — held beats evicted,
 * always — and the export reads it rather than re-deciding: `EVICTED` and `FETCHABLE` become
 * markers, and `download()` is called for nothing.
 */
internal fun ExportPage.holdsMedia(): Boolean =
    att_local_path != null && attachmentState(att_local_path, att_evicted ?: 0L) == AttachmentState.HELD
