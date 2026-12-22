package chat.skein.data

import chat.skein.LockState
import chat.skein.net.AndroidUpdate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UpdatePromptTest {

    private val url = "https://example.com/skein-12.apk"
    private val v12 = UpdateState.Available(url, latestBuild = 12)

    @Test
    fun `decide names the latest build`() {
        assertEquals(v12, AppUpdate.decide(11, AndroidUpdate(latestBuild = 12, downloadUrl = url)))
    }

    @Test
    fun `it prompts once per build`() {
        assertTrue(prompt(v12, promptedBuild = null))
        assertFalse(prompt(v12, promptedBuild = 12), "Update or Not now recorded this build")
    }

    @Test
    fun `a higher build prompts again`() {
        assertTrue(prompt(UpdateState.Available(url, latestBuild = 13), promptedBuild = 12))
    }

    @Test
    fun `it never prompts on Play, without an address, locked, in a decoy, or during a call`() {
        assertFalse(prompt(v12, viaPlay = true), "Play shows its own dialog")
        assertFalse(prompt(UpdateState.Available(null, latestBuild = 12)), "nowhere to send the user")
        assertFalse(prompt(v12, lock = LockState.Locked), "never over the lock screen")
        assertFalse(prompt(v12, lock = LockState.Decoy), "never in a decoy session")
        assertFalse(prompt(v12, callActive = true), "an AlertDialog would draw over the call")
        assertTrue(prompt(v12, lock = LockState.Real), "an unlocked session is fine")
    }

    @Test
    fun `the update is startable only through Play or with a download address`() {
        assertTrue(AppUpdate.updateStartable(v12, viaPlay = false), "a direct install with an address")
        assertFalse(AppUpdate.updateStartable(UpdateState.Available(null, latestBuild = 12), viaPlay = false), "nowhere to send it")
        assertTrue(AppUpdate.updateStartable(UpdateState.Available(null, latestBuild = 12), viaPlay = true), "Play needs no address")
        assertFalse(AppUpdate.updateStartable(UpdateState.UpToDate, viaPlay = true), "nothing to start")
    }

    @Test
    fun `nothing but Available prompts`() {
        assertFalse(prompt(UpdateState.Unknown))
        assertFalse(prompt(UpdateState.UpToDate))
        assertFalse(prompt(UpdateState.Blocked(url)), "the blocking overlay owns that case")
    }

    private fun prompt(
        state: UpdateState,
        promptedBuild: Long? = null,
        viaPlay: Boolean = false,
        lock: LockState = LockState.Off,
        callActive: Boolean = false,
    ) = AppUpdate.shouldPrompt(state, promptedBuild, viaPlay, lock, callActive)
}
