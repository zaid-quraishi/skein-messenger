package chat.skein

import chat.skein.platform.TestPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AppContainerTriggersTest {

    private val booted = mutableListOf<AppContainer>()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        booted.forEach { it.appScope.cancel() }
        Dispatchers.resetMain()
    }

    private fun container(): AppContainer {
        // The default handler refuses everything with 501 (`TestPlatform`'s own docblock).
        // `boot()` reaches for `/config`, the socket and a first sync and none of them is what
        // this test is about — every one of those calls is wrapped in `runCatching`
        // (`AppContainer.boot`'s own body), so a refused request never stops `boot()` short of
        // `observeTriggers()`, which is the one thing this test needs it to reach.
        val platform = TestPlatform()
        return AppContainer(platform).also { booted += it }
    }

    private fun AppContainer.triggerJobCount(): Int = appScope.coroutineContext[Job]!!.children.count()

    @Test
    fun `a second boot does not arm the trigger collectors twice`() = runTest {
        val c = container()
        c.session.save(token = "t", userId = "me", deviceId = "d1")

        c.boot()
        val afterFirst = c.triggerJobCount()

        c.boot()
        val afterSecond = c.triggerJobCount()

        // `<= afterFirst + 1`, not `==`: `socket.connect()` (boot()'s own step (d)) starts a
        // real reconnect-loop coroutine against `TestPlatform`'s refusing engine, and that
        // loop's own lifecycle — still negotiating, or already exited as fatal and about to be
        // relaunched by the second `connect()` call, `SkeinSocket`'s own `if (job?.isActive ==
        // true) return` guard — is a genuine race against real dispatchers, independent of
        // anything this test is about. One socket job's worth of churn is the most that source
        // can ever contribute between two measurements; the bug this fences produces a full
        // second copy of the four collectors — four more children, not one — so the two are not
        // confusable at this threshold.
        assertTrue(
            afterSecond <= afterFirst + 1,
            "a second boot() attached a second copy of the trigger collectors: " +
                "$afterFirst child jobs after the first boot, $afterSecond after the second",
        )
    }

    /**
     * The falsifying control: with no session, `boot()` returns at step (a) before
     * `observeTriggers()` is ever reached (`AppContainer.boot`'s own docblock), so this proves
     * the count above is measuring the collectors and not some fixed number of unrelated
     * background jobs every `AppContainer` happens to start.
     */
    @Test
    fun `a boot with no session reaches no trigger collectors at all`() = runTest {
        val c = container()

        c.boot()

        assertEquals(0, c.triggerJobCount(), "no session means boot() returns before observeTriggers(), so nothing should be armed")
    }
}
