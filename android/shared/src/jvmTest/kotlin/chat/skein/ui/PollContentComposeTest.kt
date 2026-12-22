package chat.skein.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class PollContentComposeTest {

    @Test
    fun `a single-choice poll offers radio buttons and a multi-choice poll checkboxes`() = runComposeUiTest {
        var multi by androidx.compose.runtime.mutableStateOf(false)
        setContent {
            Themed { Box(Modifier.width(360.dp)) { BubbleRow(fixtureRow(poll(multi)), actions = BubbleActions(vote = { _, _ -> })) } }
        }
        assertEquals(4, onAllNodes(role(Role.RadioButton)).fetchSemanticsNodes().size)
        multi = true
        waitForIdle()
        assertEquals(4, onAllNodes(role(Role.Checkbox)).fetchSemanticsNodes().size)
    }

    @Test
    fun `2 of 5 votes reads 40 percent beside its label`() = runComposeUiTest {
        setContent { Themed { Box(Modifier.width(360.dp)) { BubbleRow(fixtureRow(poll(false))) } } }
        onNode(hasText("Martin's Corner", substring = true) and hasText("40%", substring = true)).assertExists()
    }

    @Test
    fun `the bar's fill stands off its track at 3 to 1 on the received fill`() {
        val colors = SkeinBubbleColors.Light
        val accent = bubbleNameColor(SkeinPalette.Spools[1], colors.theirsFill)
        val (track, fill) = pollBarColors(mine = false, accent = accent, colors = colors)
        val ratio = wcagContrast(fill, track.compositeOver(colors.theirsFill))
        assertTrue(ratio >= 3.0, "fill vs track ${"%.2f".format(ratio)}")
        val (mineTrack, mineFill) = pollBarColors(mine = true, accent = accent, colors = colors)
        val mineRatio = wcagContrast(mineFill, mineTrack.compositeOver(colors.mineFill))
        assertTrue(mineRatio >= 3.0, "mine: fill vs track ${"%.2f".format(mineRatio)}")
    }

    private fun role(role: Role) = SemanticsMatcher.expectValue(SemanticsProperties.Role, role)

    private fun poll(multi: Boolean) = fixtureBubble(
        body = "Dinner on Saturday?",
        type = "poll",
        senderName = "Rohan Verma",
        poll = BubblePoll(
            options = listOf(
                PollOption(0, "Martin's Corner", 2, false),
                PollOption(1, "Fisherman's Wharf", 1, false),
                PollOption(2, "Something veg", 1, false),
                PollOption(3, "Decide on the day", 1, false),
            ),
            multi = multi,
            closed = false,
        ),
    )
}
