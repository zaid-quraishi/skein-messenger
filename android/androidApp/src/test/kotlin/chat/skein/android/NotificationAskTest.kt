package chat.skein.android

import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Test

class NotificationAskTest {

    private val t = Build.VERSION_CODES.TIRAMISU

    @Test
    fun `asked only when not held, on a fresh start, from Android 13`() {
        assertEquals(true, shouldAskForNotifications(t, granted = false, recreated = false))
        assertEquals(false, shouldAskForNotifications(t, granted = true, recreated = false), "held: never asked")
        assertEquals(false, shouldAskForNotifications(t, granted = false, recreated = true), "a rotation or theme change asks nothing")
        assertEquals(false, shouldAskForNotifications(t - 1, granted = false, recreated = false), "below 13 there is nothing to ask")
    }

    private fun assertEquals(expected: Boolean, actual: Boolean, message: String) = org.junit.Assert.assertEquals(message, expected, actual)
}
