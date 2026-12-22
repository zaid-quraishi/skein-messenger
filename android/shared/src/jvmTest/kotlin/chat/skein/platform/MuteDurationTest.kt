package chat.skein.platform

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MuteDurationTest {

    @Test
    fun `the three choices end where people expect`() {
        assertEquals(NOW + 8L * 60 * 60 * 1000, muteUntil(MuteChoice.EightHours, NOW))
        assertEquals(NOW + 7L * 24 * 60 * 60 * 1000, muteUntil(MuteChoice.OneWeek, NOW))
        assertEquals(FAR_FUTURE, muteUntil(MuteChoice.Always, NOW))
        assertEquals(4_102_444_800_000L, FAR_FUTURE, "2100-01-01, the server's own 'always'")
    }

    @Test
    fun `an expired mute reads as unmuted`() {
        assertTrue(isMuted(mutedUntil = NOW + 1, now = NOW))
        assertFalse(isMuted(mutedUntil = NOW, now = NOW), "the instant it ends, it is over")
        assertFalse(isMuted(mutedUntil = NOW - 1, now = NOW))
        assertFalse(isMuted(mutedUntil = null, now = NOW))
    }

    private companion object {
        const val NOW = 1_700_000_000_000L
    }
}
