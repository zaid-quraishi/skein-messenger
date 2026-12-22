package chat.skein.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ReactionPillComposeTest {

    private val reacted = fixtureBubble(
        id = "a",
        body = "Tickets are booked",
        reactions = listOf(ReactionChip("😍", 2, false), ReactionChip("👍", 2, true), ReactionChip("🔥", 1, false)),
    )

    @Test
    fun `one pill reads the top three and the total, described in full`() = runComposeUiTest {
        setContent { Themed { Box(Modifier.width(360.dp)) { BubbleRow(fixtureRow(reacted)) } } }

        val pill = onNodeWithTag(ReactionTags.PILL).fetchSemanticsNode().config
        assertEquals("😍👍🔥 5", pill[SemanticsProperties.Text].joinToString(""))
        assertEquals(listOf("5 reactions: 😍 2, 👍 2, 🔥 1"), pill[SemanticsProperties.ContentDescription])
    }

    @Test
    fun `the pill overlaps the bubble by 10dp and the next row clears it`() = runComposeUiTest {
        val next = fixtureBubble(id = "b", body = "Great")
        setContent {
            Themed {
                Column(Modifier.width(360.dp)) {
                    BubbleRow(fixtureRow(reacted))
                    BubbleRow(fixtureRow(next))
                }
            }
        }
        val bubbles = onAllNodesWithTag(BubbleTags.BUBBLE, useUnmergedTree = true).fetchSemanticsNodes().map { it.boundsInRoot }
        val pill = onNodeWithTag(ReactionTags.PILL, useUnmergedTree = true).getUnclippedBoundsInRoot()
        val d = density.density
        val overlap = (bubbles[0].bottom / d) - pill.top.value
        assertTrue(abs(overlap - 10f) <= 0.5f, "overlap ${overlap}dp")
        assertTrue(bubbles[1].top / d >= pill.bottom.value, "next bubble top ${bubbles[1].top / d} vs pill bottom ${pill.bottom.value}")
    }

    @Test
    fun `at 200 percent text the pill shows its emoji and count whole`() = runComposeUiTest {
        val next = fixtureBubble(id = "b", body = "Great")
        setContent {
            val base = androidx.compose.ui.platform.LocalDensity.current
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(base.density, fontScale = 2f),
            ) {
                Themed {
                    Column(Modifier.width(360.dp)) {
                        BubbleRow(fixtureRow(reacted))
                        BubbleRow(fixtureRow(next))
                    }
                }
            }
        }
        val label = onNode(
            androidx.compose.ui.test.hasText("😍👍🔥 5") and
                androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.hasTestTag(ReactionTags.PILL)),
            useUnmergedTree = true,
        )
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        label.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        assertTrue(layouts.single().didOverflowHeight.not(), "the label fits its height")
        val text = label.getUnclippedBoundsInRoot()
        val pill = onNodeWithTag(ReactionTags.PILL, useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue(text.top >= pill.top && text.bottom <= pill.bottom, "text $text inside pill $pill")
        val bubbles = onAllNodesWithTag(BubbleTags.BUBBLE, useUnmergedTree = true).fetchSemanticsNodes().map { it.boundsInRoot }
        val d = density.density
        assertTrue(bubbles[1].top / d >= pill.bottom.value, "next bubble top ${bubbles[1].top / d} vs pill bottom ${pill.bottom.value}")
        // Found on the device: a half-height overhang lifted the taller pill over the time.
        assertEquals(10f, bubbles[0].bottom / d - pill.top.value, 1f, "the pill overlaps the bubble by 10dp")
    }
}
