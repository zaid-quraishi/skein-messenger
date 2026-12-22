package chat.skein.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class LinkPreviewCardComposeTest {

    @Test
    fun `the card names the link's host`() = runComposeUiTest {
        val url = "https://en.wikipedia.org/wiki/Palolem_Beach"
        val bubble = fixtureBubble(body = "Found the place for day 2 — $url")
            .copy(preview = BubbleLinkPreview(url = url, title = "Palolem Beach", description = "A beach in South Goa", imageUrl = null))
        setContent { Themed { Box(Modifier.width(360.dp)) { BubbleRow(fixtureRow(bubble)) } } }

        onNodeWithText("en.wikipedia.org").assertExists()
    }
}
