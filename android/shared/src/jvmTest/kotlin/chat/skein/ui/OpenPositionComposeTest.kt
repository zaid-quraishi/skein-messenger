package chat.skein.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class OpenPositionComposeTest {

    @Test
    fun `twenty unread put the divider within 96dp of the top`() = runComposeUiTest {
        var index = -1
        setContent {
            Themed {
                Box(Modifier.size(360.dp, 640.dp).testTag("viewport")) {
                    val state = rememberLazyListState()
                    FixtureTranscript(fixtureRows(total = 40, unread = 20), state)
                    index = state.firstVisibleItemIndex
                }
            }
        }
        waitForIdle()
        val viewport = onNodeWithTag("viewport").getUnclippedBoundsInRoot()
        val divider = onNodeWithTag(TranscriptTags.UNREAD_DIVIDER).getUnclippedBoundsInRoot()
        assertTrue(
            divider.top >= viewport.top && divider.top - viewport.top <= 96.dp,
            "divider top ${divider.top - viewport.top} from the viewport's top",
        )
        assertTrue(index > 0, "the list is not at the bottom")
    }

    @Test
    fun `three unread keep the list at the bottom with the divider in view`() = runComposeUiTest {
        var index = -1
        setContent {
            Themed {
                Box(Modifier.size(360.dp, 640.dp)) {
                    val state = rememberLazyListState()
                    FixtureTranscript(fixtureRows(total = 40, unread = 3), state)
                    index = state.firstVisibleItemIndex
                }
            }
        }
        waitForIdle()
        assertEquals(0, index)
        onNodeWithTag(TranscriptTags.UNREAD_DIVIDER).assertExists()
    }

    @Test
    fun `nothing unread opens at the bottom with no divider`() = runComposeUiTest {
        var index = -1
        setContent {
            Themed {
                Box(Modifier.size(360.dp, 640.dp)) {
                    val state = rememberLazyListState()
                    FixtureTranscript(fixtureRows(total = 40, unread = 0), state)
                    index = state.firstVisibleItemIndex
                }
            }
        }
        waitForIdle()
        assertEquals(0, index)
        assertEquals(0, onAllNodesWithTag(TranscriptTags.UNREAD_DIVIDER).fetchSemanticsNodes().size)
    }
}
