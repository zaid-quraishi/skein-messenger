package chat.skein.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.skein.resources.Res
import chat.skein.resources.album_more
import chat.skein.resources.cd_album
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/** The album bubble's test tag. */
internal const val ALBUM_TAG = "album"

/**
 * An album: four or more photos and videos drawn as one bubble, a 2×2 grid with 2dp gutters,
 * each cell the member's own [MediaContent] (thumbnail, BlurHash, progress) with its own open,
 * and "+N" over the fourth when there are more. The meta pill on the grid shows the newest
 * member's time and the lowest tick of them all ([albumMetaBubble]). TalkBack hears "Album, 6
 * items" (`cd_album`) before the cells.
 */
@Composable
internal fun AlbumContent(row: TranscriptRow, media: BubbleMedia, longPress: (() -> Unit)?) {
    val members = row.members
    val cell = (MEDIA_WIDTH - ALBUM_GUTTER) / 2
    val said = pluralStringResource(Res.plurals.cd_album, members.size, members.size)
    Box(Modifier.padding(MEDIA_INSET).testTag(ALBUM_TAG).semantics { contentDescription = said }) {
        Column(verticalArrangement = Arrangement.spacedBy(ALBUM_GUTTER)) {
            // The name that starts a run, as the one-picture bubble draws it.
            SenderName(row, Modifier.padding(start = 5.dp, top = 2.dp, bottom = 4.dp))
            members.take(CELLS).chunked(2).forEachIndexed { r, pair ->
                Row(horizontalArrangement = Arrangement.spacedBy(ALBUM_GUTTER)) {
                    pair.forEachIndexed { c, member ->
                        val index = r * 2 + c
                        Box(Modifier.size(cell).clip(RoundedCornerShape(CELL_CORNER))) {
                            member.attachment?.let { MediaContent(it, media.member?.invoke(member) ?: media, longPress, cell = cell) }
                            val more = members.size - CELLS
                            if (index == CELLS - 1 && more > 0) {
                                // A scrim with no input of its own: a tap still reaches the
                                // photo under it.
                                Box(
                                    Modifier.size(cell).background(Color.Black.copy(alpha = MORE_SCRIM)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(stringResource(Res.string.album_more, more), color = Color.White, fontSize = MORE_TEXT)
                                }
                            }
                        }
                    }
                }
            }
        }
        ScrimMetaPill(albumMetaBubble(members), Modifier.align(Alignment.BottomEnd))
    }
}

/**
 * The album's meta: the newest member's time, with the lowest tick across the members, so one
 * member still queued shows it. A failed photo is never a member: it is drawn on its own with
 * its Retry. Queued is then the lowest, then sent, delivered and read.
 */
internal fun albumMetaBubble(members: List<Bubble>): Bubble {
    val newest = members.last()
    val lowest = members.minBy { tickRank(metaTickFor(it.sendState, it.tick)) }
    return newest.copy(sendState = lowest.sendState, tick = lowest.tick)
}

private fun tickRank(tick: MetaTick): Int = when (tick) {
    MetaTick.Failed -> 0
    MetaTick.Queued -> 1
    MetaTick.Sent -> 2
    MetaTick.Delivered -> 3
    MetaTick.Read -> 4
}

private const val CELLS = 4
private val ALBUM_GUTTER = 2.dp
private val CELL_CORNER = 4.dp
private const val MORE_SCRIM = 0.45f
private val MORE_TEXT = 28.sp
