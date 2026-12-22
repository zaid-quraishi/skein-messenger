package chat.skein.ui

import chat.skein.LockState
import chat.skein.Route
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppLockRouteWiringTest {

    private val chatList = "chat.skein.ui.ChatListRoute"
    private val decoy = "chat.skein.ui.DecoyRoute/{session}"
    private val live = Route.Decoy("s1")
    private val auth = "chat.skein.ui.AuthRoute"
    private val welcome = "chat.skein.ui.WelcomeRoute"

    @Test
    fun `signing out of the decoy's Settings leaves no decoy under the sign-in screen`() {
        // [Decoy, Settings] + Route.Auth: the old `here`-based helper popped to ChatListRoute,
        // which is not on a decoy stack — a silent no-op, and Back walked into the decoy.
        assertEquals(AuthRoute, sessionTarget(Route.Auth, root = decoy))
    }

    @Test
    fun `a real unlock over a decoy stack replaces it with the chat list`() {
        assertEquals(ChatListRoute, sessionTarget(Route.ChatList, root = decoy))
    }

    @Test
    fun `a decoy unlock over a real conversation replaces the stack with the decoy`() {
        assertEquals(DecoyRoute("s1"), sessionTarget(live, root = chatList))
    }

    @Test
    fun `a real unlock over the real stack keeps it, so the owner returns where they were`() {
        assertNull(sessionTarget(Route.ChatList, root = chatList))
    }

    @Test
    fun `the gates still hand over to the chat list, and the lock itself never navigates`() {
        assertEquals(ChatListRoute, sessionTarget(Route.ChatList, root = auth))
        assertEquals(ChatListRoute, sessionTarget(Route.ChatList, root = welcome))
        assertNull(sessionTarget(Route.Locked, root = chatList), "the lock is an overlay, not a destination")
        assertNull(sessionTarget(Route.Loading, root = chatList))
        assertNull(
            sessionTarget(live, root = decoy, rootSession = "s1"),
            "this decoy session's own stack is kept (a rotation must not reset it)",
        )
    }

    @Test
    fun `the overlay predicate is true for every mismatched pair`() {
        assertTrue(lockCoverShown(live, LockState.Decoy, root = chatList, armedHint = true))
        assertTrue(lockCoverShown(Route.ChatList, LockState.Real, root = decoy, armedHint = true))
        assertFalse(lockCoverShown(live, LockState.Decoy, root = decoy, armedHint = true, rootSession = "s1"))
        assertFalse(lockCoverShown(Route.ChatList, LockState.Real, root = chatList, armedHint = true))
        assertTrue(lockCoverShown(Route.Locked, LockState.Locked, root = chatList, armedHint = true))
    }

    /**
     * A relock sets the state before the route, and a relock from a background timer runs off
     * the main thread, so a frame can see `Locked` with the route still on the session's own
     * screen. That frame is covered.
     */
    @Test
    fun `the cover is up the moment the state is Locked, before the route follows`() {
        assertTrue(lockCoverShown(Route.ChatList, LockState.Locked, chatList, armedHint = false))
        assertTrue(lockCoverShown(live, LockState.Locked, decoy, armedHint = false, rootSession = "s1"))
        assertFalse(lockCoverShown(Route.Auth, LockState.Locked, auth, armedHint = false), "a 401 under the lock shows sign-in")
    }

    @Test
    fun `an account with no lock never sees the cover, on any route`() {
        assertFalse(lockCoverShown(Route.ChatList, LockState.Off, root = auth, armedHint = false), "sign-in hands over unchanged")
        assertFalse(lockCoverShown(Route.ChatList, LockState.Off, root = chatList, armedHint = false))
        assertFalse(lockCoverShown(Route.Loading, LockState.Off, root = chatList, armedHint = false), "the splash is not held either")
        assertFalse(
            lockCoverShown(Route.Auth, LockState.Locked, root = auth, armedHint = true),
            "a 401 while locked shows the sign-in screen",
        )
    }

    @Test
    fun `an armed install is covered while boot has not decided`() {
        assertTrue(lockCoverShown(Route.Loading, LockState.Off, root = chatList, armedHint = true))
    }

    @Test
    fun `a restored real conversation under the lock is covered, and a decoy unlock replaces it before the cover lifts`() {
        assertTrue(lockCoverShown(Route.Locked, LockState.Locked, root = chatList, armedHint = true))
        // The decoy PIN: the route is Decoy but the restored real stack is still there.
        assertTrue(lockCoverShown(live, LockState.Decoy, root = chatList, armedHint = true), "covered until replaced")
        assertEquals(DecoyRoute("s1"), sessionTarget(live, root = chatList))
        // After the replacement the stack's root is the decoy's, and only now does the cover
        // lift.
        assertFalse(lockCoverShown(live, LockState.Decoy, root = decoy, armedHint = true, rootSession = "s1"))
    }

    @Test
    fun `a restored conversation is kept on a real unlock, and a restored decoy stack is not`() {
        assertNull(sessionTarget(Route.ChatList, root = chatList), "the owner returns to the conversation")
        assertEquals(ChatListRoute, sessionTarget(Route.ChatList, root = decoy), "[Decoy, Settings] + real -> [ChatList]")
    }

    @Test
    fun `the lock over a sign-in or introduction stack replaces it with the chat list`() {
        assertEquals(ChatListRoute, sessionTarget(Route.Locked, root = auth))
        assertEquals(ChatListRoute, sessionTarget(Route.Locked, root = welcome))
        assertNull(sessionTarget(Route.Locked, root = chatList), "a real stack is kept under the lock")
        assertNull(sessionTarget(Route.Locked, root = decoy))
    }

    @Test
    fun `each decoy session gets its own stack, and only a recreation keeps it`() = kotlinx.coroutines.test.runTest {
        val c = chat.skein.AppContainer(chat.skein.platform.TestPlatform())
        try {
            c.session.save(token = "t", userId = "me", deviceId = "d1")
            c.appLock.set("111111")
            c.appLock.setDecoy("222222")
            c.chatListOrGate()
            c.unlock("222222")
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                kotlinx.coroutines.withTimeout(10_000) { c.route.first { it is Route.Decoy } }
            }
            val first = c.route.value

            c.relock()
            c.unlock("222222")
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                kotlinx.coroutines.withTimeout(10_000) { c.route.first { it is Route.Decoy } }
            }
            val second = c.route.value

            val firstSession = (first as Route.Decoy).session
            val secondSession = (second as Route.Decoy).session
            assertNotNull(
                sessionTarget(second, root = decoy, rootSession = firstSession),
                "a new decoy session must not inherit the last one's stack ($first → $second)",
            )
            assertNull(sessionTarget(second, root = decoy, rootSession = secondSession), "a recreation inside the same session keeps it")
            assertTrue(
                lockCoverShown(second, LockState.Decoy, decoy, armedHint = true, rootSession = firstSession),
                "covered until replaced",
            )
        } finally {
            c.appScope.cancel()
        }
    }

    @Test
    fun `stackMatches names the root each session owns`() {
        assertTrue(stackMatches(live, decoy, rootSession = "s1"))
        assertFalse(stackMatches(live, decoy, rootSession = "s0"), "an earlier decoy session's stack is not this one's")
        assertFalse(stackMatches(live, chatList))
        assertTrue(stackMatches(Route.ChatList, chatList))
        assertFalse(stackMatches(Route.ChatList, decoy))
        assertFalse(stackMatches(Route.ChatList, null), "no stack yet is not a match")
    }
}
