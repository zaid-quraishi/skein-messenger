package chat.skein.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.skein.data.AttachmentKind
import chat.skein.format.Markdown
import chat.skein.resources.Res
import chat.skein.resources.cd_quote_jump
import chat.skein.resources.quote_you
import org.jetbrains.compose.resources.stringResource

/**
 * One quoted parent: a 3dp accent bar, the author — "You", or their name in one-to-one chats
 * too — two lines of what they said, and a 40dp thumbnail when the parent is a picture. A tap
 * jumps to the original.
 *
 * @param onMineFill the block sits inside my own (sent) bubble: its accent is `onMine`.
 * @param onNeedThumbnail asks for a missing parent thumbnail by the parent's local id.
 */
@Composable
internal fun QuoteBlock(
    quote: BubbleQuote,
    onClick: (() -> Unit)?,
    inBubble: Boolean,
    modifier: Modifier = Modifier,
    onMineFill: Boolean = false,
    decode: suspend (String, Int) -> ImageBitmap? = { _, _ -> null },
    onNeedThumbnail: (String) -> Unit = {},
    /**
     * In place of the author: the composer's "Editing" block names the act, not the person.
     */
    label: String? = null,
    trailing: @Composable (() -> Unit)? = null,
) {
    val colors = LocalBubbleColors.current
    val content = LocalContentColor.current
    val fill = if (inBubble) content.copy(alpha = colors.quoteTintAlpha) else MaterialTheme.colorScheme.surfaceVariant
    val accent = quoteAccent(
        quote,
        colors,
        onMineFill,
        fill.compositeOver(
            if (onMineFill) {
                colors.mineFill
            } else if (inBubble) {
                colors.theirsFill
            } else {
                MaterialTheme.colorScheme.surface
            },
        ),
    )
    val visual = quote.attachmentKind == AttachmentKind.IMAGE || quote.attachmentKind == AttachmentKind.VIDEO
    val parentLocal = quote.parentLocalId
    val wantsThumb = visual && !quote.deleted && quote.thumbPath == null
    LaunchedEffect(parentLocal, quote.thumbPath) {
        if (wantsThumb && parentLocal != null) onNeedThumbnail(parentLocal)
    }
    val jumpLabel = stringResource(Res.string.cd_quote_jump)
    Row(
        modifier
            .height(IntrinsicSize.Min)
            .testTag(BubbleTags.QUOTE)
            .clip(RoundedCornerShape(8.dp))
            .background(fill)
            .then(if (onClick != null) Modifier.clickable(onClickLabel = jumpLabel, onClick = onClick) else Modifier)
            .semantics {
                if (onClick != null) {
                    onClick(label = jumpLabel) {
                        onClick()
                        true
                    }
                }
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(3.dp).fillMaxHeight().background(accent))
        // The text fills the block, so a thumbnail and the × sit at its end, in the composer
        // and in a bubble alike. Filling does not widen a bubble: a Row's intrinsic width
        // ignores it, and the bubble gives the block its width.
        Column(Modifier.weight(1f).padding(horizontal = 8.dp, vertical = 5.dp)) {
            val author = label ?: if (quote.mine) stringResource(Res.string.quote_you) else quote.senderName
            author?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                    color = accent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val text = quoteText(quote)
            // Remembered by its inputs, as the body's styling is: a quote never skips, since
            // its row and its jump are new on every emission, and this is a full link pass
            // over the parent's body, up to 4096 characters.
            val ground = content.copy(alpha = MONO_GROUND_ALPHA)
            val shown = remember(text, inBubble, ground) {
                if (inBubble) AnnotatedString(isolateLinks(Markdown.plain(text))) else styledBody(text, ground)
            }
            Text(
                shown,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 17.sp),
                color = if (inBubble) content else MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (visual && !quote.deleted) {
            val thumb = rememberDecodedImage(quote.thumbPath, THUMB_EDGE, decode)
            Box(Modifier.padding(4.dp).size(THUMB_DP).clip(RoundedCornerShape(6.dp)).background(content.copy(alpha = 0.12f))) {
                thumb?.let { Image(it, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.size(THUMB_DP)) }
            }
        }
        trailing?.invoke()
    }
}

internal fun quoteAccent(quote: BubbleQuote, colors: SkeinBubbleColors, onMineFill: Boolean, blockFill: Color): Color = when {
    quote.mine && onMineFill -> colors.onMine
    quote.mine -> bubbleNameColor(colors.tickRead, blockFill)
    else -> bubbleNameColor(SkeinPalette.spoolFor(quote.senderName), blockFill)
}

private val THUMB_DP = 40.dp
private const val THUMB_EDGE = 160
