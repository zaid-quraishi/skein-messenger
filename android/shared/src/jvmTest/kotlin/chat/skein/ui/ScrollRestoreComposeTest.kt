package chat.skein.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

@OptIn(ExperimentalTestApi::class)
class ScrollRestoreComposeTest {

    @Test
    fun `scrolled up 15 rows, away to another route and back, the place is kept`() = runComposeUiTest {
        lateinit var nav: NavHostController
        var state: LazyListState? = null
        val rows = fixtureRows(total = 60, unread = 0)
        setContent {
            Themed {
                nav = rememberNavController()
                NavHost(nav, startDestination = "chat") {
                    composable("chat") {
                        Box(Modifier.size(360.dp, 640.dp)) {
                            val listState = rememberLazyListState()
                            state = listState
                            FixtureTranscript(rows, listState)
                        }
                    }
                    composable("viewer") { Text("viewer") }
                }
            }
        }
        waitForIdle()
        runBlocking { requireNotNull(state).scrollToItem(15) }
        waitForIdle()
        assertEquals(15, requireNotNull(state).firstVisibleItemIndex)

        runOnUiThread { nav.navigate("viewer") }
        waitForIdle()
        runOnUiThread { nav.popBackStack() }
        waitForIdle()

        assertEquals(15, requireNotNull(state).firstVisibleItemIndex, "the place is kept across the viewer")
    }

    @Test
    fun `a jump that was handled is not replayed on the way back from the viewer`() = runComposeUiTest {
        lateinit var nav: NavHostController
        var state: LazyListState? = null
        val rows = fixtureRows(total = 60, unread = 0)
        val jump = MutableStateFlow<JumpRequest?>(null)
        setContent {
            Themed {
                nav = rememberNavController()
                NavHost(nav, startDestination = "chat") {
                    composable("chat") {
                        Box(Modifier.size(360.dp, 640.dp)) {
                            val listState = rememberLazyListState()
                            state = listState
                            val request by jump.collectAsState()
                            FixtureTranscript(rows, listState, jump = request, onJumpHandled = jump.consume())
                        }
                    }
                    composable("viewer") { Text("viewer") }
                }
            }
        }
        waitForIdle()
        jump.value = JumpRequest(5, 1)
        mainClock.advanceTimeBy(FLASH_PAST_MS)
        waitForIdle()
        assertNotEquals(0, requireNotNull(state).firstVisibleItemIndex, "the jump moved the list")
        runBlocking { requireNotNull(state).scrollToItem(0) }
        waitForIdle()

        runOnUiThread { nav.navigate("viewer") }
        waitForIdle()
        runOnUiThread { nav.popBackStack() }
        mainClock.advanceTimeBy(FLASH_PAST_MS)
        waitForIdle()
        assertEquals(0, requireNotNull(state).firstVisibleItemIndex, "the handled jump was not replayed")

        jump.value = JumpRequest(5, 2)
        mainClock.advanceTimeBy(FLASH_PAST_MS)
        waitForIdle()
        assertNotEquals(0, requireNotNull(state).firstVisibleItemIndex, "a new tap on the same target jumps again")
    }

    @Test
    fun `after process death the new screen's first jump still jumps`() = runComposeUiTest {
        var state: LazyListState? = null
        val rows = fixtureRows(total = 60, unread = 0)
        var jump = MutableStateFlow<JumpRequest?>(null)
        var registry by mutableStateOf(SaveableStateRegistry(null) { true })
        var shown by mutableStateOf(true)
        setContent {
            Themed {
                if (shown) {
                    CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                        Box(Modifier.size(360.dp, 640.dp)) {
                            val listState = rememberLazyListState()
                            state = listState
                            val request by jump.collectAsState()
                            FixtureTranscript(rows, listState, jump = request, onJumpHandled = jump.consume())
                        }
                    }
                }
            }
        }
        waitForIdle()
        jump.value = JumpRequest(30, 1)
        mainClock.advanceTimeBy(FLASH_PAST_MS)
        jump.value = JumpRequest(30, 2)
        mainClock.advanceTimeBy(FLASH_PAST_MS)
        waitForIdle()
        runBlocking { requireNotNull(state).scrollToItem(0) }
        waitForIdle()

        // The process dies with the state saved; a new ViewModel, with no request, restores
        // it.
        val saved = registry.performSave()
        shown = false
        waitForIdle()
        jump = MutableStateFlow(null)
        registry = SaveableStateRegistry(saved) { true }
        shown = true
        waitForIdle()
        assertEquals(0, requireNotNull(state).firstVisibleItemIndex, "restored where it was")

        jump.value = JumpRequest(30, 1)
        mainClock.advanceTimeBy(FLASH_PAST_MS)
        waitForIdle()
        assertNotEquals(0, requireNotNull(state).firstVisibleItemIndex, "the new screen's first jump jumps")
    }

    @Test
    fun `a jump is not replayed when the app lock uncovers the chat`() = runComposeUiTest {
        var state: LazyListState? = null
        val rows = fixtureRows(total = 60, unread = 0)
        val jump = MutableStateFlow<JumpRequest?>(null)
        var covered by mutableStateOf(false)
        setContent {
            Themed {
                val nav = rememberNavController()
                NavHost(nav, startDestination = "chat") {
                    composable("chat") {
                        if (!covered) {
                            Box(Modifier.size(360.dp, 640.dp)) {
                                val listState = rememberLazyListState()
                                state = listState
                                val request by jump.collectAsState()
                                FixtureTranscript(rows, listState, jump = request, onJumpHandled = jump.consume())
                            }
                        }
                    }
                }
            }
        }
        waitForIdle()
        jump.value = JumpRequest(30, 1)
        mainClock.advanceTimeBy(FLASH_PAST_MS)
        waitForIdle()
        assertNotEquals(0, requireNotNull(state).firstVisibleItemIndex, "the jump moved the list")
        runBlocking { requireNotNull(state).scrollToItem(0) }
        waitForIdle()

        covered = true
        waitForIdle()
        covered = false
        mainClock.advanceTimeBy(FLASH_PAST_MS)
        waitForIdle()
        assertEquals(0, requireNotNull(state).firstVisibleItemIndex, "the unlock replayed nothing")
    }

    /** The ViewModel's side of a jump: the request goes once it is carried out. */
    private fun MutableStateFlow<JumpRequest?>.consume(): (Long) -> Unit = { nonce -> update { if (it?.nonce == nonce) null else it } }

    private companion object {
        const val FLASH_PAST_MS = 2_000L
    }
}
