package chat.skein.ui

import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import chat.skein.AppContainer
import chat.skein.LockState
import chat.skein.platform.DeviceAuth
import chat.skein.platform.TestPlatform
import chat.skein.platform.TrustedExcursions
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class LockedVisitComposeTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()
    private val booted = mutableListOf<AppContainer>()
    private var left = 0
    private var onList by mutableStateOf(true)

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        booted.forEach { it.appScope.cancel() }
        Dispatchers.resetMain()
    }

    /**
     * A device credential that always passes, counting its prompts. With [pinActivity] set it
     * answers the way Android 7 to 10 do: the PIN is an Activity of the system's, a trusted
     * excursion that stops the app, and the proven PIN is delivered while the app is still
     * away, ending the excursion as a result that brings the app back.
     */
    private class LockPlatform : TestPlatform() {
        var prompts = 0
        var pinActivity: (() -> Unit)? = null

        var held: CompletableDeferred<Unit>? = null

        override val excursions = TrustedExcursions()

        override val deviceAuth: DeviceAuth = object : DeviceAuth {
            override val available get() = true

            override suspend fun authenticate(): Boolean {
                prompts++
                held?.await()
                val stopsTheApp = pinActivity ?: return true
                excursions.begin()
                stopsTheApp()
                excursions.end(returning = true)
                return true
            }
        }
    }

    /**
     * The Locked chats list, entered once, with one locked chat; [onList] false stands for a
     * chat opened from it.
     */
    private fun ComposeUiTest.enter(platform: LockPlatform, pinActivity: Boolean = false, appPin: String? = null): AppContainer {
        platform.handler = { respondError(HttpStatusCode.ServiceUnavailable) }
        val c = AppContainer(platform).also { booted += it }
        runBlocking {
            c.session.save(token = "t", userId = ME, deviceId = "d1")
            if (appPin != null) {
                // An armed app lock, unlocked, Immediately (the default).
                c.appLock.set(appPin)
                c.chatListOrGate()
                c.unlock(appPin)
                withContext(Dispatchers.Default) { withTimeout(WAIT_MS) { c.lockState.first { it == LockState.Real } } }
            }
            c.write.write {
                c.db.conversationQueries.upsertConversation(
                    id = "a", type = "group", title = "Asha", avatarUrl = null, lastSeq = 0, lastRev = 0,
                    lastMessageAt = null, preview = null, senderId = null, memberCount = 2, minReadSeq = null,
                    minDeliveredSeq = null, folderId = null, archivedAt = null, disappearSeconds = null,
                    membersCanSend = null, membersCanEditInfo = null, request = 0, pending = 0,
                )
                c.db.participantQueries.upsertParticipant(
                    cid = "a",
                    userId = ME,
                    role = "member",
                    joinedAt = 0,
                    lastReadSeq = 0,
                    lastReadAt = null,
                    lastDeliveredSeq = 0,
                    lastDeliveredAt = null,
                )
            }
            assertTrue(c.chatLock.setLocked("a", locked = true))
        }
        platform.prompts = 0
        if (pinActivity) platform.pinActivity = { c.onBackgrounded() }
        val vm = screens.open(ChatListViewModel(c))
        setContent {
            harness.Frame {
                if (onList) LockedChatsScreen(vm, onBack = { left++ }, onOpenConversation = {}) else Text("in the chat")
            }
        }
        if (pinActivity) {
            waitUntil("the PIN is proven", WAIT_MS) { platform.prompts == 1 }
            waitForIdle()
            c.onForegrounded() // the PIN Activity finishes and the app resumes
            waitForIdle()
        }
        // An armed app lock has relocked over the list: the caller unlocks first.
        if (appPin == null) listShown()
        assertEquals(1, platform.prompts, "entering asks once")
        return c
    }

    private fun ComposeUiTest.listShown() =
        waitUntil("the locked list", WAIT_MS) { onAllNodesWithText("Asha").fetchSemanticsNodes().isNotEmpty() }

    private fun ComposeUiTest.openChatThenBack(away: () -> Unit) {
        onList = false
        waitUntil("the chat", WAIT_MS) { onAllNodesWithText("in the chat").fetchSemanticsNodes().isNotEmpty() }
        away()
        waitForIdle()
        onList = true
        waitForIdle()
    }

    @Test
    fun `entering through the system's own PIN Activity opens the list (Android 7 to 10)`() = runComposeUiTest {
        val platform = LockPlatform()
        enter(platform, pinActivity = true)

        assertEquals(0, left, "the list stays: the PIN Activity's own answer is not the user leaving")
        listShown()
    }

    @Test
    fun `with the app lock armed, the device PIN asks for the app PIN and then shows the list (Android 7 to 10)`() = runComposeUiTest {
        val platform = LockPlatform()
        val c = enter(platform, pinActivity = true, appPin = APP_PIN)

        waitUntil("the app lock asks", WAIT_MS) { c.lockState.value == LockState.Locked }
        runBlocking { c.unlock(APP_PIN) }
        waitUntil("the app PIN opens it", WAIT_MS) { c.lockState.value == LockState.Real }
        listShown()
        assertEquals(0, left, "the same visit: the list was not left")
        assertEquals(1, platform.prompts, "and the device PIN was asked once")
    }

    @Test
    fun `a screen rebuilt while the PIN is up keeps the one ask`() = runComposeUiTest {
        val platform = LockPlatform()
        val c = enter(platform)
        // Leave through Back and enter again, a fresh visit whose PIN is held up.
        val gate = CompletableDeferred<Unit>()
        platform.held = gate
        val vm = screens.open(ChatListViewModel(c))
        var shown by mutableStateOf(true)
        setContent {
            harness.Frame {
                if (shown) LockedChatsScreen(vm, onBack = { left++ }, onOpenConversation = {})
            }
        }
        waitUntil("the second visit asks", WAIT_MS) { platform.prompts == 2 }
        shown = false // the Activity is recreated under the PIN
        waitForIdle()
        shown = true
        waitForIdle()
        gate.complete(Unit)

        listShown()
        assertEquals(2, platform.prompts, "the rebuilt screen takes the same answer")
        assertEquals(0, left)
    }

    @Test
    fun `Back from a chat opened here shows the list without asking again`() = runComposeUiTest {
        val platform = LockPlatform()
        enter(platform)

        openChatThenBack {}

        listShown()
        assertEquals(1, platform.prompts, "the same visit asks once")
        assertEquals(0, left)
    }

    @Test
    fun `the device's own PIN screen, from the chat, is not leaving the app`() = runComposeUiTest {
        val platform = LockPlatform()
        val c = enter(platform)

        // Unlock chat from the chat's menu on Android 10: ConfirmLockPassword stops the
        // activity.
        openChatThenBack {
            c.beginTrustedExcursion()
            c.onBackgrounded()
            c.onForegrounded()
            c.endTrustedExcursion()
        }

        listShown()
        assertEquals(1, platform.prompts, "a trusted excursion keeps the visit")
    }

    @Test
    fun `leaving the app with a chat opened here on top asks again on the way back`() = runComposeUiTest {
        val platform = LockPlatform()
        val c = enter(platform)

        openChatThenBack {
            c.onBackgrounded()
            c.onForegrounded()
        }

        listShown()
        assertEquals(2, platform.prompts, "leaving the app ended the visit")
    }

    @Test
    fun `leaving the app pops the list, and the PIN screen does not`() = runComposeUiTest {
        val platform = LockPlatform()
        val c = enter(platform)

        // Unlock chat from this list's own selection, through the device's PIN screen.
        c.beginTrustedExcursion()
        c.onBackgrounded()
        waitForIdle()
        c.onForegrounded()
        c.endTrustedExcursion()
        waitForIdle()
        assertEquals(0, left, "the PIN screen is not a departure")

        c.onBackgrounded()
        waitUntil("the list pops", WAIT_MS) { left == 1 }
    }

    private companion object {
        const val ME = "me"
        const val APP_PIN = "111111"
        const val WAIT_MS = 5_000L
    }
}
