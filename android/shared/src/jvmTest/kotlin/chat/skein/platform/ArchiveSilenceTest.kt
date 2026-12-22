package chat.skein.platform

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ArchiveSilenceTest {

    @Test
    fun `archived and not mentioned is suppressed`() {
        assertTrue(notificationSuppressed(mutedUntil = null, pausedUntil = null, now = NOW, archived = true))
    }

    @Test
    fun `archived and mentioned posts`() {
        assertFalse(notificationSuppressed(mutedUntil = null, pausedUntil = null, now = NOW, mentioned = true, archived = true))
    }

    @Test
    fun `a mention still does not pierce a pause, archived or not`() {
        assertTrue(
            notificationSuppressed(mutedUntil = null, pausedUntil = NOW + 1, now = NOW, mentioned = true, archived = true),
        )
    }

    @Test
    fun `not archived is unchanged`() {
        assertFalse(notificationSuppressed(mutedUntil = null, pausedUntil = null, now = NOW, archived = false))
    }

    private companion object {
        const val NOW = 1_700_000_000_000L
    }
}
