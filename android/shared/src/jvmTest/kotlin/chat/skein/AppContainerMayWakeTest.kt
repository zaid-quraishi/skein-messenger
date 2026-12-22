package chat.skein

import chat.skein.platform.TestPlatform
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AppContainerMayWakeTest {

    private val booted = mutableListOf<AppContainer>()

    @AfterTest
    fun cancelBooted() = booted.forEach { it.appScope.cancel() }

    private fun container(): AppContainer = AppContainer(TestPlatform()).also { booted += it }

    @Test
    fun `an ordinary signed-in account may wake`() = runTest {
        val c = container()
        c.session.save(token = "t", userId = "me", deviceId = "d1")

        assertTrue(c.mayWake())
    }

    @Test
    fun `a signed-out device may not wake`() = runTest {
        val c = container()

        assertFalse(c.mayWake())
    }

    @Test
    fun `a leftover consent_owed row from an older version does not stop a wake`() = runTest {
        val c = container()
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.session.put(PHASE26_OWED_ROW, "1")

        assertTrue(c.mayWake())
    }

    @Test
    fun `a leftover consent_owed row from an older version does not stop boot reaching the chat list`() = runTest {
        val c = container()
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.session.put(PHASE26_OWED_ROW, "1")

        c.boot()

        assertEquals(Route.ChatList, c.route.value)
    }

    private companion object {
        const val PHASE26_OWED_ROW = "consent_owed"
    }
}
