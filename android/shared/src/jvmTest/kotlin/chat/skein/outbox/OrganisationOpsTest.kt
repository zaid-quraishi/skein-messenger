package chat.skein.outbox

import chat.skein.AppContainer
import chat.skein.data.ConversationRepository
import chat.skein.data.MessageRepository
import chat.skein.data.SyncKeys
import chat.skein.data.Timestamps
import chat.skein.net.ErrorCode
import chat.skein.net.OpType
import chat.skein.net.SendPayload
import chat.skein.net.SkeinJson
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OrganisationOpsTest {

    // --- the fake server ---------------------------------------------------

    /**
     * Behaves like the real endpoints in the respects the client depends on: two per-field
     * `PUT`s and one `DELETE`, all answering `204` with no body, all unconditional, and all
     * carrying a desired end state rather than an inversion — which is what makes the replay
     * assertions below meaningful rather than tautological.
     */
    private class Server {
        val paths = mutableListOf<String>()

        /** `conversationId to folderId` for every folder `PUT`, in order. `null` means unfiled. */
        val filings = mutableListOf<Pair<String, Long?>>()

        /**
         * The raw body of every request, verbatim. `filings` cannot tell an explicit
         * `"folder_id":null` from a key that was omitted — both parse to null — and the
         * difference is the whole of the `explicitNulls` bug, because the server validates
         * `folder_id` as `present`. This is what makes that distinction assertable.
         */
        val bodies = mutableListOf<String>()

        /** `conversationId to archived` for every archived `PUT`, in order. */
        val archivings = mutableListOf<Pair<String, Boolean>>()

        /** `conversationId to clientId` for every scheduled `DELETE`, in order. */
        val cancels = mutableListOf<Pair<String, String>>()

        /**
         * `conversationId to clientId` for every PARK, i.e. every send carrying a
         * `scheduled_at`.
         */
        val parks = mutableListOf<Pair<String, String>>()

        /** The JSON array `GET …/scheduled` answers — the server's view of the pending parks. */
        var scheduled: String = "[]"

        /**
         * What the server holds per conversation, applied exactly as the real routes apply it:
         * unconditionally, from the payload's desired state. This is what makes "a replayed op
         * leaves the server where a single application would have" checkable.
         */
        val folderOf = mutableMapOf<String, Long?>()
        val archivedOf = mutableMapOf<String, Boolean>()

        /** Set to fail the next request with this status and [errorCode]. */
        var failure: HttpStatusCode? = null
        var errorCode: String = ErrorCode.VALIDATION_FAILED.wire

        /** Runs inside the handler, i.e. while the attempt that triggered it is in the air. */
        var whileInFlight: (suspend () -> Unit)? = null
    }

    private fun TestPlatform.serve(server: Server) {
        handler = { request ->
            val path = request.url.encodedPath
            server.paths += path
            val body = (request.body as? io.ktor.http.content.TextContent)?.text.orEmpty()
            server.bodies += body
            val cid = path.removePrefix("/api/v1/conversations/").substringBefore('/')

            val failure = server.failure
            val response = when {
                failure != null -> {
                    server.failure = null
                    respond(
                        """{"error":{"code":"${server.errorCode}","message":"refused"}}""",
                        failure,
                        headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }

                path.endsWith("/folder") -> {
                    // Read out of the request rather than trusted from the caller: a payload
                    // that lost its `folder_id` must fail an assertion here rather than read
                    // as an unfile.
                    val raw = body.substringAfter("\"folder_id\":").trim().trimEnd('}')
                    val folderId = raw.toLongOrNull()
                    server.filings += cid to folderId
                    server.folderOf[cid] = folderId
                    respond("", HttpStatusCode.NoContent)
                }

                path.endsWith("/archived") -> {
                    val archived = body.contains("\"archived\":true")
                    server.archivings += cid to archived
                    server.archivedOf[cid] = archived
                    respond("", HttpStatusCode.NoContent)
                }

                path.contains("/scheduled/") -> {
                    server.cancels += cid to path.substringAfterLast('/')
                    // Always 204: already cancelled, already promoted, never existed and not
                    // yours are one answer, because the client does the same thing in each.
                    respond("", HttpStatusCode.NoContent)
                }

                // The reconciliation list — the caller's own pending parks in one
                // conversation, which is what a freshly-installed device populates its strip
                // from. A plain read, so a bare body rather than an `Envelope`.
                path.endsWith("/scheduled") -> respond(
                    """{"scheduled":${server.scheduled}}""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                // The park. `202` on a first park, and a BARE object rather than an `Envelope`:
                // a park carries no `message_id`, no `seq` and no `rev`, so filling a
                // `msg.ack`'s five keys would put a zero into the field that is the ordering
                // authority for the entire product.
                path.endsWith("/messages") -> {
                    val clientId = body.substringAfter("\"id\":\"").substringBefore('"')
                    server.parks += cid to clientId
                    respond(
                        """{"client_id":"$clientId","scheduled_at":"2026-08-13T09:00:00.000Z","conversation_id":$cid}""",
                        HttpStatusCode.Accepted,
                        headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }

                else -> respondError(HttpStatusCode.NotImplemented)
            }

            // AFTER the server has applied and recorded the request, and BEFORE the client
            // sees the answer -- which is exactly what "in flight" means, and what lets a hook
            // that throws here simulate a LOST RESPONSE rather than a request that never
            // arrived. The two are different tests: one exercises the retry, the other the
            // replay of an operation the server already performed.
            server.whileInFlight?.invoke()
            response
        }
    }

    // --- fixtures ----------------------------------------------------------

    private suspend fun signedIn(server: Server = Server()): Triple<TestPlatform, AppContainer, Server> {
        val platform = TestPlatform()
        platform.serve(server)
        val container = AppContainer(platform)
        container.session.save(token = "t", userId = ME, deviceId = "d1")
        return Triple(platform, container, server)
    }

    private var wakes = 0

    private fun AppContainer.quietConversations(platform: TestPlatform): ConversationRepository =
        ConversationRepository(db, write, platform.clock, platform.outboxScheduler) { wakes += 1 }

    private fun AppContainer.quietMessages(platform: TestPlatform): MessageRepository =
        MessageRepository(db, write, session, api, platform.clock, platform.outboxScheduler) { wakes += 1 }

    /**
     * A conversation this device holds, with a newest-message instant the archive rule reads.
     */
    private suspend fun AppContainer.seed(cid: String = CID, lastMessageAt: Long? = 1_000) {
        write.write {
            db.conversationQueries.insertStubIfAbsent(cid, "dm")
            db.conversationQueries.upsertConversation(
                id = cid, type = "dm", title = null, avatarUrl = null,
                lastSeq = 1, lastRev = 1, lastMessageAt = lastMessageAt,
                preview = "hi", senderId = "peer", memberCount = null,
                minReadSeq = null, minDeliveredSeq = null,
                folderId = null, archivedAt = null, disappearSeconds = null,
                membersCanSend = null, membersCanEditInfo = null,
                request = 0, pending = 0,
            )
        }
    }

    private fun AppContainer.row(clientId: String, op: String) = db.outboxQueries.byClientIdAndOp(clientId, op).executeAsOneOrNull()

    private fun AppContainer.conversation(cid: String = CID) = db.conversationQueries.byId(cid).executeAsOne()

    /**
     * One row, the latest desired state, in the original position, on the original schedule —
     * the react rule, restated for a per-conversation op because the coalescing key is
     * different and the property must not quietly depend on that.
     *
     * The intermediate values are not merely invisible on this device: they are never
     * transmitted, which is the whole point of coalescing an assignment rather than queueing
     * one op per drag.
     */
    @Test
    fun `four filings coalesce into one row carrying the fourth, keeping its id`() = runTest {
        val (platform, c, server) = signedIn()
        c.seed()
        val quiet = c.quietConversations(platform)

        assertTrue(quiet.setFolder(CID, "1"))
        val first = assertNotNull(c.row(CID, OpType.CONV_SET_FOLDER))
        assertTrue(quiet.setFolder(CID, "2"))
        assertTrue(quiet.setFolder(CID, "3"))
        assertTrue(quiet.setFolder(CID, "4"))

        assertEquals(1L, c.db.outboxQueries.queuedCount().executeAsOne(), "one row per conversation, held by the UNIQUE index")
        val row = assertNotNull(c.row(CID, OpType.CONV_SET_FOLDER))
        assertEquals(first.id, row.id, "DO UPDATE, never delete-and-reinsert: the id IS the FIFO position")
        assertEquals("""{"folder_id":4}""", row.payload, "the latest desired state wins")
        assertEquals(first.created_at, row.created_at, "the 24-hour window still runs from the first gesture")
        assertEquals(CID, row.client_id, "the coalescing key is the conversation, because that is what is coalesced")
        assertEquals(4, wakes, "every accepted gesture asks for a drain")

        c.sender.drainOnce()

        assertEquals(listOf<Pair<String, Long?>>(CID to 4L), server.filings.toList(), "three intermediate folders never reach the wire")
        assertNull(c.row(CID, OpType.CONV_SET_FOLDER), "and the ack matching its own payload consumes the row")
    }

    /**
     * The optimistic local value follows the same rule, because it is written in the same
     * transaction.
     */
    @Test
    fun `two filings leave one row and the second folder on the conversation`() = runTest {
        val (platform, c, _) = signedIn()
        c.seed()
        val quiet = c.quietConversations(platform)

        quiet.setFolder(CID, "7")
        assertEquals("7", c.conversation().folder_id)
        quiet.setFolder(CID, "9")

        assertEquals("9", c.conversation().folder_id, "the chat list moves to the tab the user last chose")
        assertEquals("""{"folder_id":9}""", assertNotNull(c.row(CID, OpType.CONV_SET_FOLDER)).payload)
    }

    /**
     * File then unfile: the clear REPLACES the filing rather than queueing behind it, so the
     * intermediate state is never transmitted at all — and `null` is a first-class desired
     * state, not an omission.
     */
    @Test
    fun `a filing followed by an unfiling transmits only the unfiling`() = runTest {
        val (platform, c, server) = signedIn()
        c.seed()
        val quiet = c.quietConversations(platform)

        quiet.setFolder(CID, "3")
        assertTrue(quiet.setFolder(CID, null))
        assertEquals("""{"folder_id":null}""", assertNotNull(c.row(CID, OpType.CONV_SET_FOLDER)).payload)
        assertNull(c.conversation().folder_id, "and the optimistic value went with it")

        c.sender.drainOnce()

        assertEquals(listOf<Pair<String, Long?>>(CID to null), server.filings.toList(), "exactly one request, and it names no folder")
        assertNull(c.row(CID, OpType.CONV_SET_FOLDER))

        /*
         * The regression fence for `explicitNulls`. `SkeinJson` sets `explicitNulls = false`,
         * so a `@Serializable` class with a null property encodes to `{}` — and the server
         * validates `folder_id` as `present|nullable|…`, where `present` requires the KEY and
         * not merely a null value. Every unfile would have been refused `422
         * validation_failed`, which `classify()` maps to Terminal, which parks the row: the
         * conversation stays in the folder the user took it out of, permanently, with one
         * failed queue row and no other symptom.
         */
        assertEquals(
            listOf("""{"folder_id":null}"""),
            server.bodies.toList(),
            "the key must be PRESENT on the wire, not omitted — the server validates `present`",
        )
    }

    /**
     * The same, for the other setter: archive then unarchive coalesces to the unarchived
     * state.
     */
    @Test
    fun `an archive followed by an unarchive transmits only the unarchive`() = runTest {
        val (platform, c, server) = signedIn()
        c.seed()
        val quiet = c.quietConversations(platform)

        assertTrue(quiet.setArchived(CID, true))
        assertNotNull(c.conversation().archived_at)
        assertTrue(quiet.setArchived(CID, false))
        assertEquals("""{"archived":false}""", assertNotNull(c.row(CID, OpType.CONV_SET_ARCHIVED)).payload)
        assertNull(c.conversation().archived_at, "clearing means NULL, never a sentinel")

        c.sender.drainOnce()

        assertEquals(listOf(CID to false), server.archivings.toList())
        assertEquals(mapOf(CID to false), server.archivedOf)
    }

    /**
     * The archive instant is `now`, as the server's `SetArchived` writes it, whatever the
     * newest message's time, and a conversation with no messages archives too.
     */
    @Test
    fun `archiving writes now, with or without messages`() = runTest {
        val (platform, c, _) = signedIn()
        c.seed(cid = CID, lastMessageAt = platform.clock.nowMillis() + 5_000) // a send that beat us
        c.seed(cid = "empty", lastMessageAt = null) // a conversation nobody has written in
        val quiet = c.quietConversations(platform)

        quiet.setArchived(CID, true)
        quiet.setArchived("empty", true)

        val busy = c.conversation()
        assertEquals(platform.clock.nowMillis(), busy.archived_at, "now, with no GREATEST against the newest message")
        assertTrue(ConversationRepository.isArchived(busy.archived_at))
        val empty = c.conversation("empty")
        assertEquals(platform.clock.nowMillis(), empty.archived_at)
        assertTrue(ConversationRepository.isArchived(empty.archived_at), "a conversation with no messages archives too")
    }

    /**
     * FIFO is per conversation, so coalescing in one conversation neither reorders nor delays
     * anything in another. Asserted on `dueHeads`' SQL, where the property lives, with rows
     * written straight to the queue so no background drain can consume them between the
     * arrangement and the assertion.
     */
    @Test
    fun `coalescing in one conversation does not reorder or delay two others`() = runTest {
        val c = AppContainer(TestPlatform())
        c.write.write {
            c.db.outboxQueries.enqueue(OpType.MSG_SEND, "m-1", CID, "{}", 0, 0)
            c.db.outboxQueries.enqueueOrReplace(OpType.CONV_SET_FOLDER, CID, CID, """{"folder_id":1}""", 0, 0)
            c.db.outboxQueries.enqueueOrReplace(OpType.CONV_SET_FOLDER, CID, CID, """{"folder_id":2}""", 0, 0)
            c.db.outboxQueries.enqueue(OpType.MSG_SEND, "elsewhere", "conv2", "{}", 0, 0)
            c.db.outboxQueries.enqueueOrReplace(OpType.CONV_SET_ARCHIVED, "conv3", "conv3", """{"archived":true}""", 0, 0)
        }

        val heads = c.outbox.dueHeads()

        assertEquals(
            listOf("m-1" to OpType.MSG_SEND, "elsewhere" to OpType.MSG_SEND, "conv3" to OpType.CONV_SET_ARCHIVED),
            heads.map { it.clientId to it.op },
            "conv1 offers its oldest row only; conv2 and conv3 flush independently",
        )
        assertTrue(
            heads.none { it.clientId == CID && it.op == OpType.CONV_SET_FOLDER },
            "an assignment queues behind a pending send in the SAME conversation, which is right for an assignment",
        )
    }

    /** The regression fence for the CAS. */
    @Test
    fun `a re-file while an attempt is in flight survives that attempt's ack and drains again`() = runTest {
        val (platform, c, server) = signedIn()
        c.seed()
        val quiet = c.quietConversations(platform)
        quiet.setFolder(CID, "1")
        val before = assertNotNull(c.row(CID, OpType.CONV_SET_FOLDER))

        var atSecondAttempt: chat.skein.db.Outbox? = null
        var requests = 0
        server.whileInFlight = {
            when (++requests) {
                // The user re-files in the window between the request leaving the device and
                // the response arriving. Written with the statement `setFolder` itself uses:
                // going through the repository would start a second drain on a real dispatcher
                // and race everything below.
                1 -> c.write.write {
                    c.db.outboxQueries.enqueueOrReplace(OpType.CONV_SET_FOLDER, CID, CID, """{"folder_id":2}""", 0L, 0L)
                }

                2 -> atSecondAttempt = c.write.write { c.row(CID, OpType.CONV_SET_FOLDER) }
            }
        }

        c.sender.drainOnce()

        val survivor = assertNotNull(atSecondAttempt, "an ack for a payload that has since moved must delete nothing")
        assertEquals(before.id, survivor.id, "the same row, still in the same position — the id IS the FIFO slot")
        assertEquals("""{"folder_id":2}""", survivor.payload, "carrying the gesture the first ack would have discarded")
        assertEquals(
            listOf<Pair<String, Long?>>(CID to 1L, CID to 2L),
            server.filings.toList(),
            "the survivor drains again; with a delete-by-id the second gesture never leaves the device",
        )
        assertNull(c.row(CID, OpType.CONV_SET_FOLDER), "and the ack matching its own payload finally consumes it")
        assertEquals(2L, server.folderOf.getValue(CID), "the server ends holding the user's last gesture")
    }

    /**
     * The no-op probe, and its sharper reason. Filing into the folder a conversation already
     * sits in enqueues nothing — but the assertion that matters is the second one: it must not
     * *disturb* a row already in the queue. `enqueueOrReplace` would clobber an in-flight
     * payload with an identical one, turning a redundant gesture into a lost intent.
     */
    @Test
    fun `filing into the folder it already sits in enqueues nothing and disturbs no queued row`() = runTest {
        val (platform, c, server) = signedIn()
        c.seed()
        val quiet = c.quietConversations(platform)
        assertTrue(quiet.setFolder(CID, "5"))
        val queued = assertNotNull(c.row(CID, OpType.CONV_SET_FOLDER))
        wakes = 0

        assertFalse(quiet.setFolder(CID, "5"), "the refusal is reported, not swallowed")

        assertEquals(queued.payload, assertNotNull(c.row(CID, OpType.CONV_SET_FOLDER)).payload, "the queued intent is untouched")
        assertEquals(queued.id, assertNotNull(c.row(CID, OpType.CONV_SET_FOLDER)).id)
        assertEquals(0, wakes, "a redundant gesture wakes nothing")

        c.sender.drainOnce()
        assertEquals(listOf<Pair<String, Long?>>(CID to 5L), server.filings.toList(), "one request for two identical gestures")
    }

    /** The same probe on the archive setter. */
    @Test
    fun `archiving an already-archived conversation is a no-op, even after new activity`() = runTest {
        val (platform, c, _) = signedIn()
        c.seed()
        val quiet = c.quietConversations(platform)
        assertTrue(quiet.setArchived(CID, true))
        val marker = assertNotNull(c.conversation().archived_at)

        assertFalse(quiet.setArchived(CID, true), "already archived")
        assertEquals(marker, c.conversation().archived_at, "and nothing was rewritten")

        c.write.write { c.db.conversationQueries.applyNew(2, "new", "peer", marker + 5_000, 2, CID) }
        assertTrue(ConversationRepository.isArchived(c.conversation().archived_at), "a new message does not un-archive")
        assertFalse(quiet.setArchived(CID, true), "so archiving again is still redundant")
        assertEquals(marker, c.conversation().archived_at)
    }

    /**
     * A desired-state payload replayed after a lost response leaves the server exactly where a
     * single application would have — which is what lets the drain loop retry unconditionally.
     * A toggle could not have this property: replayed twice it self-cancels and the user's
     * archive silently undoes itself.
     */
    @Test
    fun `a replayed archive cannot invert the server's state`() = runTest {
        val (platform, c, server) = signedIn()
        c.seed()
        c.quietConversations(platform).setArchived(CID, true)

        var requests = 0
        server.whileInFlight = { if (++requests == 1) throw java.io.IOException("lost response") }
        c.sender.drainOnce()
        // A transient failure schedules a backoff; connectivity returning is what clears it,
        // and `clearBackoff` is the production statement behind all five immediate triggers.
        c.outbox.clearBackoff()
        c.sender.drainOnce()

        assertEquals(listOf(CID to true, CID to true), server.archivings.toList(), "the same desired state, twice")
        assertTrue(server.archivedOf.getValue(CID), "and the server is archived, not toggled back to unarchived")
        assertNull(c.row(CID, OpType.CONV_SET_ARCHIVED))
    }

    @Test
    fun `an expired conv op resets the conversation cursor and an expired msg send does not`() = runTest {
        val (platform, c, _) = signedIn()
        c.seed()
        c.session.put(SyncKeys.CONVERSATIONS_SINCE, CURSOR)
        c.quietMessages(platform).send(CID, "an ordinary message")

        platform.clock.advanceBy(DAY_MS + 1)
        c.sender.expireStale()

        assertEquals(CURSOR, c.session.get(SyncKeys.CONVERSATIONS_SINCE), "an abandoned send leaves the cursor alone")
        assertEquals("failed", assertNotNull(c.db.outboxQueries.allFailed().executeAsList().singleOrNull()).state)

        c.quietConversations(platform).setFolder(CID, "3")
        platform.clock.advanceBy(DAY_MS + 1)
        c.sender.expireStale()

        assertNull(
            c.session.get(SyncKeys.CONVERSATIONS_SINCE),
            "an abandoned filing must force a full metadata delta — nothing else will ever correct it",
        )
        val row = assertNotNull(c.row(CID, OpType.CONV_SET_FOLDER))
        assertEquals("failed", row.state)
        assertEquals("expired", row.last_error)
        assertEquals("3", c.conversation().folder_id, "the local value is left alone; the delta is what reconciles it")
    }

    @Test
    fun `a second sweep over an already-parked filing does not reset the cursor again`() = runTest {
        val (platform, c, _) = signedIn()
        c.seed()
        c.quietConversations(platform).setFolder(CID, "3")
        platform.clock.advanceBy(DAY_MS + 1)
        c.sender.expireStale()

        c.session.put(SyncKeys.CONVERSATIONS_SINCE, CURSOR)
        platform.clock.advanceBy(DAY_MS + 1)
        c.sender.expireStale()

        assertEquals(CURSOR, c.session.get(SyncKeys.CONVERSATIONS_SINCE), "the sweep parked nothing new, so nothing diverged")
    }

    /**
     * A terminal refusal leaves the identical lie behind, by the identical mechanism: the
     * server's value never changed, so `p.updated_at` never moved, so the delta will not
     * return this conversation again. `404 not_found` is what `conv.set_folder` gets when the
     * folder was deleted on another device — which an offline op makes common rather than
     * exotic.
     */
    @Test
    fun `a terminal refusal of a filing also resets the conversation cursor`() = runTest {
        val (platform, c, server) = signedIn()
        c.seed()
        c.session.put(SyncKeys.CONVERSATIONS_SINCE, CURSOR)
        c.quietConversations(platform).setFolder(CID, "3")
        server.failure = HttpStatusCode.NotFound
        server.errorCode = ErrorCode.NOT_FOUND.wire

        c.sender.drainOnce()

        assertEquals("failed", assertNotNull(c.row(CID, OpType.CONV_SET_FOLDER)).state, "404 is Terminal, so the row parks")
        assertNull(c.session.get(SyncKeys.CONVERSATIONS_SINCE), "and the conversation naming a folder that is gone gets corrected")
    }

    /**
     * The offline branch, and it costs zero requests. The park's own `msg.send` row is still
     * queued exactly while the server has not acknowledged it, so its presence is the test:
     * the park never reached the server, so there is nothing to cancel.
     */
    @Test
    fun `cancelling a park whose send is still queued deletes both rows and enqueues nothing`() = runTest {
        val (platform, c, server) = signedIn()
        c.seed()
        val quiet = c.quietMessages(platform)
        c.park(PARKED, scheduledAt = 5_000, now = platform.clock.nowMillis())
        wakes = 0

        assertTrue(quiet.cancelScheduled(PARKED))

        assertNull(c.row(PARKED, OpType.MSG_SEND), "the queued park goes")
        assertNull(c.row(PARKED, OpType.SCHED_CANCEL), "and no cancel is queued for a park the server never saw")
        assertNull(c.db.messageQueries.byLocalId(PARKED).executeAsOneOrNull(), "the strip entry disappears optimistically")
        assertEquals(0, wakes, "nothing to transmit, so nothing to wake for")

        c.sender.drainOnce()
        assertEquals(emptyList<String>(), server.paths.toList(), "and not one byte leaves the device")
    }

    /**
     * The acknowledged branch. No `msg.send` row means the ack already consumed it, so the
     * server holds a parked row and a `sched.cancel` is the only way to reach it. The strip
     * entry still disappears in the same frame.
     */
    @Test
    fun `cancelling an acknowledged park enqueues exactly one sched cancel`() = runTest {
        val (platform, c, server) = signedIn()
        c.seed()
        val quiet = c.quietMessages(platform)
        c.park(PARKED, scheduledAt = 5_000, now = platform.clock.nowMillis(), acknowledged = true)
        wakes = 0

        assertTrue(quiet.cancelScheduled(PARKED))

        val row = assertNotNull(c.row(PARKED, OpType.SCHED_CANCEL))
        assertEquals("{}", row.payload, "the client_id is the whole operation; the payload carries nothing")
        assertEquals(PARKED, row.client_id, "keyed on the message's own client_id, which is what the route takes")
        assertEquals(CID, row.conversation_id)
        assertNull(c.db.messageQueries.byLocalId(PARKED).executeAsOneOrNull(), "the strip entry disappears optimistically")
        assertEquals(1, wakes)

        c.sender.drainOnce()

        assertEquals(listOf(CID to PARKED), server.cancels.toList(), "exactly one request")
        assertNull(c.row(PARKED, OpType.SCHED_CANCEL), "consumed by its 204, through the same CAS the other two use")
    }

    /** Not a parked row, so nothing is written and no request is made. */
    @Test
    fun `cancelling an ordinary pending send is refused and writes nothing`() = runTest {
        val (platform, c, server) = signedIn()
        c.seed()
        val quiet = c.quietMessages(platform)
        val clientId = quiet.send(CID, "an ordinary message")
        wakes = 0

        assertFalse(quiet.cancelScheduled(clientId), "an ordinary pending send has its own affordance")

        assertNotNull(c.row(clientId, OpType.MSG_SEND), "its queue row is untouched")
        assertNotNull(c.db.messageQueries.byLocalId(clientId).executeAsOneOrNull(), "and so is its bubble")
        assertNull(c.row(clientId, OpType.SCHED_CANCEL))
        assertEquals(0, wakes)
        assertEquals(emptyList<String>(), server.paths.toList())
    }

    /**
     * FIFO is unchanged, and there is no scheduling-specific queue. An unscheduled send and a
     * scheduled send composed in that order into one conversation while offline are offered in
     * composition order by `dueHeads`' strict per-conversation FIFO — the first becoming a
     * message and the second parking — with no second drain and no ordering rule of their own.
     *
     * Worth asserting precisely because that absence cannot be read: nothing in the code says
     * "scheduling does not get its own queue", and this is what would fail if it ever did.
     */
    @Test
    fun `an unscheduled and a scheduled send in one conversation keep composition order`() = runTest {
        val (platform, c, _) = signedIn()
        c.seed()
        val quiet = c.quietMessages(platform)

        val ordinary = quiet.send(CID, "now")
        c.park(PARKED, scheduledAt = platform.clock.nowMillis() + 60_000, now = platform.clock.nowMillis())

        assertEquals(
            listOf(ordinary to OpType.MSG_SEND),
            c.outbox.dueHeads().map { it.clientId to it.op },
            "strict per-conversation FIFO offers the head only, and the head is the one composed first",
        )

        c.write.write { c.db.outboxQueries.deleteByClientId(ordinary) }

        assertEquals(
            listOf(PARKED to OpType.MSG_SEND),
            c.outbox.dueHeads().map { it.clientId to it.op },
            "the park follows on the same queue, as an ordinary msg.send row — there is no second drain",
        )
    }

    /**
     * The park, end to end — compose, drain, and the two things a park must not do.
     *
     * `MessageRepository.schedule` writes the strip entry and the queue row in one transaction
     * and deliberately does not call `bumpLocalPending`: a message timed for next Tuesday must
     * not move the conversation to the top of the chat list or overwrite its preview with text
     * nobody has received. That absence is unreadable in the source, so it is asserted here
     * against the conversation row it would have moved.
     */
    @Test
    fun `a park queues a strip entry, moves nothing, and its 202 consumes the row without a seq`() = runTest {
        val (platform, c, server) = signedIn()
        c.seed()
        val before = c.conversation()
        val at = platform.clock.nowMillis() + 60_000

        val clientId = c.quietMessages(platform).schedule(CID, "happy birthday", scheduledAt = at)

        val queued = assertNotNull(c.row(clientId, OpType.MSG_SEND), "a park rides the ordinary msg.send queue")
        assertEquals("queued", queued.state)
        assertEquals(at, assertNotNull(c.db.messageQueries.byLocalId(clientId).executeAsOneOrNull()).scheduled_at)
        assertEquals(
            listOf(clientId),
            c.db.messageQueries.scheduledStrip(CID).executeAsList().map { it.local_id },
            "and renders in the strip in the same frame, not in the flow",
        )
        assertEquals(
            emptyList(),
            c.db.messageQueries.messagePage(CID, Long.MAX_VALUE, 50).executeAsList().map { it.local_id },
            "the flow has no position for it, and an invented one changes when it is actually sent",
        )
        assertEquals(
            Triple(before.sort_at, before.last_message_preview, before.last_message_sender_id),
            c.conversation().let { Triple(it.sort_at, it.last_message_preview, it.last_message_sender_id) },
            "no bumpLocalPending: a park must not reorder the chat list or rewrite its preview",
        )

        c.sender.drainOnce()

        assertEquals(listOf(CID to clientId), server.parks, "one park, on the ordinary send route")
        assertNull(c.row(clientId, OpType.MSG_SEND), "the 202 consumes the queue row")
        val local = assertNotNull(c.db.messageQueries.byLocalId(clientId).executeAsOneOrNull())
        assertNull(local.seq, "and applies NO seq — a parked row is not in the spine until promotion allocates one")
        assertEquals(at, local.scheduled_at, "so it stays in the strip, now without its pending indicator")
        assertEquals(
            Triple(before.last_seq, before.last_rev, before.sort_at),
            c.conversation().let { Triple(it.last_seq, it.last_rev, it.sort_at) },
            "and the conversation's counters are untouched — a park allocates nothing",
        )
    }

    @Test
    fun `refreshScheduled populates the strip and never removes a park the server has not seen`() = runTest {
        val (platform, c, server) = signedIn()
        c.seed()
        // This device's own undispatched park: queued, so the server holds nothing for it.
        c.park(PARKED, scheduledAt = platform.clock.nowMillis() + 60_000, now = platform.clock.nowMillis())
        server.scheduled = """
            [{"client_id":"from-other-device","body":"see you then","scheduled_at":"2026-08-13T09:00:00.000Z",
              "parent_message_id":null},
             {"client_id":"unparseable","body":"broken","scheduled_at":null,"parent_message_id":null}]
        """.trimIndent()

        c.quietMessages(platform).refreshScheduled(CID)

        assertEquals(
            setOf(PARKED, "from-other-device"),
            c.db.messageQueries.scheduledStrip(CID).executeAsList().map { it.local_id }.toSet(),
            "the server's park joins the strip; this device's undispatched one survives it",
        )
        assertNotNull(c.row(PARKED, OpType.MSG_SEND), "and its queue row is untouched — it is still waiting to be sent")
        assertNull(
            c.db.messageQueries.byLocalId("unparseable").executeAsOneOrNull(),
            "a row whose scheduled_at will not parse is SKIPPED: inserted, it would be an ordinary " +
                "pending send and would render at the head of the flow",
        )
    }

    /**
     * A stale schedule fails visibly and is never converted into an immediate send. A
     * `msg.send` whose payload carries a `scheduled_at` that has fallen into the past by the
     * time the outbox drains is refused `422 validation_failed`, which `classify()` already
     * maps to Terminal, so the row fails through the ordinary terminal path.
     *
     * The two assertions that matter are negative ones: the local row keeps `seq IS NULL`, so
     * it never becomes a bubble in the flow, and the server records no message. A message the
     * user timed for tomorrow morning arriving now is a different message, and silently
     * promoting a stale schedule to an immediate send is the failure this asserts against.
     */
    @Test
    fun `a schedule that has gone stale fails visibly and is never sent as an immediate message`() = runTest {
        val (platform, c, server) = signedIn()
        c.seed()
        c.park(PARKED, scheduledAt = platform.clock.nowMillis() - 60_000, now = platform.clock.nowMillis()) // late drain
        var sends = 0
        platform.handler = { request ->
            sends += 1
            server.paths += request.url.encodedPath
            respond(
                """{"error":{"code":"${ErrorCode.VALIDATION_FAILED.wire}","message":"scheduled_at must be in the future"}}""",
                HttpStatusCode.UnprocessableEntity,
                headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }

        c.sender.drainOnce()

        val row = assertNotNull(c.row(PARKED, OpType.MSG_SEND))
        assertEquals("failed", row.state, "422 is Terminal, so the row parks where the user can see and retry it")
        assertEquals(ErrorCode.VALIDATION_FAILED.wire, row.last_error, "the reason survives for a manual retry to act on")
        assertEquals(1, sends, "one attempt, and no second one dressed as an immediate send")

        val local = assertNotNull(c.db.messageQueries.byLocalId(PARKED).executeAsOneOrNull())
        assertNull(local.seq, "the local row never acquires a seq, so it never enters the flow")
        assertNotNull(local.scheduled_at, "and it stays a parked schedule rather than becoming an ordinary message")
    }

    /**
     * Composes a parked schedule exactly as `MessageRepository.schedule` does: a local
     * `message` row with `scheduled_at` set and `seq` NULL, plus a `msg.send` row whose payload
     * carries `scheduled_at` — and no `bumpLocalPending`.
     *
     * Written here rather than called only so the `client_id` can be a fixed value the
     * assertions name; `schedule` mints its own. The payload is composed through [SendPayload]
     * so this fixture cannot drift from the bytes production actually queues, which is what
     * decides the `MSG_SEND` arm's branch.
     */
    private suspend fun AppContainer.park(localId: String, scheduledAt: Long, now: Long, acknowledged: Boolean = false) {
        write.transaction {
            db.messageQueries.insertPendingScheduled(localId, CID, ME, null, "scheduled body", now, scheduledAt)
            if (!acknowledged) {
                val payload = SkeinJson.encodeToString(
                    SendPayload.serializer(),
                    SendPayload(type = "text", body = "scheduled body", scheduledAt = Timestamps.formatIso(scheduledAt)),
                )
                db.outboxQueries.enqueue(OpType.MSG_SEND, localId, CID, payload, 0L, now)
            }
        }
    }

    private companion object {
        const val ME = "me"
        const val CID = "conv1"
        const val PARKED = "parked-1"
        const val CURSOR = "2026-08-10T10:00:00.000Z"
        const val DAY_MS = 24L * 60 * 60 * 1000
    }
}
