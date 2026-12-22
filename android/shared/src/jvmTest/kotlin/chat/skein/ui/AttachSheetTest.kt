package chat.skein.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import chat.skein.AppContainer
import chat.skein.platform.PickedMedia
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.Locale
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class AttachSheetTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()

    @AfterTest
    fun close() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
    }

    private fun open(): Pair<ConversationViewModel, AppContainer> {
        val c = runBlocking { harness.container(listOf(wire(1))) }
        return screens.open(ConversationViewModel(c, HARNESS_CID)) to c
    }

    private fun ComposeUiTest.sheet(vm: ConversationViewModel, widthDp: Int = 320) = setContent {
        Themed {
            val media by vm.media.collectAsState()
            val hd by vm.originalQuality.collectAsState()
            // On the sheet's own ground (a bottom sheet's container colour).
            Box(Modifier.width(widthDp.dp).background(MaterialTheme.colorScheme.surfaceContainerLow)) {
                AttachSheetContent(vm, media, hd, onClose = {}, onOpenPoll = {}, onOpenContact = {})
            }
        }
    }

    @Test
    fun `every tile is on screen at 320dp wide`() = runComposeUiTest {
        val (vm, _) = open()
        sheet(vm)
        for (label in listOf("Document", "Camera", "Video", "Gallery", "Location", "Contact", "Poll")) {
            onNodeWithText(label).assertIsDisplayed()
        }
        onNodeWithText("Send in HD").assertIsDisplayed()
    }

    @Test
    fun `the Hindi labels fit whole`() = runComposeUiTest {
        val (vm, _) = open()
        val previous = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag("hi"))
        try {
            sheet(vm)
            waitForIdle()
            for (label in listOf("दस्तावेज़", "कैमरा", "वीडियो", "गैलरी", "स्थान", "संपर्क", "पोल")) {
                val node = onNodeWithText(label, useUnmergedTree = true).fetchSemanticsNode()
                val layouts = mutableListOf<TextLayoutResult>()
                node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
                val layout = layouts.single()
                // One whole line: not ellipsized, not wrapped, and the glyphs no wider than
                // the node. (`hasVisualOverflow` reads true for any short centred label here:
                // its paragraph is laid out at the tile's width while the node takes the
                // text's own.)
                assertFalse(layout.isLineEllipsized(0), "$label is cut short")
                assertEquals(1, layout.lineCount, "$label wraps")
                assertFalse(layout.didOverflowHeight, "$label is clipped top or bottom")
                val glyphs = layout.getLineRight(0) - layout.getLineLeft(0)
                assertTrue(glyphs <= layout.size.width + 1f, "$label's glyphs ($glyphs) are wider than its node (${layout.size.width})")
            }
        } finally {
            Locale.setDefault(previous)
        }
    }

    /**
     * Found on the emulator: off, the switch drew in the theme's `outline`, the linen
     * hairline, and could not be seen on the sheet. Off, its thumb and edge take
     * `onSurfaceVariant` (WCAG 1.4.11).
     */
    @Test
    fun `the HD switch can be seen while off`() = runComposeUiTest {
        val (vm, _) = open()
        sheet(vm)
        val pixels = onNodeWithTag(AttachTags.HD_SWITCH, useUnmergedTree = true).captureToImage().toPixelMap()
        val ground = pixels[0, 0]
        var best = 0.0
        for (x in 0 until pixels.width) for (y in 0 until pixels.height) best = maxOf(best, contrastRatio(pixels[x, y], ground))
        assertTrue(best >= 3.0, "the off switch's best contrast on its ground is ${"%.2f".format(best)}")
    }

    @Test
    fun `HD switches on for the next send and is off again after it`() = runComposeUiTest {
        val (vm, c) = open()
        sheet(vm)
        onNodeWithTag(AttachTags.HD).assertIsOff().performClick()
        waitUntil("HD is on", 5_000) { vm.originalQuality.value }
        onNodeWithTag(AttachTags.HD).assertIsOn()

        val file = File.createTempFile("pick", ".jpg").also { it.writeBytes(ByteArray(2_048)) }
        (c.platform as TestPlatform).media.nextPick =
            { PickedMedia(path = file.absolutePath, mime = "image/jpeg", size = file.length(), width = 400, height = 300) }
        runOnIdle { vm.attachVisual() }
        waitUntil("the pick is a draft", 5_000) { vm.media.value is MediaCompose.Draft }
        runOnIdle { vm.sendDraft() }

        waitUntil("HD is off after the send", 5_000) { !vm.originalQuality.value }
        onNodeWithTag(AttachTags.HD).assertIsOff()
        assertTrue(vm.media.value == MediaCompose.Idle)
    }
}
