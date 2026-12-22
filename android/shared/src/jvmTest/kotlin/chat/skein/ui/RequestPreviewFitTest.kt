package chat.skein.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import chat.skein.AppContainer
import chat.skein.media.InsertSource
import chat.skein.media.SniffedFormat
import chat.skein.platform.Inserted
import chat.skein.platform.InsertedItem
import chat.skein.platform.PickedMedia
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
class RequestPreviewFitTest {

    private val screens = TestScreens()
    private val booted = mutableListOf<AppContainer>()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        booted.forEach { it.appScope.cancel() }
        Dispatchers.resetMain()
    }

    @Test
    fun `a request's preview keeps Send on screen above the keyboard`() = runComposeUiTest {
        val c = requestFromStranger()
        val vm = screens.open(ConversationViewModel(c, CID))
        (c.platform as TestPlatform).media.nextStageInserted = { photo() }

        setContent {
            Box(Modifier.size(PHONE_WIDTH_DP.dp, ABOVE_KEYBOARD_DP.dp)) {
                ConversationScreen(vm, onBack = {})
            }
        }
        waitUntil(timeoutMillis = WAIT_MS) { vm.state.value.request }
        vm.composerMedia.onInserted(InsertedItem("content://gif", "image/png", InsertSource.KEYBOARD, content = null))
        waitUntil(timeoutMillis = WAIT_MS) { vm.media.value is MediaCompose.Draft }
        waitForIdle()

        onNodeWithContentDescription("Send to Dev Stranger").assertIsDisplayed()
        // The caption field is typed into with the keyboard up, so all of it must be on
        // screen: the picture gives up height before the field does (the after-fix screenshot
        // on one emulator showed Send reachable and the caption cut in half). `boundsInRoot`
        // is what is left after clipping, `size` is what the layout gave it: a field squeezed
        // to nothing has size 0, a field cut by the keyboard shows less than it is.
        val caption = onNodeWithText("Add a caption…", useUnmergedTree = true).fetchSemanticsNode()
        val shown = caption.boundsInRoot.height
        assertTrue(
            caption.size.height > 0 && shown >= caption.size.height,
            "the caption field shows $shown of its ${caption.size.height} px above the keyboard",
        )
    }

    private fun requestFromStranger(): AppContainer {
        val c = AppContainer(TestPlatform()).also { booted += it }
        runBlocking {
            c.session.save(token = "t", userId = ME, deviceId = "d1")
            c.write.transaction {
                c.db.conversationQueries.upsertConversation(
                    id = CID, type = "dm", title = null, avatarUrl = null, lastSeq = 0, lastRev = 0,
                    lastMessageAt = null, preview = null, senderId = null, memberCount = 2,
                    minReadSeq = null, minDeliveredSeq = null, folderId = null, archivedAt = null,
                    disappearSeconds = null, membersCanSend = null, membersCanEditInfo = null, request = 1, pending = 0,
                )
                c.db.participantQueries.upsertRosterMember(CID, ME, "member", 1)
                c.db.participantQueries.upsertRosterMember(CID, PEER, "member", 1)
                c.db.userQueries.upsertUser(PEER, "p30ldev", "Dev Stranger", null, null, 0)
            }
        }
        c.appScope.cancel()
        return c
    }

    /**
     * A square still: its preview is sized from its dimensions alone, like a GIF once loaded.
     */
    private fun photo(): Inserted {
        val file = File.createTempFile("fit", ".png").also { it.writeBytes(ByteArray(1_024)) }
        file.deleteOnExit()
        return Inserted(
            picked = PickedMedia(path = file.absolutePath, mime = "image/png", size = file.length(), width = 498, height = 498),
            format = SniffedFormat.PNG,
            transparent = false,
        )
    }

    private companion object {
        const val ME = "750"
        const val PEER = "1300"
        const val CID = "1195"
        const val PHONE_WIDTH_DP = 411
        const val ABOVE_KEYBOARD_DP = 350
        const val WAIT_MS = 5_000L
    }
}
