package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.LockState
import chat.skein.Route
import chat.skein.data.AppLockSlot
import chat.skein.data.AppLockVerifyResult
import chat.skein.platform.TestPlatform
import chat.skein.resources.Res
import chat.skein.resources.delete_account_failed
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.request.get
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class DecoySettingsTest {

    private val screens = TestScreens()
    private val booted = mutableListOf<AppContainer>()
    private val sent = ConcurrentLinkedQueue<String>()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        booted.forEach { it.appScope.cancel() }
        Dispatchers.resetMain()
    }

    private suspend fun decoy(): AppContainer {
        val platform = TestPlatform()
        platform.handler = { request ->
            sent += "${request.method.value} ${request.url.encodedPath}"
            if (request.method == HttpMethod.Delete && request.url.encodedPath.endsWith("/devices/d1")) {
                respond("", HttpStatusCode.NoContent)
            } else {
                respondError(HttpStatusCode.ServiceUnavailable)
            }
        }
        val c = AppContainer(platform).also { booted += it }
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.write.write {
            c.db.userQueries.upsertUser("me", "asha", "Asha", "https://cdn.example/me.jpg", null, 0L)
            c.db.userQueries.upsertUser("u2", "bilal", "Bilal", null, null, 0L)
            c.db.blockQueries.upsertBlock("u2", 1_000L) // the owner blocked Bilal in a real session
        }
        c.appLock.set("111111")
        c.appLock.setDecoy("222222")
        c.boot()
        assertIs<AppLockVerifyResult.Matched>(c.unlock("222222"))
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { c.lockState.first { it == LockState.Decoy } } }
        sent.clear()
        return c
    }

    private suspend fun <T> awaitValue(what: String, read: () -> T?): T = withContext(Dispatchers.Default) {
        withTimeout(10.seconds) {
            var value = read()
            while (value == null) {
                delay(5)
                value = read()
            }
            value
        } ?: error(what)
    }

    @Test
    fun `the blocked list is empty, as on a fresh install`() = runTest {
        val c = decoy()
        val vm = screens.open(SettingsViewModel(c))

        val blocked = withContext(Dispatchers.Default) { withTimeout(10.seconds) { vm.blocked.filterNotNull().first() } }

        assertEquals(emptyList(), blocked, "the real account's blocked contacts must not appear in the decoy")
    }

    @Test
    fun `a refused profile save fails like an offline one and never names what refused it`() = runTest {
        val c = decoy()
        val vm = screens.open(SettingsViewModel(c))

        vm.saveProfile("New name", "")
        val error = awaitValue("the save to fail") { vm.ui.value.error }

        listOf("decoy", "hidden", "duress", "refused").forEach { word ->
            assertFalse(error.contains(word, ignoreCase = true), "the error line must read as an ordinary connection failure: $error")
        }
        assertTrue(sent.none { it.contains("/me") && it.startsWith("PATCH") }, "and the write never left the device: $sent")
    }

    @Test
    fun `Linked devices shows this handset alone, seen just now`() = runTest {
        val c = decoy()

        val devices = c.devices.list()

        assertEquals(1, devices.size)
        assertEquals("d1", devices.single().id)
        assertTrue(devices.single().current)
        assertNotNull(devices.single().lastSeenAt, "the real list never says 'last seen unknown' for the handset drawing it")
        assertTrue(sent.none { it.endsWith("/devices") }, "no GET /devices: $sent")
    }

    @Test
    fun `Delete account is refused at the guard and reported with the row's ordinary failure`() = runTest {
        val c = decoy()
        val vm = screens.open(SettingsViewModel(c))

        vm.deleteAccount("asha")
        val error = awaitValue("the delete to fail") { vm.ui.value.deleteAccountError }

        assertEquals(Res.string.delete_account_failed, error)
        assertTrue(sent.none { it.startsWith("DELETE") && it.contains("/users/me") }, "nothing reached the server: $sent")
        assertTrue(c.session.peek() != null, "and the account is untouched")
    }

    @Test
    fun `Sign out runs the real sign-out, the revoke admitted and the session ended`() = runTest {
        val c = decoy()
        val vm = screens.open(SettingsViewModel(c))

        vm.signOut()
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { c.route.first { it == Route.Auth } } }

        assertTrue("DELETE /api/v1/devices/d1" in sent, "this device's own revoke must reach the server: $sent")
        assertEquals(null, c.session.peek())
        assertFalse(c.appLock.isArmed(), "a signed-out handset keeps no lock")
        assertEquals(LockState.Off, c.lockState.value)
    }

    @Test
    fun `the account's own avatar is admitted, another user's is not`() = runTest {
        val c = decoy()

        runCatching { c.http.get("https://cdn.example/me.jpg") }
        runCatching { c.http.get("https://cdn.example/someone-else.jpg") }

        assertTrue(sent.any { it == "GET /me.jpg" }, "the identity card draws the owner's own photo: $sent")
        assertTrue(sent.none { it == "GET /someone-else.jpg" }, "and nothing else: $sent")
    }

    @Test
    fun `the decoy page's shared lines are the real page's, for every handset state`() = runTest {
        val shared = setOf(AppLockRow.NotTwoStep, AppLockRow.Fingerprint, AppLockRow.FingerprintReset, AppLockRow.RecommendTwoStep)
        val sensors = listOf(
            chat.skein.platform.AppLockBiometricAvailability.Ready,
            chat.skein.platform.AppLockBiometricAvailability.NoneSaved,
            chat.skein.platform.AppLockBiometricAvailability.NoHardware,
        )
        for (sensor in sensors) {
            for (bio in listOf("off", "real", "decoy", "reset")) {
                for (twoStep in listOf(null, "1", "0")) {
                    val platform = TestPlatform().also { it.handler = { respondError(HttpStatusCode.ServiceUnavailable) } }
                    val c = AppContainer(platform).also { booted += it }
                    c.session.save(token = "t", userId = "me", deviceId = "d1")
                    c.appLock.set("111111")
                    c.appLock.setDecoy("222222")
                    when (bio) {
                        "real" -> c.appLock.enableFingerprint(AppLockSlot.Real)
                        "decoy" -> c.appLock.enableFingerprint(AppLockSlot.Decoy)
                        "reset" -> c.session.put(chat.skein.data.SyncKeys.AL_BIO, "reset")
                    }
                    twoStep?.let { c.session.put(chat.skein.data.SyncKeys.TWO_STEP_ARMED, it) }
                    platform.appLockBiometric.availability = sensor

                    c.chatListOrGate()
                    c.unlock("111111")
                    withContext(Dispatchers.Default) { withTimeout(10.seconds) { c.lockState.first { it == LockState.Real } } }
                    val real = pageOf(screens.open(AppLockViewModel(c)))

                    c.relock()
                    c.unlock("222222")
                    withContext(Dispatchers.Default) { withTimeout(10.seconds) { c.lockState.first { it == LockState.Decoy } } }
                    val decoy = pageOf(screens.open(AppLockViewModel(c)))

                    val case = "sensor=$sensor al_bio=$bio two_step=$twoStep"
                    assertEquals(appLockRows(real).filter { it in shared }, appLockRows(decoy).filter { it in shared }, case)
                    assertEquals(appLockFingerprintLine(real), appLockFingerprintLine(decoy), case)
                    assertEquals(real.fingerprintTarget != null, decoy.fingerprintTarget != null, "the switch's on/off: $case")
                }
            }
        }
    }

    private suspend fun pageOf(vm: AppLockViewModel): AppLockUi =
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { vm.ui.first { it.armed == true && !it.busy } } }

    @Test
    fun `the decoy's fingerprint row reads the handset's truth, and off there is off for the handset`() = runTest {
        for (bio in listOf(null, AppLockSlot.Real, AppLockSlot.Decoy)) {
            val c = decoy()
            bio?.let { c.appLock.enableFingerprint(it) }
            val vm = screens.open(AppLockViewModel(c))
            vm.refresh()
            val ui = pageOf(vm)
            assertEquals(bio != null, ui.fingerprintTarget != null, "on in the decoy exactly when a finger opens either session ($bio)")

            if (bio == null) continue
            vm.disableFingerprint("222222")
            withContext(Dispatchers.Default) { withTimeout(10.seconds) { vm.ui.first { it.fingerprintTarget == null && !it.busy } } }
            assertEquals(null, c.appLock.fingerprintTarget(), "turned off for the handset, whichever session it opened ($bio)")
        }
    }

    @Test
    fun `a decoy change that collides with the real PIN reports success and changes neither slot`() = runTest {
        val c = decoy()
        val before0 = c.session.get(chat.skein.data.SyncKeys.AL_HASH0)
        val before1 = c.session.get(chat.skein.data.SyncKeys.AL_HASH1)
        val vm = screens.open(AppLockViewModel(c))
        pageOf(vm)

        vm.changePin("222222", "111111")
        val ui = withContext(Dispatchers.Default) {
            withTimeout(10.seconds) {
                while (!vm.ui.value.busy) delay(1)
                vm.ui.first { !it.busy }
            }
        }

        assertEquals(null, ui.error, "reported exactly as any successful change is")
        assertEquals(before0, c.session.get(chat.skein.data.SyncKeys.AL_HASH0))
        assertEquals(before1, c.session.get(chat.skein.data.SyncKeys.AL_HASH1))
    }

    @Test
    fun `the hub is the real hub, Delete account last, and the card names the account`() = runTest {
        val c = decoy()
        val vm = screens.open(SettingsViewModel(c))

        assertEquals(HubRow.DeleteAccount, HubRow.entries.last())
        vm.refresh() // what the hub's screen does on every visit
        val ui = withContext(Dispatchers.Default) { withTimeout(10.seconds) { vm.ui.first { it.username != null } } }
        assertEquals("asha", ui.username)
        assertEquals("Asha", ui.displayName)
        assertEquals("https://cdn.example/me.jpg", ui.avatarUrl)
    }

    @Test
    fun `the decoy's Two-step PIN row shows the account's last known state`() = runTest {
        val c = decoy()
        c.session.put(chat.skein.data.SyncKeys.TWO_STEP_ARMED, "1")
        val vm = screens.open(SettingsViewModel(c))

        vm.refresh()
        val ui = withContext(Dispatchers.Default) { withTimeout(10.seconds) { vm.ui.first { !it.busy && it.username != null } } }

        assertEquals(true, ui.pinArmed, "the refused read falls back to the stored value")
    }

    @Test
    fun `the Privacy page's account controls reach no server`() = runTest {
        val c = decoy()
        val vm = screens.open(SettingsViewModel(c))

        vm.setReadReceipts(false)
        vm.setPresenceVisibility("nobody")
        vm.setPin("123456")
        withContext(Dispatchers.Default) { delay(SETTLE_MS) }

        assertEquals(emptyList(), sent.toList(), "no Privacy write left the device")
    }

    @Test
    fun `turning fingerprint unlock on from the decoy makes the finger open the decoy`() = runTest {
        val c = decoy()
        val vm = screens.open(AppLockViewModel(c))
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { vm.ui.first { it.armed == true && !it.busy } } }

        vm.enableFingerprint("222222", AppLockSlot.Decoy)
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { vm.ui.first { it.fingerprintTarget != null } } }

        assertEquals(AppLockSlot.Decoy, c.appLock.fingerprintTarget(), "a decoy session can never hand the real chats to a finger")
    }

    private companion object {
        const val SETTLE_MS = 500L
    }
}
