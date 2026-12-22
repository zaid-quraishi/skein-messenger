package chat.skein.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ThreadDayChipComposeTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()

    @AfterTest
    fun close() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
    }

    private val iso = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

    private fun ago(days: Long, seconds: Long = 0): String = iso.format(Instant.now().minus(Duration.ofDays(days)).minusSeconds(seconds))

    @Test
    fun `each day of a thread opens under its own chip`() = runComposeUiTest {
        val c = runBlocking {
            harness.container(
                listOf(
                    wire(1, body = "the plan", createdAt = ago(4)),
                    wire(2, body = "next day", parent = "srv-1", createdAt = ago(3)),
                    wire(3, body = "today one", parent = "srv-1", createdAt = ago(0, seconds = 2)),
                    wire(4, body = "today two", parent = "srv-1", createdAt = ago(0, seconds = 1)),
                ),
            )
        }
        val root = runBlocking {
            c.write.write {
                c.db.messageQueries.messagePage(HARNESS_CID, Long.MAX_VALUE, 10).executeAsList().first { it.body == "the plan" }.local_id
            }
        }
        val vm = screens.open(ThreadViewModel(c, HARNESS_CID, root))
        setContent { harness.Frame { ThreadScreen(vm, onBack = {}) } }
        waitUntil("the thread", 5_000) { vm.state.value.bubbles.size == 4 }
        waitForIdle()

        val chips = onAllNodes(hasTestTag(TranscriptTags.DAY_BREAK), useUnmergedTree = true).fetchSemanticsNodes().map { it.boundsInRoot }
        val bubbles = onAllNodes(hasTestTag(BubbleTags.BUBBLE), useUnmergedTree = true).fetchSemanticsNodes().map { it.boundsInRoot }
        assertEquals(3, chips.size, "one chip a day, today's two replies under one")
        assertEquals(4, bubbles.size)
        assertTrue(chips[0].bottom <= bubbles[0].top, "the root's day above the root")
        assertTrue(chips[1].top >= bubbles[0].bottom && chips[1].bottom <= bubbles[1].top, "the next day between the root and its reply")
        assertTrue(chips[2].top >= bubbles[1].bottom && chips[2].bottom <= bubbles[2].top, "today above today's first reply")
    }
}
