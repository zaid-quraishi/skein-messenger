package chat.skein.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import chat.skein.data.AttachmentState
import kotlinx.datetime.toInstant
import kotlin.math.abs

internal fun fixtureBubble(
    id: String = "local-1",
    body: String? = "hello",
    mine: Boolean = false,
    type: String = "text",
    seq: Long? = 1,
    sendState: SendState = SendState.Sent,
    tick: Tick = Tick.Sent,
    createdAt: Long = FIXTURE_AT,
    senderId: String? = if (mine) "me" else "priya",
    senderName: String? = null,
    attachment: BubbleAttachment? = null,
    sticker: BubbleSticker? = null,
    deleted: Boolean = false,
    reactions: List<ReactionChip> = emptyList(),
    quote: BubbleQuote? = null,
    poll: BubblePoll? = null,
    system: Boolean = false,
    systemText: String? = null,
) = Bubble(
    localId = id,
    serverId = seq?.let { "srv-$id" },
    body = body,
    mine = mine,
    seq = seq,
    type = type,
    sendState = sendState,
    tick = tick,
    createdAt = createdAt,
    edited = false,
    deleted = deleted,
    system = system,
    senderId = if (system) null else senderId,
    senderName = senderName,
    systemText = systemText,
    attachment = attachment,
    sticker = sticker,
    reactions = reactions,
    quote = quote,
    poll = poll,
)

internal fun fixtureRow(bubble: Bubble, run: RunPosition = RunPosition.Single, group: Boolean = false, jumbo: Int? = null) = TranscriptRow(
    key = bubble.localId,
    bubble = bubble,
    run = run,
    showName = group && !bubble.mine && (run == RunPosition.First || run == RunPosition.Single),
    showAvatar = group && !bubble.mine && (run == RunPosition.Last || run == RunPosition.Single),
    avatarGutter = group && !bubble.mine,
    dayBreak = null,
    unreadDivider = null,
    jumbo = jumbo,
)

internal fun fixturePhoto(localPath: String? = null, thumbPath: String? = null) = BubbleAttachment(
    serverId = "att-1",
    kind = "image",
    mime = "image/jpeg",
    size = 1_000,
    width = 400,
    height = 300,
    durationMs = null,
    blurhash = null,
    state = AttachmentState.HELD,
    localPath = localPath,
    thumbPath = thumbPath,
)

/** The pixel at ([x], [y]) of a captured root, in px. */
internal fun ImageBitmap.pixel(x: Int, y: Int): Color = toPixelMap()[x.coerceIn(0, width - 1), y.coerceIn(0, height - 1)]

/**
 * Equal within one step of 8-bit rounding per channel, which is what a composited alpha costs.
 */
internal fun Color.near(other: Color, tolerance: Float = 3f / 255f): Boolean =
    abs(red - other.red) <= tolerance && abs(green - other.green) <= tolerance && abs(blue - other.blue) <= tolerance

/**
 * A bubble screen wrapped in the app's own theme, so the tokens a test reads are the ones
 * drawn.
 */
@Composable
internal fun Themed(dark: Boolean = false, content: @Composable () -> Unit) = SkeinTheme(darkTheme = dark, content = content)

/** A fixed instant; tests that print a time build theirs with [atLocal]. */
internal const val FIXTURE_AT = 1_790_192_220_000L

internal fun atLocal(hour: Int, minute: Int): Long = kotlinx.datetime.LocalDateTime(
    2026,
    9,
    23,
    hour,
    minute,
).toInstant(kotlinx.datetime.TimeZone.currentSystemDefault()).toEpochMilliseconds()
