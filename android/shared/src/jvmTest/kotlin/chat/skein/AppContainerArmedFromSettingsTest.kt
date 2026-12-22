package chat.skein

import chat.skein.platform.TestPlatform
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class AppContainerArmedFromSettingsTest {

    private val booted = mutableListOf<AppContainer>()

    @AfterTest
    fun cancelBooted() = booted.forEach { it.appScope.cancel() }

    private fun container(): AppContainer = AppContainer(TestPlatform()).also { booted += it }

    @Test
    fun `armedFromSettings moves an unlocked session straight to Real`() = runTest {
        val c = container()
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        // The owner was already using the app with no lock — Off, the state every account
        // starts in — and just finished "Turn on" in Settings.
        c.appLock.set("111111")

        c.armedFromSettings()

        assertEquals(LockState.Real, c.lockState.value, "the owner is already in; arming must not demand the PIN a third time")
    }

    @Test
    fun `armedFromSettings seeds the relock-timeout cache from what the handset already had`() = runTest {
        val c = container()
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.appLock.setRelockTimeout("5m")
        c.appLock.set("111111")

        c.armedFromSettings()

        // Exercised indirectly: endTrustedExcursion's Immediately-only fast path is the one
        // consumer of the cache today, so a 5-minute cadence must not fire it.
        c.beginTrustedExcursion()
        c.onBackgrounded()
        c.endTrustedExcursion()
        assertEquals(LockState.Real, c.lockState.value, "a 5-minute cadence must not have relocked the excursion's own end")
    }

    @Test
    fun `turnedOffFromSettings drops a Real session straight to Off`() = runTest {
        val c = container()
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.appLock.set("111111")
        c.armedFromSettings()

        c.appLock.turnOff()
        c.turnedOffFromSettings()

        assertEquals(LockState.Off, c.lockState.value, "the owner just cleared the only PIN that could gate anything")
    }
}
