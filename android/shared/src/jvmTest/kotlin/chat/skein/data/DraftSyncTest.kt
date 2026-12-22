package chat.skein.data

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class DraftSyncTest {

    private data class Case(
        val name: String,
        val served: String?,
        val servedAt: Long?,
        val localAt: Long?,
        val localSynced: Boolean,
        val focused: Boolean,
        val expected: DraftSync.Decision,
    )

    @Test
    fun `the apply rule, every arm of it`() {
        assertEquals(CASE_CENSUS, CASES.size, "grow the census with the table, or the matrix stops being one")

        CASES.forEach { c ->
            assertEquals(c.expected, DraftSync.decide(c.served, c.servedAt, c.localAt, c.localSynced, c.focused), c.name)
        }
    }

    /**
     * The sequence the clear rule exists for, walked rather than tabulated, because no single
     * decision shows it: a draft the server never received is not one the server's silence may
     * delete.
     */
    @Test
    fun `silence cannot delete a draft the server has never been told about, and can delete one it has`() {
        assertEquals(
            DraftSync.Decision.Keep,
            DraftSync.decide(served = null, servedAt = null, localAt = 1_700L, localSynced = false, focused = false),
            "a stamped but never-pushed draft is not one the server's silence may delete",
        )
        assertEquals(
            DraftSync.Decision.Clear,
            DraftSync.decide(served = null, servedAt = null, localAt = 1_700L, localSynced = true, focused = false),
            "once the server has been told, its silence about this row is the send that cleared it",
        )
    }

    @Test
    fun `the local save lands at half a second and the PUT at a second and a half`() = runTest {
        val log = mutableListOf<String>()
        val job = launch {
            DraftSync.afterKeystroke(save = { log += "save@$currentTime" }, push = { log += "push@$currentTime" })
        }

        advanceTimeBy(DraftSync.SAVE_QUIET_MS)
        runCurrent()
        assertEquals(listOf("save@500"), log, "the row is written on the composer's own debounce, unchanged")

        advanceTimeBy(DraftSync.PUT_QUIET_MS - DraftSync.SAVE_QUIET_MS)
        runCurrent()
        assertEquals(listOf("save@500", "push@1500"), log)
        job.join()
    }

    @Test
    fun `a keystroke inside the first window cancels both`() = runTest {
        val log = mutableListOf<String>()
        val job = launch { DraftSync.afterKeystroke(save = { log += "save" }, push = { log += "push" }) }

        advanceTimeBy(DraftSync.SAVE_QUIET_MS - 1)
        runCurrent()
        job.cancel()
        advanceTimeBy(DraftSync.PUT_QUIET_MS)
        runCurrent()

        assertEquals(emptyList<String>(), log, "the next keystroke re-arms both waits; neither half runs on stale text")
    }

    @Test
    fun `a keystroke between the two windows cancels only the PUT`() = runTest {
        val log = mutableListOf<String>()
        val job = launch { DraftSync.afterKeystroke(save = { log += "save" }, push = { log += "push" }) }

        advanceTimeBy(DraftSync.PUT_QUIET_MS - 1)
        runCurrent()
        job.cancel()
        advanceTimeBy(DraftSync.PUT_QUIET_MS)
        runCurrent()

        // The local write has already happened and is not undone — it is the user's text on
        // the user's own device. What cancellation buys is that the request carrying the
        // SUPERSEDED text is never made, rather than made and then raced by the next one.
        assertEquals(listOf("save"), log)
    }

    private companion object {
        val CASES = listOf(
            Case(
                "a draft for a row this device has never stamped one on is taken",
                served = "half a thought",
                servedAt = 1_000L,
                localAt = null,
                localSynced = false,
                focused = false,
                expected = DraftSync.Decision.Apply("half a thought", 1_000L),
            ),
            Case(
                "a newer stamp wins — the other handset typed later",
                served = "and then some",
                servedAt = 1_001L,
                localAt = 1_000L,
                localSynced = true,
                focused = false,
                expected = DraftSync.Decision.Apply("and then some", 1_001L),
            ),
            Case(
                "an older stamp loses — a redelivered delta cannot undo the newer text",
                served = "stale",
                servedAt = 999L,
                localAt = 1_000L,
                localSynced = true,
                focused = false,
                expected = DraftSync.Decision.Keep,
            ),
            Case(
                "an EQUAL stamp is a refusal, which is this device's own draft coming back",
                served = "half a thought",
                servedAt = 1_000L,
                localAt = 1_000L,
                localSynced = true,
                focused = false,
                expected = DraftSync.Decision.Keep,
            ),
            Case(
                "a draft with no stamp cannot be shown to be newer, so it is not applied",
                served = "from nowhere",
                servedAt = null,
                localAt = 1_000L,
                localSynced = true,
                focused = false,
                expected = DraftSync.Decision.Keep,
            ),
            Case(
                "and not on a never-stamped row either — a malformed payload is no licence to overwrite",
                served = "from nowhere",
                servedAt = null,
                localAt = null,
                localSynced = false,
                focused = false,
                expected = DraftSync.Decision.Keep,
            ),
            Case(
                "no draft, for a row the server has been told about: the send emptied it",
                served = null,
                servedAt = null,
                localAt = 1_000L,
                localSynced = true,
                focused = false,
                expected = DraftSync.Decision.Clear,
            ),
            Case(
                "no draft, for a row it has not been told about: nothing to say, nothing to do",
                served = null,
                servedAt = null,
                localAt = 1_000L,
                localSynced = false,
                focused = false,
                expected = DraftSync.Decision.Keep,
            ),
            Case(
                "a focused composer keeps its words against any stamp at all",
                served = "from the laptop",
                servedAt = 9_999L,
                localAt = 1_000L,
                localSynced = true,
                focused = true,
                expected = DraftSync.Decision.Keep,
            ),
            Case(
                "and holds off the CLEAR too — words on screen and gone from the store is the worse rule",
                served = null,
                servedAt = null,
                localAt = 1_000L,
                localSynced = true,
                focused = true,
                expected = DraftSync.Decision.Keep,
            ),
        )

        const val CASE_CENSUS = 10
    }
}
