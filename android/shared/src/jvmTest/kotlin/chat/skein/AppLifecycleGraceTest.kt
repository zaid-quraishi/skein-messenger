package chat.skein

import chat.skein.platform.JvmPlatform
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The background-disconnect grace timer is a revocable intent. */
class AppLifecycleGraceTest {

    @Test
    fun `backgrounding arms the grace timer`() {
        val container = AppContainer(JvmPlatform())
        assertNull(container.pendingBackgroundDisconnect)

        container.onBackgrounded()

        val pending = assertNotNull(container.pendingBackgroundDisconnect)
        assertTrue(pending.isActive, "the grace timer must be pending, not already run")
    }

    @Test
    fun `foregrounding revokes a pending grace timer`() {
        val container = AppContainer(JvmPlatform())
        container.onBackgrounded()
        val armed = assertNotNull(container.pendingBackgroundDisconnect)

        container.onForegrounded()

        assertTrue(armed.isCancelled, "the armed timer must be cancelled, not left to fire")
        assertNull(container.pendingBackgroundDisconnect)
    }

    @Test
    fun `a repeated background replaces the timer rather than stacking a second`() {
        val container = AppContainer(JvmPlatform())
        container.onBackgrounded()
        val first = assertNotNull(container.pendingBackgroundDisconnect)

        container.onBackgrounded()

        val second = assertNotNull(container.pendingBackgroundDisconnect)
        assertNotSame(first, second)
        assertTrue(first.isCancelled, "the superseded timer must not survive to fire early")
        assertTrue(second.isActive)
    }

    @Test
    fun `foregrounding with nothing pending is a no-op`() {
        val container = AppContainer(JvmPlatform())

        container.onForegrounded()

        assertNull(container.pendingBackgroundDisconnect)
    }

    /**
     * The presence flag the conversation screen's read gate keys on. It flips at the lifecycle
     * edges themselves: false at ON_STOP immediately — the socket's 30 s grace is a
     * connection-churn courtesy, not evidence anyone is reading — and true again at ON_START,
     * which is the moment a message that arrived while backgrounded may be marked read.
     */
    @Test
    fun `presence follows the lifecycle edges, not the socket grace`() {
        val container = AppContainer(JvmPlatform())
        assertTrue(container.foregrounded.value, "an app starts in the foreground")

        container.onBackgrounded()
        assertTrue(!container.foregrounded.value, "presence ends at ON_STOP, before the grace expires")
        assertNotNull(container.pendingBackgroundDisconnect, "…while the socket still has its grace")

        container.onForegrounded()
        assertTrue(container.foregrounded.value)
        assertNull(container.pendingBackgroundDisconnect)
    }
}
