package chat.skein

import chat.skein.platform.Notifier
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class AppContainerNotifierClearTest {

    private class RecordingNotifier : Notifier {
        var clearAllCalls = 0
            private set

        override suspend fun postFor(conversationId: String) = Unit

        override suspend fun clear(conversationIds: Collection<String>) = Unit

        override fun clearAll() {
            clearAllCalls++
        }

        override fun enterConversation(conversationId: String): Any = Unit

        override fun leaveConversation(token: Any) = Unit
    }

    private val booted = mutableListOf<AppContainer>()

    @AfterTest
    fun cancelBooted() = booted.forEach { it.appScope.cancel() }

    private fun container(): AppContainer = AppContainer(TestPlatform()).also { booted += it }

    @Test
    fun `ending the session cancels every notification this app has posted`() = runTest {
        val c = container()
        val notifier = RecordingNotifier()
        c.notifier = notifier
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.boot()

        withContext(Dispatchers.Default) { c.session.endSession() }

        val sawIt = try {
            withTimeout(2_000) {
                while (notifier.clearAllCalls == 0) delay(10)
            }
            true
        } catch (e: TimeoutCancellationException) {
            false
        }

        assertEquals(true, sawIt, "endSession() never reached Notifier.clearAll() within 2s")
        assertEquals(1, notifier.clearAllCalls, "clearAll() must run exactly once per session end")
    }
}
