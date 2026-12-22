package chat.skein.platform

import chat.skein.data.MessageType
import chat.skein.db.NewestUnread
import chat.skein.format.Markdown
import chat.skein.ui.isolateLinks
import chat.skein.ui.mediaKindLabel

/** What a notification for one conversation says, decided in common code. */
data class NotificationContent(
    val conversationId: String,
    /**
     * The conversation's name, resolved per [notificationTitleFor]. Never null: a notification
     * with no title is a notification the user cannot place.
     */
    val title: String,
    /**
     * Drives `MessagingStyle.setGroupConversation`. `type != "dm"`, so a stub typed `dm` for
     * the duration of one round trip reads as a DM and is corrected by the delta.
     */
    val isGroup: Boolean,
    val lines: List<NotificationLine>,
    /**
     * `last_seq - last_read_seq`, the same arithmetic the badge uses — never a row count,
     * which is why a system message still counts even though it contributes no line.
     */
    val unreadCount: Long,
) {
    /**
     * `MessagingStyle.setConversationTitle`: the group's name, and null for a DM, so Android
     * titles a one-to-one style with the person and the name shows once rather than as "Name:
     * Name".
     */
    val conversationTitle: String? get() = if (isGroup) title else null
}

/**
 * One message inside the notification.
 *
 * [senderName] is what `MessagingStyle` renders above the text for a group; Android does that
 * itself from the `Person` on each message, so there is no per-line prefixing to do. A sender
 * whose profile has not synced degrades to a neutral word for that line only — the others in
 * the same notification are still named — and because the notification is posted under a
 * stable id, the next post after the profile lands replaces it in place.
 */
data class NotificationLine(val senderId: String, val senderName: String, val body: String, val timestamp: Long)

/** A person this device holds no profile for. Neutral, not "unknown" and not an id. */
const val UNKNOWN_SENDER: String = "Someone"

/**
 * A conversation this device cannot name yet. Neutral, and specifically not derived from
 * anything in the push payload, which carries nothing to derive it from.
 */
const val UNNAMED_CONVERSATION: String = "New messages"

/**
 * The conversation's displayed name.
 *
 * This replaces `conversation.title ?: "Message"`. A group always has a title — it is a
 * database constraint since 2.1 — so that fallback could only ever fire for a DM, where
 * "Message" was simply the wrong word for a person. A DM carries no title by construction
 * (`conversations_dm_has_no_title`) and its name is the peer's display name, resolved from the
 * local `user` table.
 */
fun notificationTitleFor(type: String, title: String?, peerName: String?): String =
    (if (type == "dm") peerName else title) ?: UNNAMED_CONVERSATION

/** What one batched clear does to the group summary. */
enum class SummaryAfterClear { NoOp, CancelSummary, Repost }

/**
 * The summary after cancelling [cleared] from [active] (notification ids of the group's
 * children now in the shade). No child left: cancel the summary, which also removes a stray
 * one. Nothing that was cleared was showing: do nothing — every read chat on a delta page
 * reaches the clear, and a summary update per chat can trip the platform's enqueue shedding.
 * Otherwise one re-post.
 */
fun summaryAfterClear(active: Set<Int>, cleared: Set<Int>): SummaryAfterClear = when {
    (active - cleared).isEmpty() -> SummaryAfterClear.CancelSummary
    active.none { it in cleared } -> SummaryAfterClear.NoOp
    else -> SummaryAfterClear.Repost
}

/**
 * A conversation's unread number: `last_seq` minus myRead — the same watermark `newestUnread`
 * reads for the lines, so the number and the lines cannot disagree.
 */
fun unreadCount(lastSeq: Long, myRead: Long): Long = (lastSeq - myRead).coerceAtLeast(0)

/**
 * @param unread the rows `newestUnread` returned, newest first.
 * @param name resolves a sender id to a display name from the local `user` table.
 * @return null when there is nothing to post — which is a real and frequent case (every
 *  read watermark advance), and must be a no-post rather than an empty notification.
 */
fun buildNotification(
    conversationId: String,
    type: String,
    title: String?,
    peerName: String?,
    unread: List<NewestUnread>,
    unreadCount: Long,
    now: Long,
    name: (String) -> String?,
): NotificationContent? {
    val lines = unread.asReversed().mapNotNull { row ->
        val senderId = row.sender_id ?: return@mapNotNull null
        NotificationLine(
            senderId = senderId,
            senderName = name(senderId) ?: UNKNOWN_SENDER,
            body = notificationBody(row.type, row.att_kind, row.att_animated == 1L, row.att_borderless == 1L, row.body),
            timestamp = row.created_at ?: now,
        )
    }
    if (lines.isEmpty()) return null
    return NotificationContent(
        conversationId = conversationId,
        title = notificationTitleFor(type, title, peerName),
        isGroup = type != "dm",
        lines = lines,
        unreadCount = unreadCount,
    )
}

/**
 * One notification line's text.
 *
 * A media message's `body` is NULL or a caption, so the line would otherwise be empty — a
 * notification that says a message arrived and then shows nothing. The kind label — "Photo",
 * "Video", "Voice message", "Document" — is derived here, on the device, in the user's
 * language, from `type` plus the attachment's `kind` in the local store, and shares
 * [mediaKindLabel] with the chat-list preview so the same photo is called the same thing in
 * both places.
 */
private fun notificationBody(type: String, kind: String?, animated: Boolean, borderless: Boolean, body: String?): String {
    // The bodyless structured types label themselves: their body is NULL by rule, and a
    // notification that says a message arrived and then shows nothing is this function's named
    // failure. The words are the chat-list marker table's, so the same message is called the
    // same thing in both places.
    when (type) {
        MessageType.STICKER -> return "🩵 Sticker"
        MessageType.CONTACT -> return "👤 Contact"
        MessageType.LOCATION -> return "📍 Location"
    }
    // A notification line carries no styling, so it carries no markers either. `plain` keeps
    // an unmatched marker, so nothing the user typed is lost on the way to the shade — the
    // same rule the chat-list preview follows, through the same function. Each link is
    // isolated as the bubble's is: an override before it reversed it in the shade.
    if (type != MessageType.MEDIA && type != MessageType.VOICE) return isolateLinks(Markdown.plain(body.orEmpty()))
    val label = mediaKindLabel(kind ?: type.takeIf { it == MessageType.VOICE }, animated, borderless)
    val caption = body?.takeIf { it.isNotBlank() && type == MessageType.MEDIA }?.let { isolateLinks(Markdown.plain(it)) }
    return if (caption == null) label else "$label · $caption"
}
