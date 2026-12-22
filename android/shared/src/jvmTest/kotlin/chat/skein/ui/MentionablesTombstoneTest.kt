package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

class MentionablesTombstoneTest {

    private val screens = TestScreens()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        Dispatchers.resetMain()
    }

    /**
     * [kotlinx.coroutines.flow.first] is itself a real collector, unlike reading `.value` on a
     * `stateIn(WhileSubscribed(...))` flow — which never starts its upstream at all without
     * one, and would time out silently regardless of the fix under test.
     */
    private suspend fun <T> awaitFirst(what: String, flow: kotlinx.coroutines.flow.StateFlow<List<T>>, matches: (T) -> Boolean): List<T> =
        withContext(Dispatchers.Default) {
            try {
                withTimeout(10_000) { flow.first { list -> list.any(matches) } }
            } catch (_: TimeoutCancellationException) {
                fail("timed out waiting for $what")
            }
        }

    @Test
    fun `a deleted DM peer is never offered as a mention candidate`() = runTest {
        val container = AppContainer(TestPlatform())
        container.write.write {
            container.db.conversationQueries.insertStubIfAbsent("conv1", "group")
            // A tombstone row: `upsertUser`'s sixth argument, `deleted = 1`.
            container.db.userQueries.upsertUser("peer", "", "", null, null, 1L)
            container.db.userQueries.upsertUser("asha", "asha", "Asha", null, null, 0L)
            container.db.userQueries.upsertUser("me", "me", "Me", null, null, 0L)
            container.db.participantQueries.upsertParticipant("conv1", "peer", "member", 0L, 0L, null, 0L, null)
            container.db.participantQueries.upsertParticipant("conv1", "asha", "member", 0L, 0L, null, 0L, null)
            container.db.participantQueries.upsertParticipant("conv1", "me", "member", 0L, 0L, null, 0L, null)
        }
        container.session.save(token = "t", userId = "me", deviceId = "d1")
        val vm = screens.open(ConversationViewModel(container, "conv1"))

        // "asha" is the readiness signal: once the roster flow has settled, she must be in the
        // list (an ordinary, live participant), which is what makes the "still empty" and "not
        // yet loaded" states distinguishable.
        val settled = awaitFirst("the roster to load", vm.mentionables) { it.first == "asha" }

        assertTrue(
            settled.none { it.first.isBlank() },
            "a deleted peer's blank username must not become an empty '@' candidate: $settled",
        )
    }
}
