package chat.skein.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import chat.skein.AppContainer
import chat.skein.net.WireMessage
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class TombstoneChromeTest {

    @Test
    fun `deleting my message drops its reactions in the same transaction`() = runTest {
        val c = AppContainer(TestPlatform()).also { it.session.save(token = "t", userId = ME, deviceId = "d1") }
        c.messages.applyServerMessages(
            CID,
            listOf(
                WireMessage(
                    id = "srv-1",
                    clientId = "m1",
                    senderId = ME,
                    seq = 1,
                    rev = 1,
                    body = "Tombstone test",
                    createdAt = "2026-09-24T09:55:00.000Z",
                ),
            ),
        )
        c.messages.react("m1", "😂")
        assertEquals(1, reactions(c, "m1"), "the reaction landed")

        c.messages.delete("m1")
        assertEquals(0, reactions(c, "m1"), "a tombstone keeps no reactions")
    }

    @Test
    fun `a deleted row draws no reaction pill`() = runComposeUiTest {
        val tombstone = fixtureBubble(body = null, mine = true, deleted = true, reactions = listOf(ReactionChip("😂", 1, false)))
        setContent { Themed { Box(Modifier.width(360.dp)) { BubbleRow(fixtureRow(tombstone)) } } }
        assertEquals(0, onAllNodesWithText("😂", substring = true, useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    private suspend fun reactions(c: AppContainer, localId: String): Int =
        c.write.write { c.db.reactionQueries.forMessage(localId).executeAsList().size }

    private companion object {
        const val CID = "c1"
        const val ME = "me"
    }
}
