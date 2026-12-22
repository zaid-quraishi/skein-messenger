package chat.skein.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

internal fun fixtureRows(total: Int, unread: Int, mineFrom: Int = Int.MAX_VALUE): List<TranscriptRow> {
    val chronological = (1..total).map { n ->
        val bubble =
            fixtureBubble(id = "m$n", body = "line $n", seq = n.toLong(), mine = n >= mineFrom, createdAt = FIXTURE_AT + n * 1_000L)
        TranscriptRow(
            key = bubble.localId,
            bubble = bubble,
            run = RunPosition.Single,
            showName = false,
            showAvatar = false,
            avatarGutter = false,
            dayBreak = null,
            unreadDivider = if (unread > 0 && n == total - unread + 1) unread.toLong() else null,
            jumbo = null,
        )
    }
    return chronological.reversed()
}

@Composable
internal fun FixtureTranscript(
    rows: List<TranscriptRow>,
    listState: LazyListState,
    scrolledToBottom: Flow<Unit> = emptyFlow(),
    onBottom: () -> Unit = {},
    jump: JumpRequest? = null,
    /** What a ViewModel does once its jump is carried out: it lets go of it. */
    onJumpHandled: (Long) -> Unit = {},
) {
    Transcript(
        rows = rows,
        listState = listState,
        ready = true,
        jumpTarget = null,
        jump = jump,
        onJumpHandled = onJumpHandled,
        newestKey = rows.firstOrNull()?.key,
        scrolledToBottom = scrolledToBottom,
        paging = TranscriptPaging(onLoadOlder = {}, onBottom = onBottom),
        modifier = Modifier.fillMaxWidth(),
    ) { row, _, _ ->
        Box(Modifier.fillMaxWidth().height(ROW_DP.dp)) { Text(row.bubble.body.orEmpty()) }
    }
}

internal const val ROW_DP = 40
