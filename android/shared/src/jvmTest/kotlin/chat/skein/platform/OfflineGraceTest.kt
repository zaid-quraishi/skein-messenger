package chat.skein.platform

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class OfflineGraceTest {

    private fun statuses(vararg steps: Pair<Long, NetworkStatus>) = flow {
        var at = 0L
        for ((time, status) in steps) {
            delay(time - at)
            at = time
            emit(status)
        }
    }

    @Test
    fun `Wi-Fi lost with cellular taking over 230 ms later is never offline`() = runTest {
        val seen = mutableListOf<Pair<Long, NetworkStatus>>()
        val job = launch {
            statuses(
                0L to NetworkStatus.Validated,
                1_000L to NetworkStatus.Offline, // onLost(Wi-Fi), no default yet
                1_230L to NetworkStatus.Connected, // onAvailable(cellular)
                1_260L to NetworkStatus.Validated,
            ).offlineAfterGrace().collect { seen += currentTime to it }
        }
        advanceTimeBy(5_000)
        runCurrent()
        job.cancel()

        assertEquals(
            listOf(NetworkStatus.Validated, NetworkStatus.Connected, NetworkStatus.Validated),
            seen.map { it.second },
            "the switch is not going offline: $seen",
        )
    }

    @Test
    fun `airplane mode, with nothing in its place, is offline once the grace is over`() = runTest {
        val seen = mutableListOf<Pair<Long, NetworkStatus>>()
        val job = launch {
            statuses(0L to NetworkStatus.Validated, 1_000L to NetworkStatus.Offline)
                .offlineAfterGrace()
                .collect { seen += currentTime to it }
        }
        advanceTimeBy(5_000)
        runCurrent()
        job.cancel()

        assertEquals(listOf(0L to NetworkStatus.Validated, 1_000L + OFFLINE_GRACE_MS to NetworkStatus.Offline), seen)
    }
}
