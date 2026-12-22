package chat.skein.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.skein.data.AttachmentKind
import chat.skein.data.AttachmentState
import chat.skein.media.BlurHash
import chat.skein.platform.AudioPlayback
import chat.skein.platform.PixelGrid
import chat.skein.resources.*
import chat.skein.resources.Res
import coil3.compose.AsyncImage
import kotlinx.coroutines.Job
import okio.Path.Companion.toPath
import org.jetbrains.compose.resources.stringResource
import kotlin.coroutines.coroutineContext

/**
 * One attachment inside its message's bubble.
 *
 * Four layouts, one entry point, and everything laid out from the sync batch alone: the aspect
 * box from `width`/`height`, the fill from `blurhash`, the running time from `duration_ms`, the
 * document row from `mime` and `size`. Not one byte of an original or a thumbnail is needed to
 * reach a finished layout, which is why a conversation scrolled offline paints correctly and
 * does not reflow when the pictures arrive.
 */
@Composable
internal fun MediaContent(
    attachment: BubbleAttachment,
    media: BubbleMedia,
    onLongPress: (() -> Unit)?,
    shape: Shape = RoundedCornerShape(8.dp),
    overlay: MediaOverlaySlot = {},
    cell: Dp? = null,
) {
    val onOpen = media.onOpen
    var notice by remember(attachment.serverId) { mutableStateOf(false) }
    val evicted = attachment.state == AttachmentState.EVICTED
    val tap: () -> Unit = { if (evicted) notice = true else onOpen() }

    when (attachment.kind) {
        AttachmentKind.IMAGE, AttachmentKind.VIDEO ->
            VisualAttachment(
                attachment,
                evicted,
                tap,
                onLongPress,
                media.onNeedThumbnail,
                media.onEnsureAnimated,
                media.onLocalFileMissing,
                media.decode,
                shape,
                overlay,
                cell,
            )

        // The voice row's only clickable is its Play button, so the bubble's own long press
        // still reaches the rest of it and needs no second handler here.
        AttachmentKind.VOICE -> VoiceAttachment(attachment, media.playback, tap)

        else -> DocumentAttachment(attachment, tap, onLongPress, media.onShare)
    }

    if (evicted) Text(NOT_AVAILABLE, style = MaterialTheme.typography.labelSmall)
    if (notice) Text(evictedNoticeText(attachment.kind), style = MaterialTheme.typography.labelSmall)

    // Derived, so a chunk for another bubble, or another chat, does not reach this one.
    val transfer by remember(media.transfer) { derivedStateOf(media.transfer) }
    transfer?.let {
        LinearProgressIndicator({ it }, Modifier.fillMaxWidth().padding(top = 4.dp))
    }
}

/**
 * Image and video: the thumbnail at the bubble's width in the row's own aspect box, the
 * BlurHash painted first, plus a play badge and a duration chip for a video.
 *
 * The three layers are drawn in the order they become available — hash, then thumbnail — so
 * the box never changes size and never flashes an empty rectangle. A missing or unparseable
 * hash paints nothing and the surface behind shows through, which is the same forward
 * compatibility rule the preview markers follow.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun VisualAttachment(
    attachment: BubbleAttachment,
    evicted: Boolean,
    onTap: () -> Unit,
    onLongPress: (() -> Unit)?,
    onNeedThumbnail: () -> Unit,
    onEnsureAnimated: () -> Job,
    onLocalFileMissing: () -> Unit,
    decode: suspend (String, Int) -> ImageBitmap?,
    shape: Shape,
    overlay: MediaOverlaySlot,
    cell: Dp? = null,
) {
    // A thumbnail is ≤64 KB and is never evicted server-side, so this is safe on an evicted row
    // and is precisely what makes "the thumbnail still renders" true.
    LaunchedEffect(attachment.thumbPath, attachment.serverId) {
        if (attachment.thumbPath == null && attachment.serverId != null) onNeedThumbnail()
    }
    val blur = remember(attachment.blurhash) {
        attachment.blurhash?.let { BlurHash.decode(it, BLURHASH_EDGE, BLURHASH_EDGE) }?.toImageBitmap()
    }
    val thumbnail = rememberDecodedImage(attachment.thumbPath ?: attachment.localPath, THUMBNAIL_MAX_EDGE, decode)
    val borderless = attachment.borderless
    // An album cell is a square of its own size, cropped.
    val sizeModifier = when {
        cell != null -> Modifier.size(cell)
        borderless -> Modifier.widthIn(max = BORDERLESS_MAX_DP)
        else -> Modifier.width(MEDIA_WIDTH)
    }
    val fit = if (borderless) ContentScale.Fit else ContentScale.Crop
    // Its own name for TalkBack: an album cell has no meta of its own to be named by.
    val said = stringResource(if (attachment.kind == AttachmentKind.VIDEO) Res.string.attach_video else Res.string.attach_photo)

    if (attachment.animated && !evicted) {
        AnimatedAttachment(
            attachment = attachment,
            borderless = borderless,
            onTap = onTap,
            onLongPress = onLongPress,
            onEnsureAnimated = onEnsureAnimated,
            onLocalFileMissing = onLocalFileMissing,
            thumbnail = thumbnail,
            blur = blur,
            shape = shape,
            overlay = overlay,
        )
        return
    }

    Box(
        sizeModifier
            .then(if (cell != null) Modifier else Modifier.aspectRatio(attachment.aspectRatio ?: DEFAULT_ASPECT))
            .testTag(BubbleTags.MEDIA)
            .let { if (borderless) it else it.clip(shape).background(MaterialTheme.colorScheme.surface) }
            .combinedClickable(onClick = onTap, onLongClick = onLongPress)
            .semantics { contentDescription = said },
        contentAlignment = Alignment.Center,
    ) {
        // A frameless attachment paints no BlurHash box — there is no fill to place it inside
        // of.
        if (!borderless) blur?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
        thumbnail?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = fit) }
        if (attachment.kind == AttachmentKind.VIDEO && !evicted) {
            // A centred play badge and a duration chip, and no player: video goes to the OS
            // through ACTION_VIEW, which already has picture-in-picture, background audio,
            // subtitles and gesture seek.
            Text("▶", style = MaterialTheme.typography.headlineMedium)
            // Bottom-start: the bottom-end corner carries the time pill.
            Text(
                formatDuration(attachment.durationMs),
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.align(Alignment.BottomStart).padding(6.dp),
            )
        }
        overlay()
    }
}

internal typealias MediaOverlaySlot = @Composable BoxScope.() -> Unit

private const val ANIMATED_AUTO_FETCH_BYTES = 3L * 1024 * 1024

/** What an animated bubble draws, as a pure function of four facts. */
internal enum class AnimatedBubbleVisual { PLAYING, STILL, STILL_PLAY_MARK, STILL_BADGE }

internal fun animatedBubbleVisual(hasLocal: Boolean, reduceMotion: Boolean, sizeBytes: Long, requested: Boolean): AnimatedBubbleVisual =
    when {
        hasLocal && (!reduceMotion || requested) -> AnimatedBubbleVisual.PLAYING
        reduceMotion -> AnimatedBubbleVisual.STILL_PLAY_MARK
        !hasLocal && sizeBytes > ANIMATED_AUTO_FETCH_BYTES && !requested -> AnimatedBubbleVisual.STILL_BADGE
        else -> AnimatedBubbleVisual.STILL
    }

/**
 * Whether the original should be fetched at all: automatically under 3 MB with motion allowed,
 * or on an explicit tap otherwise. The same fact [animatedBubbleVisual] reads to decide
 * [AnimatedBubbleVisual.PLAYING] once bytes exist.
 */
internal fun animatedOriginalWanted(reduceMotion: Boolean, sizeBytes: Long, requested: Boolean): Boolean =
    requested || (!reduceMotion && sizeBytes <= ANIMATED_AUTO_FETCH_BYTES)

/**
 * An animated image or GIF bubble: plays through Coil once the original is on the device,
 * fetches it automatically under 3 MB with motion allowed, badges a heavier one instead, and —
 * under reduce motion — never fetches on its own and shows a play mark until tapped.
 * [animatedBubbleVisual]/[animatedOriginalWanted] carry the whole decision so it can be
 * asserted without a Compose UI test rule.
 *
 * Tapping a still frame plays it, in this bubble, rather than opening the full-screen viewer —
 * the viewer honours the same reduce-motion rule on its own original, so a second tap once
 * playing reaches it through the ordinary [onTap] instead.
 */
@Composable
private fun AnimatedAttachment(
    attachment: BubbleAttachment,
    borderless: Boolean,
    onTap: () -> Unit,
    onLongPress: (() -> Unit)?,
    onEnsureAnimated: () -> Job,
    onLocalFileMissing: () -> Unit,
    thumbnail: ImageBitmap?,
    blur: ImageBitmap?,
    shape: Shape,
    overlay: MediaOverlaySlot,
) {
    val reduceMotion = rememberReduceMotion()
    var requested by remember(attachment.serverId) { mutableStateOf(false) }
    var loadFailed by remember(attachment.localPath) { mutableStateOf(false) }
    val hasLocal = attachment.localPath != null && !loadFailed
    val visual = animatedBubbleVisual(hasLocal, reduceMotion, attachment.size, requested)

    if (!hasLocal && animatedOriginalWanted(reduceMotion, attachment.size, requested)) {
        DisposableEffect(attachment.serverId) {
            val job = onEnsureAnimated()
            onDispose { job.cancel() }
        }
    }

    val fit = if (borderless) ContentScale.Fit else ContentScale.Crop
    val sizeModifier = if (borderless) Modifier.widthIn(max = BORDERLESS_MAX_DP) else Modifier.width(MEDIA_WIDTH)
    val said = mediaKindLabel(attachment.kind, animated = true, borderless = borderless)
    val onClick = if (visual == AnimatedBubbleVisual.PLAYING) {
        onTap
    } else {
        { requested = true }
    }

    Box(
        sizeModifier
            .aspectRatio(attachment.aspectRatio ?: DEFAULT_ASPECT)
            .testTag(BubbleTags.MEDIA)
            .let { if (borderless) it else it.clip(shape).background(MaterialTheme.colorScheme.surface) }
            .combinedClickable(onClick = onClick, onLongClick = onLongPress)
            // Named like the still branch: a captioned GIF's media was unnamed.
            .semantics { contentDescription = said },
        contentAlignment = Alignment.Center,
    ) {
        if (visual == AnimatedBubbleVisual.PLAYING) {
            AsyncImage(
                model = requireNotNull(attachment.localPath).toPath(),
                contentDescription = null,
                contentScale = fit,
                modifier = Modifier.fillMaxSize(),
                onError = {
                    loadFailed = true
                    onLocalFileMissing()
                },
            )
        } else {
            if (!borderless) blur?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
            thumbnail?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = fit) }
            if (visual == AnimatedBubbleVisual.STILL_PLAY_MARK) {
                Text("▶", style = MaterialTheme.typography.headlineMedium)
            } else if (visual == AnimatedBubbleVisual.STILL_BADGE) {
                Text(
                    "GIF · ${formatBytes(attachment.size)}",
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.align(Alignment.BottomStart).padding(6.dp),
                )
            }
        }
        overlay()
    }
}

/**
 * Whether this composition's reader has asked the OS to remove animation: the animator
 * duration scale is 0, which Compose exposes as [MotionDurationScale] in the coroutine context
 * of the recomposer driving this composition. One shared reader, so an animated attachment, a
 * sticker and the full-screen viewer cannot answer the question differently for the same
 * device.
 */
@Composable
internal fun rememberReduceMotion(): Boolean {
    var reduced by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        reduced = coroutineContext[MotionDurationScale]?.scaleFactor == 0f
    }
    return reduced
}

/**
 * A voice note: play/pause, a duration readout, and a flat progress track — no waveform.
 *
 * The track reads the device-wide player rather than owning a timer, and shows this bubble's
 * own position only when the player is on this bubble's file. One player, so the row that is
 * not playing shows a full-width track at zero and its own recorded duration, which is what
 * the sync batch already carries.
 */
@Composable
private fun VoiceAttachment(attachment: BubbleAttachment, player: () -> AudioPlayback?, onTap: () -> Unit) {
    val path = attachment.localPath
    // Only the note being played reads the player's tick.
    val playback = remember(path, player) { derivedStateOf { player()?.takeIf { path != null && it.path == path } } }.value
    val mine = playback != null
    val duration = if (mine && playback.durationMs > 0) playback.durationMs else attachment.durationMs ?: 0L
    val position = if (mine) playback.positionMs else 0L
    // The bubble's content colour, not the button's primary: on my bubble the primary is the
    // fill itself.
    val ink = LocalContentColor.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        TextButton(onTap, colors = ButtonDefaults.textButtonColors(contentColor = ink)) {
            Text(
                if (mine &&
                    playback.playing
                ) {
                    stringResource(Res.string.action_pause)
                } else {
                    stringResource(Res.string.action_play)
                },
            )
        }
        Column(Modifier.width(VOICE_WIDTH)) {
            LinearProgressIndicator(
                { if (duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f },
                Modifier.fillMaxWidth(),
                color = ink,
                trackColor = ink.copy(alpha = VOICE_TRACK_ALPHA),
            )
            Text(
                formatDuration(if (mine) position else duration),
                style = MaterialTheme.typography.labelSmall,
            )
        }
    }
}

/**
 * A document: a file-type glyph derived from `mime`, the name it was sent under when it has
 * one, and the `mime · size` line beneath.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DocumentAttachment(
    attachment: BubbleAttachment,
    onTap: () -> Unit,
    onLongPress: (() -> Unit)? = null,
    onShare: () -> Unit = {},
) {
    Row(
        Modifier.combinedClickable(onClick = onTap, onLongClick = onLongPress),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(AVATAR_SIZE).background(MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(6.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Text(fileGlyph(attachment.mime), style = MaterialTheme.typography.labelSmall)
        }
        Spacer(Modifier.width(8.dp))
        Column {
            Text(
                documentLabel(attachment),
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                "${attachment.mime} · ${formatBytes(attachment.size)}",
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (attachment.localPath != null) {
            Spacer(Modifier.width(4.dp))
            TextButton(onShare) { Text(stringResource(Res.string.action_share), style = MaterialTheme.typography.labelSmall) }
        }
    }
}

/**
 * What a document chip is titled: its name when it has one, the kind label when it does not.
 *
 * Lifted out of the composable so the fallback is assertable — `DocumentChipTest` reads this
 * function, because this project has no Compose UI test rig and "the chip shows the filename"
 * would otherwise be a claim about a `Text` nothing can see. `isNullOrBlank` rather than a
 * null check: the server stores an unrepresentable name as absent, but a blank arriving from
 * an older row or a future serialiser must render the kind rather than an empty line.
 */
internal fun documentLabel(attachment: BubbleAttachment): String =
    attachment.filename?.takeUnless { it.isBlank() } ?: mediaKindLabel(attachment.kind)

/**
 * A decoded local file, cached across recompositions and across scroll.
 *
 * `produceState` seeded from [DecodedImages] so a row scrolled back into view paints from the
 * cache in its first composition rather than flashing its BlurHash again, and the suspending
 * producer runs only on a miss.
 */
@Composable
internal fun rememberDecodedImage(path: String?, maxEdge: Int, decode: suspend (String, Int) -> ImageBitmap?): ImageBitmap? {
    val key = path?.let { DecodedImages.key(it, maxEdge) }
    val state = produceState(key?.let { DecodedImages[it] }, key) {
        val target = path ?: return@produceState
        val cacheKey = key ?: return@produceState
        value = DecodedImages[cacheKey] ?: decode(target, maxEdge)?.also { DecodedImages[cacheKey] = it }
    }
    return state.value
}

private object DecodedImages {
    private const val MAX = 48
    private val entries = mutableMapOf<String, ImageBitmap>()

    fun key(path: String, maxEdge: Int): String = "$path@$maxEdge"

    operator fun get(key: String): ImageBitmap? = entries[key]

    operator fun set(key: String, image: ImageBitmap) {
        if (entries.size >= MAX) entries.clear()
        entries[key] = image
    }
}

/**
 * A [PixelGrid] as a paintable bitmap — the last step of the BlurHash placeholder, in pure
 * common code.
 *
 * One `drawRect` per decoded cell, done once inside a `remember` and then upscaled by the
 * renderer with bilinear filtering, which is what turns a 24×24 mosaic into a blur. The
 * alternative, a `Canvas` composable redrawing 576 rects every frame, would be both slower and
 * blockier. This is also why [BLURHASH_EDGE] is small: a 4×3 hash carries nowhere near enough
 * information to justify decoding it at the bubble's pixel size, and the cost here is
 * quadratic in the edge.
 */
internal fun PixelGrid.toImageBitmap(): ImageBitmap {
    val bitmap = ImageBitmap(width, height)
    val canvas = Canvas(bitmap)
    val paint = Paint()
    for (y in 0 until height) {
        for (x in 0 until width) {
            paint.color = Color(argb[y * width + x])
            canvas.drawRect(x.toFloat(), y.toFloat(), x + 1f, y + 1f, paint)
        }
    }
    return bitmap
}

internal val MEDIA_WIDTH = 240.dp

internal val BORDERLESS_MAX_DP = 160.dp
private val VOICE_WIDTH = 160.dp
internal const val DEFAULT_ASPECT = 1f
internal const val BLURHASH_EDGE = 24
internal const val THUMBNAIL_MAX_EDGE = 512

/**
 * A conversation event: centred, no bubble, no avatar, no sender attribution.
 *
 * The line was built by [systemEventText] from the stored `{k,a,t,r,v}` descriptor with names
 * resolved from the local `user` table at render time, so a later display-name change is
 * reflected without rewriting a single stored body.
 */
@Composable
internal fun SystemRow(text: String?) {
    Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), contentAlignment = Alignment.Center) {
        Box(Modifier.fillMaxWidth(SYSTEM_LINE_WIDTH), contentAlignment = Alignment.Center) {
            val colors = LocalBubbleColors.current
            Text(
                text ?: EVENT_PLACEHOLDER,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 12.sp, lineHeight = 16.sp),
                color = colors.onChip,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .testTag(BubbleTags.SYSTEM_PILL)
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.chipFill)
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            )
        }
    }
}

private const val SYSTEM_LINE_WIDTH = 0.85f

/** The voice track behind the played part, in the bubble's ink. */
private const val VOICE_TRACK_ALPHA = 0.3f
