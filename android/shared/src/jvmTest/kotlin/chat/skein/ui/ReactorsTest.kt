package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.net.WireReaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ReactorsTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
        Dispatchers.resetMain()
    }

    private suspend fun seeded(): AppContainer = harness.container(
        listOf(
            wire(
                1,
                body = "Tickets are booked",
                reactions = listOf(WireReaction(HARNESS_ME, "👍"), WireReaction("priya", "😍"), WireReaction("ghost", "😍")),
            ),
        ),
    ).also { it.db.userQueries.upsertUser("priya", "priya", "Priya", null, null, 0L) }

    @Test
    fun `three reactions give three reactors, the unknown one to resolve, and mine removes`() = runTest {
        val vm = screens.open(ConversationViewModel(seeded(), HARNESS_CID))
        withContext(Dispatchers.Default) {
            val collector = launch { vm.reactionsSheet.collect { } }
            try {
                vm.openReactions("srv-1")
                val sheet = await { vm.reactionsSheet.value?.takeIf { it.reactors.size == 3 } }
                val byId = sheet.reactors.associateBy { it.userId }
                assertEquals("Priya", byId.getValue("priya").name)
                assertEquals("😍", byId.getValue("ghost").emoji)
                assertNull(byId.getValue("ghost").name, "no profile yet")
                assertEquals(true, byId.getValue(HARNESS_ME).mine)
                assertEquals(HARNESS_ME, sheet.reactors.first().userId, "mine first")
                assertEquals(listOf("ghost"), sheet.unresolvedUserIds)

                vm.removeMyReaction()
                await { vm.reactionsSheet.value?.takeIf { s -> s.reactors.size == 2 && s.reactors.none { it.mine } } }
            } finally {
                collector.cancel()
            }
        }
    }

    private suspend fun <T : Any> await(pick: () -> T?): T = withTimeout(5_000) {
        var value = pick()
        while (value == null) {
            delay(20)
            value = pick()
        }
        value
    }
}
