package chat.skein.data

import chat.skein.AppContainer
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The one property the masked notification rests on.
 *
 * A push wakes a dead process: `SkeinMessagingService` loads the session, syncs and posts —
 * `AppContainer.boot()`, and with it [ChatLockRepository.load], never runs. The flow is
 * therefore still its empty initial value at exactly the moment the notifier decides what to
 * print, and an empty set there means print the sender and the message. This asserts the
 * difference between the two reads rather than trusting a comment to preserve it.
 */
class ChatLockStoreReadTest {

    @Test
    fun `the flow is empty before boot and the store is not`() = runTest {
        val container = AppContainer(TestPlatform())
        // What an earlier, booted process left behind when the user locked the chat.
        container.session.put(SyncKeys.CHAT_LOCKED_CIDS, "c1")

        // The woken process: no boot, so no load.
        assertFalse(container.chatLock.isLocked("c1"), "the flow cannot know a lock it never loaded")
        assertTrue(container.chatLock.isLockedInStore("c1"), "the store is what the notifier must ask")
        assertFalse(container.chatLock.isLockedInStore("c2"), "and only about the conversation it was asked")

        // Once boot does run the two agree, which is what makes the notifier's read a strictly
        // safer choice rather than a different source of truth.
        container.chatLock.load()
        assertTrue(container.chatLock.isLocked("c1"))
    }
}
