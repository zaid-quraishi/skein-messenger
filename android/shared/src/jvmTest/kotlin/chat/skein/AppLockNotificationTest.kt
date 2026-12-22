package chat.skein

import chat.skein.data.AppLockSlot
import chat.skein.data.SyncKeys
import chat.skein.platform.Notifier
import chat.skein.platform.TestPlatform
import chat.skein.ui.LockViewModel
import chat.skein.ui.TestScreens
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class AppLockNotificationTest {

    private val screens = TestScreens()
    private val booted = mutableListOf<AppContainer>()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun cleanup() {
        screens.closeAll()
        booted.forEach { it.appScope.cancel() }
        Dispatchers.resetMain()
    }

    /** Counts what reaches the shade. */
    private class RecordingNotifier : Notifier {
        var cleared = 0
        override suspend fun postFor(conversationId: String) = Unit
        override suspend fun clear(conversationIds: Collection<String>) = Unit
        override fun clearAll() {
            cleared += 1
        }
        override fun enterConversation(conversationId: String): Any = Unit
        override fun leaveConversation(token: Any) = Unit
    }

    private suspend fun armed(): AppContainer {
        val platform = TestPlatform().also { it.handler = { respondError(HttpStatusCode.ServiceUnavailable) } }
        val c = AppContainer(platform).also { booted += it }
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.appLock.set("111111")
        c.appLock.setDecoy("222222")
        return c
    }

    @Test
    fun `while merely locked, notifications post as they always did`() = runTest {
        val c = armed()
        c.boot()
        assertEquals(LockState.Locked, c.lockState.value)
        var posted = 0

        c.appLock.postUnlessQuiet { { posted += 1 } }

        assertEquals(1, posted, "the lock guards the app, not the shade")
    }

    @Test
    fun `with al_quiet in the store, nothing is prepared and nothing posts`() = runTest {
        val c = armed()
        c.session.put(SyncKeys.AL_QUIET, "1") // what a woken process finds: no boot, only the store
        var prepared = 0
        var posted = 0

        c.appLock.postUnlessQuiet {
            prepared += 1
            val post = { posted += 1 }
            post
        }

        assertEquals(0, prepared, "a quiet handset does no work")
        assertEquals(0, posted)
    }

    @Test
    fun `al_quiet set while the post is being prepared still drops it`() = runTest {
        val c = armed()
        var posted = 0

        c.appLock.postUnlessQuiet {
            c.appLock.enter(AppLockSlot.Decoy) // the decoy opens mid-way through the reads
            val post = { posted += 1 }
            post
        }

        assertEquals(0, posted, "a real sender's name must never land in the decoy's shade")
    }

    @Test
    fun `the next real unlock clears al_quiet and posting resumes`() = runTest {
        val c = armed()
        c.appLock.enter(AppLockSlot.Decoy)
        var posted = 0
        c.appLock.postUnlessQuiet { { posted += 1 } }
        assertEquals(0, posted, "seed check: quiet")

        c.appLock.enter(AppLockSlot.Real)
        c.appLock.postUnlessQuiet { { posted += 1 } }

        assertEquals(1, posted)
    }

    @Test
    fun `a finger-opened decoy quiets and clears the shade exactly as the PIN-opened one`() = runTest {
        val byPin = armed().also { it.notifier = RecordingNotifier() }
        byPin.boot()
        byPin.unlock("222222")
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { byPin.lockState.first { it == LockState.Decoy } } }

        val byFinger = armed().also { it.notifier = RecordingNotifier() }
        byFinger.appLock.enableFingerprint(AppLockSlot.Decoy)
        byFinger.boot()
        val vm = screens.open(LockViewModel(byFinger))
        withContext(Dispatchers.Default) {
            vm.onShown()
            delay(SETTLE_MS)
        }
        vm.fingerprint()
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { byFinger.lockState.first { it == LockState.Decoy } } }

        for (c in listOf(byPin, byFinger)) {
            assertTrue(c.appLock.isQuietInStore())
            assertEquals(1, (c.notifier as RecordingNotifier).cleared, "every posted notification cancelled on entry")
        }
    }

    @Test
    fun `the sync never posts, and every Android post goes through the quiet gate`() {
        val root = repoRoot()
        val sync = File(root, "shared/src/commonMain/kotlin/chat/skein/sync/SyncEngine.kt").readText()
        assertFalse(sync.contains("postFor("), "a real unlock's sync must not post a burst for the quiet window")

        val notifier = File(root, "androidApp/src/main/kotlin/chat/skein/android/push/AndroidNotifier.kt").readText()
        assertTrue(
            notifier.contains("override suspend fun postFor(conversationId: String) = container.appLock.postUnlessQuiet"),
            "a message notification is posted only through the gate",
        )
        assertFalse(notifier.contains("isQuietInStore"), "no hand-rolled read beside the gate that could drift from it")

        val clear = notifier.replace("\r\n", "\n").substringAfter(" fun clear(").substringBefore("\n    }\n")
        assertFalse(clear.contains("notify("), "no bare notify( in clear(): the summary re-post goes through the gate")
        assertTrue(clear.contains("container.appLock.postUnlessQuiet"), "the summary re-post is handed to the quiet gate")

        val service = File(root, "androidApp/src/main/kotlin/chat/skein/android/push/SkeinMessagingService.kt").readText()
        assertTrue(service.contains("container.appLock.postUnlessQuiet { { postLinkNotification() } }"), "\"new device linked\" too")
    }

    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir"))
        repeat(6) {
            val here = dir ?: return@repeat
            if (File(here, "androidApp").isDirectory && File(here, "shared").isDirectory) return here
            dir = here.parentFile
        }
        error("could not find the android/ root from ${System.getProperty("user.dir")}")
    }

    private companion object {
        const val SETTLE_MS = 300L
    }
}
