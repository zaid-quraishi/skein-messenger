package chat.skein.ui

import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.v2.runComposeUiTest
import chat.skein.net.WireAttachment
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class VoiceBubbleContrastTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()

    @AfterTest
    fun close() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
    }

    @Test
    fun `the play control reads on my bubble`() = runComposeUiTest {
        val voice = WireAttachment(id = "att-v", kind = "voice", mime = "audio/ogg", size = 4_000, durationMs = 3_000)
        val c = runBlocking { harness.container(listOf(wire(1, body = null, sender = HARNESS_ME, type = "voice", attachment = voice))) }
        val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("Play", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }

        val pixels = onAllNodesWithText("Play", useUnmergedTree = true).onFirst().captureToImage().toPixelMap()
        val fill = SkeinBubbleColors.Light.mineFill
        var best = 0.0
        for (x in 0 until pixels.width) for (y in 0 until pixels.height) best = maxOf(best, contrastRatio(pixels[x, y], fill))
        assertTrue(best >= TEXT_CONTRAST, "the Play label's best contrast on the sent fill is ${"%.2f".format(best)}")
    }

    private companion object {
        const val TEXT_CONTRAST = 4.5
    }
}
