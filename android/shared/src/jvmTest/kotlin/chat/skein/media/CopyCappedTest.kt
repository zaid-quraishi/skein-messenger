package chat.skein.media

import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CopyCappedTest {

    @Test
    fun `every byte under the cap is copied, and the result reports Complete`() = runTest {
        val bytes = ByteArray(50) { it.toByte() }
        val received = ByteArrayOutputStream()
        val result = copyCapped(ByteReadChannel(bytes), cap = 100) { buf, n -> received.write(buf, 0, n) }

        assertEquals(CappedCopy.Complete(50), result)
        assertContentEquals(bytes, received.toByteArray())
    }

    @Test
    fun `exactly the cap is still Complete, not OverCap`() = runTest {
        val bytes = ByteArray(100) { it.toByte() }
        val received = ByteArrayOutputStream()
        val result = copyCapped(ByteReadChannel(bytes), cap = 100) { buf, n -> received.write(buf, 0, n) }

        assertEquals(CappedCopy.Complete(100), result)
    }

    @Test
    fun `one byte past the cap stops the copy and reports OverCap with the over-cap count`() = runTest {
        val bytes = ByteArray(101) { it.toByte() }
        val received = ByteArrayOutputStream()
        val result = copyCapped(ByteReadChannel(bytes), cap = 100) { buf, n -> received.write(buf, 0, n) }

        val overCap = assertIs<CappedCopy.OverCap>(result)
        assertEquals(101L, overCap.bytes, "the stop is reported, not silently rounded to the cap")
    }

    @Test
    fun `an empty source copies nothing and is Complete`() = runTest {
        val received = ByteArrayOutputStream()
        val result = copyCapped(ByteReadChannel(ByteArray(0)), cap = 100) { buf, n -> received.write(buf, 0, n) }

        assertEquals(CappedCopy.Complete(0), result)
        assertTrue(received.toByteArray().isEmpty())
    }

    @Test
    fun `cancelling the surrounding coroutine propagates as a cancellation, not a result`() = runTest {
        // A ByteChannel with nothing written and not closed suspends `readAvailable` forever,
        // which is what gives the cancel below something to interrupt mid-copy.
        val source = ByteChannel()
        var caught: Throwable? = null
        val job: Job = launch {
            try {
                copyCapped(source, cap = 100) { _, _ -> }
            } catch (e: CancellationException) {
                caught = e
                throw e
            }
        }
        // Let the launched coroutine actually reach its suspending read before cancelling it —
        // `StandardTestDispatcher` queues rather than runs a `launch` eagerly, and cancelling
        // before it starts would skip the `try` block entirely and prove nothing.
        runCurrent()
        job.cancel()
        job.join()
        assertTrue(caught is CancellationException, "a stuck read must cancel, not hang or silently return")
    }
}
