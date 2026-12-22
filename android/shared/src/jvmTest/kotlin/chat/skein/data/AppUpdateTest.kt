package chat.skein.data

import chat.skein.net.AndroidUpdate
import chat.skein.platform.UNKNOWN_BUILD_NUMBER
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The one decision in this product that can refuse to run an app already on somebody's phone.
 */
class AppUpdateTest {

    private val url = "https://skein.example/skein.apk"

    /** The dangerous direction. Zero is below every real floor; it must not be compared. */
    @Test
    fun `an install that cannot name its own build is never blocked`() {
        val strict = AndroidUpdate(minBuild = 500, latestBuild = 900, downloadUrl = url)

        assertEquals(UpdateState.Unknown, AppUpdate.decide(UNKNOWN_BUILD_NUMBER, strict))
        assertEquals(UpdateState.Unknown, AppUpdate.decide(0, strict))
        assertEquals(UpdateState.Unknown, AppUpdate.decide(-1, strict), "a negative is not evidence either")
    }

    @Test
    fun `a server that said nothing decides nothing`() {
        assertEquals(UpdateState.Unknown, AppUpdate.decide(12, null), "no block, no claim, no prompt")
        assertEquals(
            UpdateState.Unknown,
            AppUpdate.decide(12, AndroidUpdate()),
            "a block with every field unset is a deployment that has stated no policy",
        )
        assertEquals(
            UpdateState.Unknown,
            AppUpdate.decide(12, AndroidUpdate(downloadUrl = url)),
            "a URL alone is not a policy: nothing has said this build is behind anything",
        )
    }

    @Test
    fun `below the floor is blocked, and carries somewhere to go`() {
        val state = AppUpdate.decide(11, AndroidUpdate(minBuild = 12, downloadUrl = url))

        assertEquals(UpdateState.Blocked(url), state)
    }

    @Test
    fun `the floor itself is allowed, because it names the oldest build that still works`() {
        assertEquals(UpdateState.UpToDate, AppUpdate.decide(12, AndroidUpdate(minBuild = 12)))
        assertEquals(UpdateState.UpToDate, AppUpdate.decide(13, AndroidUpdate(minBuild = 12)))
    }

    @Test
    fun `behind the latest build is told, not stopped`() {
        val state = AppUpdate.decide(12, AndroidUpdate(minBuild = 10, latestBuild = 14, downloadUrl = url))

        assertEquals(UpdateState.Available(url, latestBuild = 14), state, "above the floor, so it keeps working")
    }

    /** A Play install is told to update with no URL, because Play is where it goes instead. */
    @Test
    fun `an update with nowhere stated is still an update`() {
        assertEquals(UpdateState.Available(null, latestBuild = 14), AppUpdate.decide(12, AndroidUpdate(latestBuild = 14)))
        assertEquals(UpdateState.Blocked(null), AppUpdate.decide(9, AndroidUpdate(minBuild = 10)))
    }

    @Test
    fun `blocking wins when a build is behind both numbers`() {
        val state = AppUpdate.decide(5, AndroidUpdate(minBuild = 10, latestBuild = 14, downloadUrl = url))

        assertEquals(UpdateState.Blocked(url), state, "the floor is the stronger claim and is checked first")
    }

    /**
     * `UpToDate` is a CLAIM and `Unknown` is the absence of one, which is why they are not one
     * value. A surface may say "you are up to date" only when something actually answered.
     */
    @Test
    fun `up to date and unknown are different answers`() {
        assertEquals(UpdateState.UpToDate, AppUpdate.decide(20, AndroidUpdate(latestBuild = 20)))
        assertEquals(UpdateState.Unknown, AppUpdate.decide(20, null))
    }
}
