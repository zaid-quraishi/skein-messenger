package chat.skein.data

import chat.skein.AppContainer
import chat.skein.platform.DeviceAuth
import chat.skein.platform.TestPlatform
import chat.skein.platform.UnavailableDeviceAuth
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Chat lock's whole client half: one key, one flow, one question. */
class ChatLockRepositoryTest {

    /**
     * The device credential, scripted. [answer] is the whole of what the real prompt returns —
     * a dismissal, a wrong fingerprint, a hardware error and an unenrolled phone are one
     * answer to the caller — and [asked] is what makes the never-cached rule observable at
     * all: an unlock that outlived its visit would show up here as a prompt that never came.
     */
    private class FakeDeviceAuth(override val available: Boolean = true, var answer: Boolean = true) : DeviceAuth {
        var asked: Int = 0

        override suspend fun authenticate(): Boolean {
            asked += 1
            return answer
        }
    }

    private fun container() = AppContainer(TestPlatform())

    private suspend fun AppContainer.stored(): String? = session.get(SyncKeys.CHAT_LOCKED_CIDS)

    // --- load ------------------------------------------------------------------

    /**
     * The CSV is read at boot and is the only input this feature has. It is parsed defensively
     * for one reason: the value is a hand-writable row in a key/value table with no CHECK
     * behind it, and a lock set that fails to parse would silently un-hide every conversation
     * the user hid.
     */
    @Test
    fun `load parses the stored CSV, tolerating spacing and empty fields`() = runTest {
        val c = container()
        c.session.put(SyncKeys.CHAT_LOCKED_CIDS, " 7,3 ,,11,")

        val repo = ChatLockRepository(c.session, FakeDeviceAuth())
        repo.load()

        assertEquals(setOf("7", "3", "11"), repo.locked.value)
        assertTrue(repo.isLocked("3"))
        assertFalse(repo.isLocked("4"), "a conversation nobody locked is not locked")
    }

    @Test
    fun `an absent key loads as no locks at all`() = runTest {
        val c = container()
        val repo = ChatLockRepository(c.session, FakeDeviceAuth())
        repo.load()

        assertEquals(emptySet(), repo.locked.value)
    }

    /**
     * The boot tail loads the set after the chat list is up, and suspends inside the prune. A
     * chat locked meanwhile was dropped from the set by the older one the load then published:
     * shown in the ordinary list until the next start, which a loaded CI machine hit as a
     * missing row.
     */
    @Test
    fun `a chat locked while the set is loading stays locked`() = runTest {
        val c = container()
        c.session.put(SyncKeys.CHAT_LOCKED_CIDS, "3")
        val repo = ChatLockRepository(c.session, FakeDeviceAuth())
        val pruning = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()

        val loading = launch {
            repo.load { ids ->
                pruning.complete(Unit)
                resume.await()
                ids
            }
        }
        pruning.await()
        val locking = launch { assertTrue(repo.setLocked("7", locked = true)) }
        runCurrent()
        resume.complete(Unit)
        loading.join()
        locking.join()

        assertEquals(setOf("3", "7"), repo.locked.value)
        assertEquals("3,7", c.stored(), "and the store agrees")
    }

    /**
     * A refused prompt changes nothing, in both directions.
     *
     * Locking is gated for the reason the class docblock gives and it is the less obvious
     * half: someone holding an unattended phone must not be able to lock a chat its owner then
     * cannot open. The unlock half is the obvious one, and a feature that skipped it would be
     * ornamental.
     */
    @Test
    fun `a refused authentication leaves the set and the stored key untouched`() = runTest {
        val c = container()
        val auth = FakeDeviceAuth(answer = false)
        val repo = ChatLockRepository(c.session, auth)
        repo.load()

        assertFalse(repo.setLocked("7", true), "false is a dismissal, not an error to report")
        assertEquals(emptySet(), repo.locked.value)
        assertNull(c.stored(), "a refusal must not write the key it was refused permission to write")
        assertEquals(1, auth.asked, "the proof is asked for BEFORE the set is touched")

        auth.answer = true
        assertTrue(repo.setLocked("7", true))
        auth.answer = false

        assertFalse(repo.setLocked("7", false))
        assertTrue(repo.isLocked("7"), "an unlock nobody proved leaves the lock standing")
        assertEquals("7", c.stored())
    }

    /**
     * Every visit asks again. There is no unlocked-until timestamp to expire and no session
     * token to leak, so the only way this can regress is by someone adding one — at which
     * point the prompt count stops matching the call count and this goes red.
     */
    @Test
    fun `the unlock is never cached, so each entry asks again`() = runTest {
        val c = container()
        val auth = FakeDeviceAuth()
        val repo = ChatLockRepository(c.session, auth)

        repeat(3) { assertTrue(repo.authenticate()) }

        assertEquals(3, auth.asked)
    }

    // --- persistence -----------------------------------------------------------

    /**
     * The round trip a second process launch actually makes: lock, then read the set back
     * through a fresh repository over the same store, which is all a restart is.
     */
    @Test
    fun `a lock survives into the next launch and an unlock is gone from it`() = runTest {
        val c = container()
        val repo = ChatLockRepository(c.session, FakeDeviceAuth())
        repo.load()

        assertTrue(repo.setLocked("7", true))
        assertEquals(setOf("7"), repo.locked.value)
        assertEquals("7", c.stored())

        val relaunched = ChatLockRepository(c.session, FakeDeviceAuth())
        relaunched.load()
        assertEquals(setOf("7"), relaunched.locked.value)

        assertTrue(relaunched.setLocked("7", false))
        assertEquals(emptySet(), relaunched.locked.value)
    }

    /**
     * One set is always one string, whatever order the locks were placed in — which is what
     * the `sorted()` is for. Without it the same set writes different bytes on two devices and
     * every read has to normalise before it can compare.
     *
     * The order is lexicographic because conversation ids are strings here as everywhere else
     * in this client, so `"11"` precedes `"2"`. Nothing renders this value, so that is a
     * stability property rather than an ordering one.
     */
    @Test
    fun `the set is stored as a sorted CSV, so insertion order cannot change the bytes`() = runTest {
        val c = container()
        val repo = ChatLockRepository(c.session, FakeDeviceAuth())
        repo.load()

        repo.setLocked("9", true)
        repo.setLocked("11", true)
        repo.setLocked("2", true)
        assertEquals("11,2,9", c.stored())

        val other = container()
        val reversed = ChatLockRepository(other.session, FakeDeviceAuth())
        reversed.load()
        reversed.setLocked("2", true)
        reversed.setLocked("11", true)
        reversed.setLocked("9", true)
        assertEquals(c.stored(), other.stored(), "the same set, placed in the opposite order, is the same string")
    }

    /**
     * The last unlock REMOVES the key rather than storing `""`.
     *
     * Not because the empty string would reload wrongly — `parse` filters it to the empty set
     * either way — but because absent is how "nothing here" is spelled in this table (see
     * [SessionStore.remove]), and a key left behind is a row asserting a feature the user has
     * just turned entirely off.
     */
    @Test
    fun `the last unlock removes the key rather than storing an empty string`() = runTest {
        val c = container()
        val repo = ChatLockRepository(c.session, FakeDeviceAuth())
        repo.load()

        repo.setLocked("7", true)
        repo.setLocked("3", true)
        assertEquals("3,7", c.stored())

        repo.setLocked("7", false)
        assertEquals("3", c.stored(), "one lock left is still a key")

        repo.setLocked("3", false)
        assertNull(c.stored(), "the last one takes the key with it")

        val relaunched = ChatLockRepository(c.session, FakeDeviceAuth())
        relaunched.load()
        assertEquals(emptySet(), relaunched.locked.value)
    }

    // --- the platform seam -----------------------------------------------------

    /**
     * [ChatLockRepository.available] is a pass-through, and it is asked before the affordance
     * is offered rather than after it is tapped: "no credential enrolled" is a state the user
     * can fix, so the row renders disabled with a hint instead of vanishing.
     */
    @Test
    fun `available mirrors the platform`() = runTest {
        val c = container()

        assertTrue(ChatLockRepository(c.session, FakeDeviceAuth(available = true)).available)
        assertFalse(ChatLockRepository(c.session, FakeDeviceAuth(available = false)).available)
    }

    /**
     * The [chat.skein.platform.Platform] default, and the path this whole test class runs on:
     * a platform that wires no [DeviceAuth] answers "this device cannot authenticate", which
     * is a real answer rather than a gap. Every JVM target takes it, as does a handset with no
     * enrolled credential.
     *
     * Asserted through the container's own repository as well as the object itself, because
     * what matters is not that the default exists but that a lock cannot be placed on a device
     * that could never lift it.
     */
    @Test
    fun `the platform default cannot authenticate, so no lock can be placed over it`() = runTest {
        assertFalse(UnavailableDeviceAuth.available)
        assertFalse(UnavailableDeviceAuth.authenticate())

        val c = container()
        val repo = c.chatLock
        repo.load()

        assertFalse(repo.available)
        assertFalse(repo.authenticate())
        assertFalse(repo.setLocked("7", true))
        assertEquals(emptySet(), repo.locked.value)
        assertNull(c.stored())
    }
}
