package chat.skein.android.work

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import chat.skein.android.SkeinApplication
import chat.skein.outbox.OutboxEvent
import chat.skein.platform.OutboxScheduler
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

private const val UNIQUE_WORK = "outbox"

/**
 * Reboot survival.
 *
 * WorkManager persists its own queue and re-arms across reboot through the `BOOT_COMPLETED`
 * receiver it registers itself — no manifest receiver of ours. `KEEP` means repeated enqueues
 * while work is already pending are free.
 *
 * No periodic worker: its 15-minute minimum would run forever against an empty queue.
 */
class WorkManagerOutboxScheduler(private val context: Context) : OutboxScheduler {
    override fun ensureScheduled() {
        val request = OneTimeWorkRequestBuilder<OutboxWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_SECONDS, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(UNIQUE_WORK, ExistingWorkPolicy.KEEP, request)
    }

    override fun cancel() {
        WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_WORK)
    }

    private companion object {
        const val BACKOFF_SECONDS = 10L
    }
}

/**
 * Awaits the drain rather than firing and forgetting: returning early would release the
 * process before the send completes. It takes the same `Mutex` the in-process loop takes, so
 * this can never produce a second concurrent drainer.
 */
class OutboxWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val container = (applicationContext as? SkeinApplication)?.container ?: return Result.success()
        if (container.session.peek() == null && container.session.load() == null) return Result.success()
        return runCatching {
            // Trigger (7): a worker run is fresh evidence that the reason for the accumulated
            // backoff may have changed, so clear the delay (never `attempts`).
            container.sender.onTrigger(OutboxEvent.ProcessStarted)
            container.sender.drainOnce(budget = 30.seconds)
            if (container.outbox.hasQueued()) Result.retry() else Result.success()
        }.getOrElse { Result.retry() }
    }
}
