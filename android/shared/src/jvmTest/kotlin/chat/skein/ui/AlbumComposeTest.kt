package chat.skein.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class AlbumComposeTest {

    private fun member(i: Int, mine: Boolean = false, sendState: SendState = SendState.Sent) = fixtureBubble(
        id = "m$i",
        body = null,
        mine = mine,
        type = "media",
        seq = i.toLong(),
        createdAt = FIXTURE_AT + i * 1_000L,
        attachment = fixturePhoto().copy(serverId = "att-$i"),
        sendState = sendState,
    )

    private fun album(members: List<Bubble>) = fixtureRow(members.last()).copy(key = members.first().localId, album = members)

    @Test
    fun `six photos draw four cells and +2`() = runComposeUiTest {
        setContent { Themed { BubbleRow(album((1..6).map { member(it) })) } }
        assertEquals(4, onAllNodesWithTag(BubbleTags.MEDIA, useUnmergedTree = true).fetchSemanticsNodes().size)
        onNodeWithText("+2", useUnmergedTree = true).assertExists()
    }

    @Test
    fun `the album names itself for TalkBack with its count`() = runComposeUiTest {
        setContent { Themed { BubbleRow(album((1..6).map { member(it) })) } }
        onNode(hasTestTag(ALBUM_TAG) and hasContentDescription("Album, 6 items"), useUnmergedTree = true).assertExists()
        // Each cell opens its photo, so each is named: the meta that names a lone photo is the
        // album's.
        assertEquals(
            4,
            onAllNodes(hasTestTag(BubbleTags.MEDIA) and hasContentDescription("Photo"), useUnmergedTree = true).fetchSemanticsNodes().size,
        )
    }

    @Test
    fun `each failed photo keeps its own Retry`() = runComposeUiTest {
        val sent = (1..4).map { member(it, mine = true) }
        val failed = (5..6).map { member(it, mine = true, sendState = SendState.Failed).copy(seq = null) }
        val rows = transcriptRows((sent + failed).reversed(), isGroup = false, marker = null, zone = kotlinx.datetime.TimeZone.UTC)
        setContent { Themed { Column { rows.forEach { BubbleRow(it, onRetry = {}) } } } }
        assertEquals(2, onAllNodesWithText("Retry").fetchSemanticsNodes().size)
    }

    @Test
    fun `a tap on the third cell opens the third member`() = runComposeUiTest {
        val opened = mutableListOf<String>()
        setContent {
            Themed {
                BubbleRow(
                    album((1..6).map { member(it) }),
                    media = BubbleMedia(member = { m -> BubbleMedia(onOpen = { opened += m.localId }) }),
                )
            }
        }
        onAllNodesWithTag(BubbleTags.MEDIA, useUnmergedTree = true)[2].performClick()
        assertEquals(listOf("m3"), opened)
    }

    @Test
    fun `one queued member shows the clock, at the newest member's time`() = runComposeUiTest {
        val members = (1..4).map { member(it, mine = true, sendState = if (it == 2) SendState.Queued else SendState.Sent) }
        setContent { Themed { BubbleRow(album(members)) } }
        val newest = bubbleStamp(members.last().createdAt)
        onNode(
            hasTestTag(BubbleTags.META) and hasContentDescription("Waiting to send, $newest"),
            useUnmergedTree = true,
        ).assertExists()
    }
}
