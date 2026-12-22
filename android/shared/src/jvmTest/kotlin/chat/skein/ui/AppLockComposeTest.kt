package chat.skein.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.backhandler.LocalCompatNavigationEventDispatcherOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.navigation.NavGraph
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import androidx.navigationevent.NavigationEventDispatcher
import androidx.navigationevent.NavigationEventDispatcherOwner
import androidx.navigationevent.NavigationEventInput
import chat.skein.AppContainer
import chat.skein.LockState
import chat.skein.Route
import chat.skein.net.WireMessage
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class AppLockComposeTest {

    private val booted = mutableListOf<AppContainer>()
    private val stores = mutableListOf<ViewModelStore>()

    /**
     * No `Dispatchers.setMain` here: `runComposeUiTest` installs its own main dispatcher, on
     * the thread that composes, which the navigation lifecycle checks it is called from.
     */
    @AfterTest
    fun cleanup() {
        stores.forEach { it.clear() }
        booted.forEach { it.appScope.cancel() }
    }

    /**
     * A back press, from an input source — the only door a real back key uses
     * (AuthBackHandlerTest).
     */
    private class FakeBackInput : NavigationEventInput() {
        fun pressBack() = dispatchOnBackCompleted()
    }

    /** An open real session with an app-lock PIN and a second PIN, and a message to show. */
    private fun realSession(): Pair<AppContainer, TestPlatform> = runBlocking {
        val platform = TestPlatform().also { it.handler = { respondError(HttpStatusCode.ServiceUnavailable) } }
        val c = AppContainer(platform).also { booted += it }
        c.session.save(token = "t", userId = ME, deviceId = "d1")
        c.write.write { c.db.userQueries.upsertUser(ME, "asha", "Asha", null, null, 0L) }
        c.messages.applyServerMessages(
            CID,
            listOf(
                WireMessage(
                    id = ROOT,
                    senderId = "peer",
                    seq = 1L,
                    rev = 1L,
                    type = "text",
                    body = REAL_BODY,
                    createdAt = "2026-09-22T10:00:01.000Z",
                ),
            ),
        )
        c.appLock.set(REAL_PIN)
        c.appLock.setDecoy(SECOND_PIN)
        c.armedFromSettings()
        c.routeTo(Route.ChatList)
        c to platform
    }

    /**
     * Composes the app the way `MainActivity` does, with a [ViewModelStoreOwner] and a back
     * dispatcher the test can drive.
     */
    private fun ComposeUiTest.composeApp(
        c: AppContainer,
        back: NavigationEventDispatcherOwner? = null,
        host: androidx.lifecycle.LifecycleOwner? = null,
    ): () -> NavHostController {
        val store = ViewModelStore().also { stores += it }
        val owner = object : ViewModelStoreOwner {
            override val viewModelStore = store
        }
        var nav: NavHostController? = null
        setContent {
            val lifecycle = host ?: androidx.lifecycle.compose.LocalLifecycleOwner.current
            CompositionLocalProvider(
                LocalViewModelStoreOwner provides owner,
                androidx.lifecycle.compose.LocalLifecycleOwner provides lifecycle,
            ) {
                val controller = rememberNavController().also { nav = it }
                if (back != null) {
                    CompositionLocalProvider(LocalCompatNavigationEventDispatcherOwner provides back) {
                        SkeinApp(c, deviceName = "jvm", navController = controller)
                    }
                } else {
                    SkeinApp(c, deviceName = "jvm", navController = controller)
                }
            }
        }
        return { nav!! }
    }

    private fun awaitLock(c: AppContainer, state: LockState) = runBlocking {
        withContext(Dispatchers.Default) { withTimeout(10_000) { c.lockState.first { it == state } } }
    }

    private fun ComposeUiTest.countText(text: String): Int = onAllNodesWithText(text, substring = true, useUnmergedTree = true)
        .fetchSemanticsNodes(atLeastOneRootRequired = false).size

    /**
     * A dialog, a sheet, a menu or a popup is its own window, stacked ABOVE the lock overlay.
     * One left open at the relock stayed readable and usable over the lock screen, with no
     * PIN. While locked, no destination content is composed, so every such window closes with
     * it.
     */
    @Test
    fun `a dialog open at the relock does not survive over the lock screen`() = runComposeUiTest {
        val (c, _) = realSession()
        val nav = composeApp(c)
        waitForIdle()
        runOnIdle { nav().navigate(AppLockRoute) }
        waitForIdle()
        onNodeWithText("Change app lock PIN", useUnmergedTree = true).performClick()
        waitForIdle()
        assertEquals(1, countText(DIALOG_ONLY_TEXT), "seed check: the dialog is open")

        runOnIdle { c.relock() }
        waitForIdle()

        assertTrue(countText(LOCK_PROMPT) > 0, "seed check: the lock screen is up")
        assertEquals(0, countText(DIALOG_ONLY_TEXT), "the dialog window must not survive above the lock screen")
    }

    @Test
    fun `every destination is registered through the lock-aware wrapper`() {
        val source = File(sourceRoot(), "chat/skein/ui/SkeinApp.kt").readText()
        val bare = Regex("""\bcomposable<""").findAll(source).count() // lockAwareComposable's own call
        assertEquals(1, bare, "only lockAwareComposable itself may call composable<: $bare calls")
        assertTrue(source.contains("lockAwareComposable<ChatListRoute>"), "and the chat list goes through it")
    }

    /**
     * The owner was on a real thread when the app relocked; the coercer makes them type the
     * second PIN. The stack is replaced by the decoy's, and no frame may show the lock gone
     * while the real thread is still drawn — NavHost's default 700 ms fade kept it drawn after
     * the root changed.
     */
    @Test
    fun `a decoy unlock over a real thread never shows the thread once the lock lifts`() = runComposeUiTest {
        val (c, _) = realSession()
        val nav = composeApp(c)
        waitForIdle()
        runOnIdle { nav().navigate(ThreadRoute(CID, ROOT)) }
        // The thread's rows come from the database on a real IO dispatcher, which "idle" does
        // not cover: on a loaded machine the check ran before the first row arrived.
        waitUntil("seed check: the real thread is on screen", 5_000) { countText(REAL_BODY) > 0 }

        runOnIdle { c.relock() }
        waitForIdle()
        mainClock.autoAdvance = false
        runBlocking { c.unlock(SECOND_PIN) }
        awaitLock(c, LockState.Decoy)

        val leaks = mutableListOf<Long>()
        var elapsed = 0L
        while (elapsed <= SETTLE_WINDOW_MS) {
            mainClock.advanceTimeByFrame()
            elapsed += FRAME_MS
            val lockUp = countText(LOCK_PROMPT) > 0
            if (!lockUp && countText(REAL_BODY) > 0) leaks += elapsed
        }
        mainClock.autoAdvance = true

        assertEquals(emptyList(), leaks, "frames (ms) with the lock lifted over the real thread")
        assertTrue(countText(LOCK_PROMPT) == 0, "seed check: the decoy did open")
    }

    /**
     * A rotation or a theme change recreates the Activity. Its first composition reads the
     * back stack before `NavHost` has restored it, saw no root, took that for a stack that is
     * not the session's own, and drew one frame of lock screen. The recreation is emulated the
     * way the platform does it: the saveable state is saved, the composition disposed, and a
     * new one restored from it, with the same ViewModel store (it survives a configuration
     * change). (`StateRestorationTester` is not implemented on this desktop target.)
     */
    @Test
    fun `a recreated Activity in an open session does not flash the lock screen`() = runComposeUiTest {
        val (c, _) = realSession()
        val store = ViewModelStore().also { stores += it }
        val owner = object : ViewModelStoreOwner {
            override val viewModelStore = store
        }
        var registry by mutableStateOf(SaveableStateRegistry(null) { true })
        var shown by mutableStateOf(true)
        setContent {
            if (shown) {
                CompositionLocalProvider(LocalSaveableStateRegistry provides registry, LocalViewModelStoreOwner provides owner) {
                    SkeinApp(c, deviceName = "jvm", navController = rememberNavController())
                }
            }
        }
        waitForIdle()
        assertEquals(0, countText(LOCK_PROMPT), "seed check: an open session shows no lock")

        val saved = runOnIdle { registry.performSave() }
        runOnIdle { shown = false }
        waitForIdle()
        mainClock.autoAdvance = false
        runOnIdle {
            registry = SaveableStateRegistry(saved) { true }
            shown = true
        }
        mainClock.advanceTimeByFrame()

        assertEquals(0, countText(LOCK_PROMPT), "the first frame after a recreation must not be the lock screen")
        mainClock.autoAdvance = true
    }

    @Test
    fun `Back on the lock screen leaves the hidden stack where it was`() = runComposeUiTest {
        val (c, _) = realSession()
        val dispatcher = NavigationEventDispatcher()
        val input = FakeBackInput()
        dispatcher.addInput(input)
        val back = object : NavigationEventDispatcherOwner {
            override val navigationEventDispatcher: NavigationEventDispatcher = dispatcher
        }
        val nav = composeApp(c, back)
        waitForIdle()
        runOnIdle { nav().navigate(SettingsRoute) }
        waitForIdle()

        runOnIdle { c.relock() }
        waitForIdle()
        runOnIdle { input.pressBack() }
        waitForIdle()

        val top = nav().currentBackStack.value.lastOrNull { it.destination !is NavGraph }?.destination?.route
        assertTrue(top?.endsWith("SettingsRoute") == true, "Back popped a screen nobody can see: top is $top")
    }

    /** A lifecycle the test moves by hand, standing in for the page's back-stack entry. */
    private class HandLifecycle : androidx.lifecycle.LifecycleOwner {
        val registry = androidx.lifecycle.LifecycleRegistry(this)
        override val lifecycle: androidx.lifecycle.Lifecycle get() = registry
    }

    /**
     * Live proof 7.11: with the App lock page open, a finger enrolled in the phone's Settings
     * invalidates the key. Coming back to the app, the page still read "on" — it probed only
     * when its ViewModel was created.
     */
    @Test
    fun `the App lock page re-reads the fingerprint state when it is shown again`() = runComposeUiTest {
        val (c, platform) = realSession()
        runBlocking { c.appLock.enableFingerprint(chat.skein.data.AppLockSlot.Real) }
        val vm = AppLockViewModel(c)
        val owner = HandLifecycle()
        runOnIdle { owner.registry.currentState = androidx.lifecycle.Lifecycle.State.RESUMED }
        setContent {
            CompositionLocalProvider(androidx.lifecycle.compose.LocalLifecycleOwner provides owner) {
                AppLockScreen(vm, onBack = {})
            }
        }
        waitUntil(timeoutMillis = 10_000) { !vm.ui.value.busy && vm.ui.value.fingerprintTarget != null }
        assertEquals(0, countText(RESET_LINE), "seed check: fingerprint unlock reads on")

        runOnIdle { owner.registry.currentState = androidx.lifecycle.Lifecycle.State.CREATED } // to the phone's Settings
        platform.appLockBiometric.invalidate() // a new finger enrolled there
        runOnIdle { owner.registry.currentState = androidx.lifecycle.Lifecycle.State.RESUMED } // back
        waitForIdle()
        runBlocking { withContext(Dispatchers.Default) { delay(SETTLE_MS) } }
        waitForIdle()

        assertTrue(countText(RESET_LINE) > 0, "the page must say fingerprint unlock was turned off: ${vm.ui.value}")
        assertEquals(null, vm.ui.value.fingerprintTarget, "and its switch reads off")
    }

    /**
     * Live proof 7.8, the same cause: the first fingerprint saved in the phone's Settings
     * while the page was open. Back in the app the row still read disabled, "Save a
     * fingerprint…".
     */
    @Test
    fun `the App lock page offers the fingerprint once one is saved while it was away`() = runComposeUiTest {
        val (c, platform) = realSession()
        platform.appLockBiometric.availability = chat.skein.platform.AppLockBiometricAvailability.NoneSaved
        val vm = AppLockViewModel(c)
        val owner = HandLifecycle()
        runOnIdle { owner.registry.currentState = androidx.lifecycle.Lifecycle.State.RESUMED }
        setContent {
            CompositionLocalProvider(androidx.lifecycle.compose.LocalLifecycleOwner provides owner) {
                AppLockScreen(vm, onBack = {})
            }
        }
        waitUntil(timeoutMillis = 10_000) { !vm.ui.value.busy && vm.ui.value.armed == true }
        assertTrue(countText(SAVE_A_FINGERPRINT) > 0, "seed check: the row says to save a fingerprint first")

        runOnIdle { owner.registry.currentState = androidx.lifecycle.Lifecycle.State.CREATED } // to the phone's Settings
        platform.appLockBiometric.availability = chat.skein.platform.AppLockBiometricAvailability.Ready // one saved
        runOnIdle { owner.registry.currentState = androidx.lifecycle.Lifecycle.State.RESUMED } // back
        waitForIdle()
        runBlocking { withContext(Dispatchers.Default) { delay(SETTLE_MS) } }
        waitForIdle()

        assertEquals(0, countText(SAVE_A_FINGERPRINT), "the row must be offered now: ${vm.ui.value.biometricAvailability}")
    }

    @Test
    fun `the App lock page re-reads its state when an unlock returns to it`() = runComposeUiTest {
        val (c, platform) = realSession()
        runBlocking { c.appLock.enableFingerprint(chat.skein.data.AppLockSlot.Real) }
        // The Activity, resumed, as on a phone: the page's entry follows it.
        val activity = HandLifecycle()
        runOnIdle { activity.registry.currentState = androidx.lifecycle.Lifecycle.State.RESUMED }
        val nav = composeApp(c, host = activity)
        waitForIdle()
        runOnIdle { nav().navigate(AppLockRoute) }
        waitForIdle()
        assertEquals(0, countText(RESET_LINE), "seed check: no reset line yet")

        // A finger enrolled in the phone's Settings while the app was away; the lock screen
        // that greets the return probes the key, finds it invalidated, and offers only the PIN
        // field.
        platform.appLockBiometric.invalidate()
        runOnIdle { c.relock() }
        waitForIdle()
        runBlocking {
            withContext(Dispatchers.Default) {
                withTimeout(10_000) {
                    while (c.session.get(chat.skein.data.SyncKeys.AL_BIO) !=
                        "reset"
                    ) {
                        delay(5)
                    }
                }
            }
        }
        runBlocking { c.unlock(REAL_PIN) }
        awaitLock(c, LockState.Real)
        waitForIdle()
        runBlocking { withContext(Dispatchers.Default) { delay(SETTLE_MS) } }
        waitForIdle()

        val bio = runBlocking { c.session.get(chat.skein.data.SyncKeys.AL_BIO) }
        assertTrue(
            countText(RESET_LINE) > 0,
            "the page the unlock returned to must show the reset line (al_bio=$bio, page=${countText("Unlock with fingerprint")}, " +
                "lock=${countText(LOCK_PROMPT)}, route=${c.route.value}, state=${c.lockState.value})",
        )
    }

    @Test
    fun `the real App lock page withholds the fingerprint rows until its re-probe lands`() = runComposeUiTest {
        fingerprintRowsWithheldWhileReprobing(decoy = false)
    }

    @Test
    fun `the decoy App lock page withholds the fingerprint rows until its re-probe lands`() = runComposeUiTest {
        fingerprintRowsWithheldWhileReprobing(decoy = true)
    }

    private fun ComposeUiTest.fingerprintRowsWithheldWhileReprobing(decoy: Boolean) {
        val (c, platform) = realSession()
        runBlocking {
            c.appLock.enableFingerprint(chat.skein.data.AppLockSlot.Real)
            if (decoy) {
                c.relock()
                c.unlock(SECOND_PIN)
            }
        }
        awaitLock(c, if (decoy) LockState.Decoy else LockState.Real)
        val vm = AppLockViewModel(c)
        val owner = HandLifecycle()
        runOnIdle { owner.registry.currentState = androidx.lifecycle.Lifecycle.State.RESUMED }
        setContent {
            CompositionLocalProvider(androidx.lifecycle.compose.LocalLifecycleOwner provides owner) {
                AppLockScreen(vm, onBack = {})
            }
        }
        waitUntil(timeoutMillis = 10_000) { !vm.ui.value.busy && vm.ui.value.fingerprintTarget != null }
        assertTrue(countText(FINGERPRINT_ROW) > 0, "seed check: the fingerprint row is on the page")

        runOnIdle { owner.registry.currentState = androidx.lifecycle.Lifecycle.State.CREATED } // to the phone's Settings
        platform.appLockBiometric.invalidate() // a new finger enrolled there
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        platform.appLockBiometric.probeGate = gate // and a Keystore slow to answer
        val probes = platform.appLockBiometric.probeCalls
        runOnIdle { owner.registry.currentState = androidx.lifecycle.Lifecycle.State.RESUMED } // back
        waitUntil(timeoutMillis = 10_000) { platform.appLockBiometric.probeCalls > probes }
        waitForIdle()

        val session = if (decoy) "decoy" else "real"
        assertEquals(
            0,
            countText(FINGERPRINT_ROW) + countText(FINGERPRINT_OPENS),
            "$session: while the re-probe runs, no fingerprint row may show what was read before: ${vm.ui.value}",
        )

        gate.complete(Unit)
        waitUntil(timeoutMillis = 10_000) { countText(RESET_LINE) > 0 }
        assertTrue(countText(FINGERPRINT_ROW) > 0, "$session: the row is back once the re-read landed, now off")
        assertEquals(null, vm.ui.value.fingerprintTarget, "$session: and its switch reads off")
    }

    private fun lockedOverlay(): Pair<AppContainer, TestPlatform> = runBlocking {
        val platform = TestPlatform().also { it.handler = { respondError(HttpStatusCode.ServiceUnavailable) } }
        val c = AppContainer(platform).also { booted += it }
        c.session.save(token = "t", userId = ME, deviceId = "d1")
        c.appLock.set(REAL_PIN)
        c.boot()
        c to platform
    }

    /**
     * TalkBack announces a lockout once, as a duration — not "0:29", "0:28", … every second,
     * read as a time of day, for up to thirty minutes.
     */
    @Test
    fun `the lockout is announced once, not every second of its countdown`() = runComposeUiTest {
        val (c, platform) = lockedOverlay()
        runBlocking { repeat(5) { c.appLock.verify("000000") } }
        val vm = LockViewModel(c)
        setContent { AppLockOverlay(vm, interactive = true, foregrounded = true) }
        waitForIdle()
        runBlocking { withContext(Dispatchers.Default) { withTimeout(10_000) { vm.ui.first { it.lockedOutUntil != null } } } }
        waitForIdle()
        val live = SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)

        val before = liveText(live)
        platform.monotonicClock.advanceBy(1_000)
        mainClock.advanceTimeBy(1_000)
        waitForIdle()
        val after = liveText(live)

        assertTrue(before.isNotEmpty(), "seed check: the lockout is in a live region")
        assertEquals(before, after, "the announced text must not change with every tick")
        assertFalse(before.any { Regex("""\d:\d\d""").containsMatchIn(it) }, "a duration, never a clock time: $before")
    }

    private fun ComposeUiTest.liveText(live: SemanticsMatcher): List<String> =
        onAllNodes(live, useUnmergedTree = true).fetchSemanticsNodes().flatMap { node ->
            node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.map { it.text } +
                node.config.getOrElse(SemanticsProperties.ContentDescription) { emptyList() }
        }

    /** The PIN field is named for TalkBack, and the lock announces itself when it appears. */
    @Test
    fun `the lock screen's field is named and the screen announces itself`() = runComposeUiTest {
        val (c, _) = lockedOverlay()
        val vm = LockViewModel(c)
        setContent { AppLockOverlay(vm, interactive = true, foregrounded = true) }
        waitForIdle()

        val field = onAllNodes(hasSetTextAction(), useUnmergedTree = true).fetchSemanticsNodes().single()
        val names = field.config.getOrElse(SemanticsProperties.ContentDescription) { emptyList() }
        assertTrue(names.any { it == LOCK_PROMPT }, "the PIN field must be named: $names")
        val announced = onAllNodes(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading) or SemanticsMatcher.keyIsDefined(SemanticsProperties.PaneTitle),
            useUnmergedTree = true,
        ).fetchSemanticsNodes()
        assertTrue(announced.isNotEmpty(), "a heading or a pane title announces the lock")
    }

    private fun sourceRoot(): File {
        var dir: File? = File(System.getProperty("user.dir"))
        repeat(6) {
            val here = dir ?: return@repeat
            File(here, "src/commonMain/kotlin").takeIf { it.isDirectory }?.let { return it }
            File(here, "shared/src/commonMain/kotlin").takeIf { it.isDirectory }?.let { return it }
            dir = here.parentFile
        }
        error("could not find shared/src/commonMain/kotlin from ${System.getProperty("user.dir")}")
    }

    private companion object {
        const val ME = "me"
        const val CID = "conv-1"
        const val ROOT = "srv-root"
        const val REAL_BODY = "REAL-THREAD-BODY"
        const val REAL_PIN = "111111"
        const val SECOND_PIN = "222222"
        const val LOCK_PROMPT = "Enter your app lock PIN"
        const val DIALOG_ONLY_TEXT = "Enter it again"
        const val RESET_LINE = "The fingerprints saved on this phone changed"
        const val SAVE_A_FINGERPRINT = "Save a fingerprint in your phone settings"
        const val FINGERPRINT_ROW = "Unlock with fingerprint"
        const val FINGERPRINT_OPENS = "Fingerprint opens"
        const val SETTLE_MS = 500L
        const val FRAME_MS = 16L
        const val SETTLE_WINDOW_MS = 1_000L
    }
}
