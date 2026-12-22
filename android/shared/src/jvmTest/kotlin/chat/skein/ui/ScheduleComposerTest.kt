package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.db.ScheduledStrip
import chat.skein.net.AttachmentMeta
import chat.skein.net.SkeinJson
import chat.skein.net.UploadPayload
import chat.skein.platform.PickedMedia
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The two composer surfaces: the schedule sheet, the pending strip, and the original-quality
 * toggle.
 *
 * ViewModel level, for `OrganisationViewModelTest`'s reason. The bounds are the subject:
 * `min_lead_seconds` and `max_horizon_days` are mirrored on this client precisely so a server
 * `422` is unreachable from a correct one, which is a claim about a request that is never made
 * — so every refusal here is asserted by the absence of a row, not by a status code.
 */
class ScheduleComposerTest {

    /**
     * Ended in [removeMain] rather than dropped — see [TestScreens] for what dropping costs.
     */
    private val screens = TestScreens()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        Dispatchers.resetMain()
    }

    /**
     * Both bounds are refused before any request exists.
     *
     * The floor is the promoter's own resolution: `schedule:work` fires on the minute, so a row
     * due at T promotes in `[T, T+60)` whatever its lead, and a message scheduled five seconds
     * out would sit in the strip past its own stated time — which every user reads as failure.
     * The horizon exists so a row scheduled for the year 9999 cannot sit in the pending index
     * for ever.
     */
    @Test
    fun `the sheet refuses a time under the floor and over the horizon before any request`() = runTest {
        val c = signedIn()
        val vm = conversation(c)
        val now = c.platform().clock.nowMillis()

        val underFloor = now + ScheduleBounds.MIN_LEAD_MS - 1
        val overHorizon = now + ScheduleBounds.MAX_HORIZON_MS + 1

        assertEquals(ScheduleRefusal.TooSoon, vm.refusalFor(underFloor))
        assertEquals(ScheduleRefusal.TooSoon, vm.refusalFor(now), "now is not a minute from now")
        assertEquals(ScheduleRefusal.TooSoon, vm.refusalFor(now - 1), "and neither is the past")
        assertEquals(ScheduleRefusal.TooFar, vm.refusalFor(overHorizon))
        assertNull(vm.refusalFor(now + ScheduleBounds.MIN_LEAD_MS), "the floor itself is schedulable")
        assertNull(vm.refusalFor(now + ScheduleBounds.MAX_HORIZON_MS), "and so is the horizon itself")

        vm.schedule("too soon", underFloor) {}
        vm.schedule("too far", overHorizon) {}
        vm.schedule("", now + ScheduleBounds.MIN_LEAD_MS) {}
        settle()

        assertEquals(0L, c.queuedCount(), "a refused time is a request that was never made")
        assertEquals(0, c.parked().size, "and no local row either — nothing was parked")
    }

    /**
     * The chosen time is rendered to the minute, which is the promoter's resolution and the
     * floor: showing seconds would advertise a precision the promotion window lacks.
     */
    @Test
    fun `a chosen instant is normalised to the minute it is displayed as`() {
        val at = 1_700_000_137_456L
        val minute = ScheduleBounds.toMinute(at)

        assertEquals(0L, minute % ScheduleBounds.MINUTE_MS, "truncated to the minute")
        assertTrue(minute <= at, "truncated and NOT rounded up: rounding up schedules a minute nobody picked")
        assertTrue(at - minute < ScheduleBounds.MINUTE_MS)
        assertEquals(minute, ScheduleBounds.toMinute(minute), "idempotent, so a re-render cannot drift")
        assertEquals(formatScheduledAt(minute), formatScheduledAt(at), "and both render identically")
    }

    /**
     * A parked row is in the strip and in nothing else, with the pending indicator its
     * `msg.send` gives it.
     *
     * The strip's query is the exact complement of the parked exclusion `messagePage` carries,
     * so a row is in precisely one of the two lists — which is why the flow is asserted empty
     * in the same breath. A scheduled message holds no `seq` and therefore has no position in
     * the conversation, and an invented position is one that changes when it is actually sent.
     */
    @Test
    fun `a parked row shows in the strip with a pending indicator and never in the flow`() = runTest {
        val c = signedIn()
        val vm = conversation(c)
        val at = c.platform().clock.nowMillis() + ScheduleBounds.MIN_LEAD_MS * 10

        vm.schedule("dinner at eight", at) {}
        val strip = vm.awaitStrip { it.size == 1 }.single()

        assertEquals("dinner at eight", strip.body)
        assertEquals(at, strip.scheduled_at)
        assertEquals("queued", strip.outbox_state, "the park has not reached the server, so it shows as pending")
        assertTrue(vm.await { true }.bubbles.isEmpty(), "and it is in the flow nowhere: no seq means no position")

        val conversation = assertNotNull(c.write.write { c.db.conversationQueries.byId(CID).executeAsOneOrNull() })
        assertNull(conversation.last_message_preview, "a message timed for later has not happened")
        assertEquals(0L, conversation.sort_at, "so the conversation does not move to the top of the chat list")
    }

    /**
     * A park the server refused stays visible as failed, which is what closes the
     * stale-schedule case: a `msg.send` whose `scheduled_at` has fallen into the past by the
     * time the outbox drains is refused `422`, which `ErrorCode::classify()` maps to Terminal,
     * so the row fails through the ordinary terminal path — and a message the user timed for
     * tomorrow morning is never quietly converted into one sent now.
     *
     * The local row keeps `seq IS NULL`, so it stays in the strip rather than appearing in the
     * flow as though it had been sent.
     */
    @Test
    fun `a park the server refused stays in the strip as failed rather than becoming a message`() = runTest {
        val c = signedIn()
        val vm = conversation(c)
        val at = c.platform().clock.nowMillis() + ScheduleBounds.MIN_LEAD_MS * 10

        vm.schedule("for tomorrow morning", at) {}
        val queued = vm.awaitStrip { it.size == 1 }.single()
        val row = assertNotNull(c.park(queued.local_id))

        c.write.write { c.db.outboxQueries.markFailed("validation_failed", row.id) }

        val failed = vm.awaitStrip { it.singleOrNull()?.outbox_state == "failed" }.single()
        assertEquals(queued.local_id, failed.local_id, "the same row, now carrying its refusal")
        assertNull(
            c.write.write { c.db.messageQueries.byLocalId(queued.local_id).executeAsOne() }.seq,
            "and still parked: a refused park is not a message",
        )
    }

    /**
     * Cancelling an undispatched park issues no network request at all — the outbox-first
     * check, which is free: the park never reached the server, so there is nothing to cancel.
     * Both local rows go and no `sched.cancel` is enqueued.
     */
    @Test
    fun `cancelling an undispatched park deletes both local rows and sends nothing`() = runTest {
        val c = signedIn()
        val requests = c.countRequests()
        val vm = conversation(c)
        val at = c.platform().clock.nowMillis() + ScheduleBounds.MIN_LEAD_MS * 10

        vm.schedule("never mind", at) {}
        val strip = vm.awaitStrip { it.size == 1 }.single()
        val before = requests.size

        vm.cancelScheduled(strip.local_id)
        vm.awaitStrip { it.isEmpty() }

        assertEquals(0L, c.queuedCount(), "the park's own queue row went with it, and no cancel replaced it")
        assertNull(c.cancel(strip.local_id), "no sched.cancel: there is nothing on the server to cancel")
        assertNull(
            c.write.write { c.db.messageQueries.byLocalId(strip.local_id).executeAsOneOrNull() },
            "and the local row is gone, which is what makes the entry disappear",
        )
        assertEquals(before, requests.size, "not one request was made")
    }

    /**
     * Cancelling something that is not a parked schedule changes nothing and says nothing: a
     * gesture that is a no-op is silence, not an error.
     */
    @Test
    fun `cancelling a row that is not a park is silent and writes nothing`() = runTest {
        val c = signedIn()
        val vm = conversation(c)
        c.write.write {
            c.db.conversationQueries.insertStubIfAbsent(CID, "dm")
            c.db.messageQueries.insertPending("plain", CID, ME, null, "an ordinary pending send", 5_000)
        }

        vm.cancelScheduled("plain")
        vm.cancelScheduled("nothing-at-all")
        settle()

        assertNotNull(
            c.write.write { c.db.messageQueries.byLocalId("plain").executeAsOneOrNull() },
            "an ordinary pending send has its own affordance and is not the strip's to remove",
        )
    }

    /**
     * The device-side downscale runs on a send without the toggle exactly as it did before the
     * flag existed, and the payload asks the server for its downscale too.
     *
     * Asserted at the seam the toggle crosses — what the picker was asked for, and what went
     * into the durable `att.upload` payload — because the downscale itself is Android's
     * `MediaEncoder` and has no JVM implementation. What is testable here is that the
     * instruction arrived, which is the whole of the client's contribution.
     */
    @Test
    fun `a send without the toggle downscales on the device and asks the server to as well`() = runTest {
        val c = signedIn()
        val vm = conversation(c)

        assertFalse(vm.originalQuality.value, "defaulting off, per-send")
        vm.attachVisual()
        awaitDraft(vm)
        assertEquals(false, c.platform().media.lastPickOriginalQuality, "the picker downscales, as it always has")
        vm.sendDraft()
        awaitIdle(vm)

        assertFalse(c.uploadMeta().original)
    }

    /**
     * With the toggle the downscale is skipped on both sides, and the toggle is not sticky. A
     * sticky one silently uploads every subsequent holiday photograph at full size over
     * cellular, which is the behaviour an explicit toggle exists to avoid in the other
     * direction.
     */
    @Test
    fun `the toggle skips the downscale on both sides and resets after the send`() = runTest {
        val c = signedIn()
        val vm = conversation(c)

        vm.setOriginalQuality(true)
        vm.attachVisual()
        awaitDraft(vm)
        assertEquals(true, c.platform().media.lastPickOriginalQuality, "the toggle reaches the picker, where the scale is")
        vm.sendDraft()
        awaitIdle(vm)

        assertTrue(c.uploadMeta().original, "and rides the durable payload on to the server")
        assertFalse(vm.originalQuality.value, "per-send: the next photograph starts from off")
    }

    /**
     * A discarded draft resets it too — the toggle is about one send, and there wasn't one.
     */
    @Test
    fun `discarding a draft resets the toggle`() = runTest {
        val c = signedIn()
        val vm = conversation(c)

        vm.setOriginalQuality(true)
        vm.attachVisual()
        awaitDraft(vm)
        vm.discardDraft()
        awaitIdle(vm)

        assertFalse(vm.originalQuality.value)
    }

    /**
     * A document is pass-through on both paths, so there is no downscale for the flag to skip
     * and the payload must not claim otherwise.
     */
    @Test
    fun `original quality is not claimed for a kind that was never downscaled`() = runTest {
        val c = signedIn()
        val vm = conversation(c)
        c.platform().media.nextDocument = { c.picked(mime = "application/pdf") }

        vm.setOriginalQuality(true)
        vm.attachDocument()
        awaitDraft(vm)
        vm.sendDraft()
        awaitIdle(vm)

        assertFalse(c.uploadMeta().original, "a claim about work nobody did is a claim that will be believed")
    }

    // --- fixtures ---------------------------------------------------------------

    /** A signed-in container whose outbox drain is stopped before it can start. */
    private suspend fun signedIn(): AppContainer = AppContainer(TestPlatform()).also {
        it.session.save(token = "t", userId = ME, deviceId = "d1")
        (it.platform as TestPlatform).media.nextPick = { it.picked() }
        it.appScope.cancel()
    }

    private fun conversation(c: AppContainer): ConversationViewModel = screens.open(ConversationViewModel(c, CID))

    private fun AppContainer.platform(): TestPlatform = platform as TestPlatform

    /** Every request the engine sees, so "no network request" is a number. */
    private fun AppContainer.countRequests(): MutableList<String> {
        val seen = mutableListOf<String>()
        platform().handler = { request ->
            seen += request.url.encodedPath
            respondError(HttpStatusCode.NotImplemented)
        }
        return seen
    }

    private fun AppContainer.picked(mime: String = "image/jpeg"): PickedMedia {
        val file = File.createTempFile("staged", ".bin").also { it.writeBytes(ByteArray(FIXTURE_BYTES)) }
        file.deleteOnExit()
        return PickedMedia(path = file.absolutePath, mime = mime, size = file.length(), width = 4_000, height = 3_000)
    }

    private suspend fun AppContainer.queuedCount(): Long = write.write { db.outboxQueries.queuedCount().executeAsOne() }

    private suspend fun AppContainer.parked(): List<ScheduledStrip> = write.write { db.messageQueries.scheduledStrip(CID).executeAsList() }

    /** The park's own `msg.send` row, or null when there is none. */
    private suspend fun AppContainer.park(localId: String) =
        write.write { db.outboxQueries.byClientIdAndOp(localId, "msg.send").executeAsOneOrNull() }

    private suspend fun AppContainer.cancel(localId: String) =
        write.write { db.outboxQueries.byClientIdAndOp(localId, "sched.cancel").executeAsOneOrNull() }

    /**
     * The `att.upload` payload the send committed — the flag's one durable home, which
     * `requeueFailed` never touches, so the assertion is about the value that survives every
     * retry rather than about one in flight.
     */
    private suspend fun AppContainer.uploadMeta(): AttachmentMeta {
        val row = write.write {
            db.messageQueries.messagePage(CID, Long.MAX_VALUE, PAGE).executeAsList()
                .mapNotNull { db.outboxQueries.byClientIdAndOp(it.local_id, "att.upload").executeAsOneOrNull() }
                .single()
        }
        return SkeinJson.decodeFromString(UploadPayload.serializer(), row.payload).meta
    }

    private suspend fun awaitDraft(vm: ConversationViewModel) = withContext(Dispatchers.Default) {
        withTimeout(AWAIT_TIMEOUT_MS) { while (vm.media.value !is MediaCompose.Draft) delay(POLL_MS) }
    }

    private suspend fun awaitIdle(vm: ConversationViewModel) = withContext(Dispatchers.Default) {
        withTimeout(AWAIT_TIMEOUT_MS) { while (vm.media.value != MediaCompose.Idle) delay(POLL_MS) }
    }

    /**
     * Lets the ViewModel's launched coroutines run, for the assertions that are about
     * something NOT happening and therefore have no state to wait on.
     */
    private suspend fun settle() = withContext(Dispatchers.Default) { delay(SETTLE_MS) }

    private suspend fun ConversationViewModel.awaitStrip(predicate: (List<ScheduledStrip>) -> Boolean): List<ScheduledStrip> =
        withContext(Dispatchers.Default) {
            val collector = launch { scheduled.collect { } }
            try {
                withTimeout(AWAIT_TIMEOUT_MS) {
                    while (!predicate(scheduled.value)) delay(POLL_MS)
                    scheduled.value
                }
            } finally {
                collector.cancel()
            }
        }

    private suspend fun ConversationViewModel.await(predicate: (ConversationUi) -> Boolean): ConversationUi =
        withContext(Dispatchers.Default) {
            val collector = launch { state.collect { } }
            try {
                withTimeout(AWAIT_TIMEOUT_MS) {
                    while (!predicate(state.value)) delay(POLL_MS)
                    state.value
                }
            } finally {
                collector.cancel()
            }
        }

    private companion object {
        const val CID = "conv1"
        const val ME = "me"
        const val PAGE = 50L
        const val FIXTURE_BYTES = 1_024
        const val AWAIT_TIMEOUT_MS = 5_000L
        const val POLL_MS = 5L
        const val SETTLE_MS = 150L
    }
}
