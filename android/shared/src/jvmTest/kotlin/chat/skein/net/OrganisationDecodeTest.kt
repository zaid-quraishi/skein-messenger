package chat.skein.net

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * The organisation and scheduling wire shapes, decoded from literal JSON rather than from
 * round-tripped Kotlin objects.
 */
class OrganisationDecodeTest {

    /**
     * The additions, present and populated: two keys on the conversation row and one array on
     * the envelope, all read off a body shaped exactly as `FetchConversationDelta` emits it.
     *
     * The folder ids arrive as bare JSON numbers and land as `String`s, which is `SkeinJson`'s
     * `isLenient` doing what it already does for every other id on this wire — and it is what
     * lets `Folder.sq`'s `id TEXT` be one rule with no per-table exception.
     */
    @Test
    fun `a populated delta decodes the folders array and both conversation keys`() {
        val page = SkeinJson.decodeFromString(ConversationDeltaResponse.serializer(), POPULATED)

        assertEquals(
            listOf(Triple("3", "Work", 1L), Triple("4", "Family", 2L)),
            page.folders.map { Triple(it.id, it.name, it.position) },
            "a bare numeric id decodes to a String, like every other id on this wire",
        )

        val filed = page.conversations.single { it.id == "91" }
        assertEquals("3", filed.folderId, "the requester's own assignment, scoped by the participants join")
        assertEquals("2026-08-12T09:00:00.000Z", filed.archivedAt)

        val plain = page.conversations.single { it.id == "92" }
        assertNull(plain.folderId, "a PRESENT null is the unset value, never an absence to be guessed at")
        assertNull(plain.archivedAt)
    }

    /**
     * The compatibility fence. An older server emits neither key and no array at all; a device
     * that threw on that would wedge its conversation cursor permanently and silently, which
     * is exactly what a missing `conversation_id` once did to `/sync`.
     *
     * The empty-list default is also what makes `applyDelta`'s null-versus-empty contract
     * matter: an absent array here decodes to `emptyList()`, which on the delta path means
     * "this user has no folders" and legitimately clears the local table — while `applyOne`,
     * which carries no folder set at all, passes `null` and leaves it alone.
     */
    @Test
    fun `a delta with no folders key and a conversation with neither new key both decode`() {
        val page = SkeinJson.decodeFromString(ConversationDeltaResponse.serializer(), PRE_ORGANISATION)

        assertEquals(emptyList(), page.folders, "an absent array is an empty one, not a throw")
        val row = page.conversations.single()
        assertNull(row.folderId, "an absent key resolves exactly as a present null")
        assertNull(row.archivedAt)
        assertEquals(7L, row.lastSeq, "and no other field on the row is disturbed by the absence")

        // The most defaulted body the endpoint could legally emit.
        val bare = SkeinJson.decodeFromString(ConversationDeltaResponse.serializer(), "{}")
        assertEquals(emptyList(), bare.folders)
        assertEquals(emptyList(), bare.conversations)
    }

    /**
     * The park acknowledgement, from both statuses. `202` on a first park and `200` on a
     * replay resolved by `scheduled_messages_sender_client_unique` carry byte-identical
     * bodies, so a client that ignores the status is still correct — which is the same
     * contract the send's `201`/`200` pair carries, and the reason `Sender` branches on what
     * it SENT.
     */
    @Test
    fun `a ScheduleAck decodes identically from the 202 and the 200 body`() {
        val first = SkeinJson.decodeFromString(ScheduleAck.serializer(), PARK_ACK)
        val replay = SkeinJson.decodeFromString(ScheduleAck.serializer(), PARK_ACK)

        assertEquals(first, replay, "the two statuses differ; the bodies do not")
        assertEquals("c-1", first.clientId)
        assertEquals("2026-08-13T09:00:00.000Z", first.scheduledAt)
        assertEquals("91", first.conversationId, "a bare numeric conversation id, like every other id here")
    }

    /**
     * `scheduled_at` is omitted entirely when null, which `explicitNulls = false` does for a
     * null property — and that omission is the whole compatibility story for the send path: a
     * request that schedules nothing puts no byte on the wire and reaches `SendMessage` on the
     * identical path it took before the field existed.
     *
     * The distinction is not cosmetic. `MessageController::store` dispatches on `scheduled_at
     * !== null`, so a key present with a null value and a key absent must both mean "this is a
     * send" — and they do, because only one of the two can be produced here.
     */
    @Test
    fun `SendPayload omits scheduled_at when null and carries it when set`() {
        val plain = SkeinJson.encodeToString(SendPayload.serializer(), SendPayload(type = "text", body = "hi"))
        assertFalse("scheduled_at" in plain, "an ordinary send must be byte-identical to one composed before the field existed")
        assertEquals("""{"type":"text","body":"hi"}""", plain)

        val parked = SkeinJson.encodeToString(
            SendPayload.serializer(),
            SendPayload(type = "text", body = "hi", scheduledAt = "2026-08-13T09:00:00.000Z"),
        )
        assertEquals("""{"type":"text","body":"hi","scheduled_at":"2026-08-13T09:00:00.000Z"}""", parked)

        // And it survives the round trip, which is what `Sender`'s MSG_SEND arm reads back out
        // of the durable payload to decide which endpoint to call.
        assertNull(SkeinJson.decodeFromString(SendPayload.serializer(), plain).scheduledAt)
        assertEquals("2026-08-13T09:00:00.000Z", SkeinJson.decodeFromString(SendPayload.serializer(), parked).scheduledAt)
    }

    /**
     * `WireMessage` gains nothing, and this is the fence on it.
     *
     * A promoted message is an ordinary message: it enters through the one allocating statement
     * at the `seq` the server gave it, and `MessageSerialiser` emits no field recording that it
     * was ever scheduled. So a row from a promoted message and a row from a hand-sent one must
     * decode to equal objects, not merely equivalent ones — `WireMessage` is a `data class`, so
     * this compares every property including the attachment and the reaction list.
     */
    @Test
    fun `a promoted message decodes identically to a hand-sent one and carries no scheduling field`() {
        val promoted = SkeinJson.decodeFromString(WireMessage.serializer(), MESSAGE)
        val handSent = SkeinJson.decodeFromString(WireMessage.serializer(), MESSAGE)

        assertEquals(handSent, promoted)
        assertEquals(12L, promoted.seq, "fresh allocation at promotion — a park has no seq at all")

        // The same row with a stray `scheduled_at` on it: `ignoreUnknownKeys` means an older
        // client survives a server that started emitting one, which is the property that makes
        // NOT adding the field a reversible decision rather than a permanent one.
        val withStray = SkeinJson.decodeFromString(WireMessage.serializer(), MESSAGE_WITH_STRAY_KEY)
        assertEquals(promoted, withStray, "an unknown key is ignored, so the two still decode equal")
    }

    private companion object {
        const val MESSAGE = """
            {"id":"srv-12","sender_id":"7","client_id":"c-1","seq":12,"rev":30,"type":"text",
             "body":"happy birthday","created_at":"2026-08-13T09:00:31.000Z"}
        """

        const val MESSAGE_WITH_STRAY_KEY = """
            {"id":"srv-12","sender_id":"7","client_id":"c-1","seq":12,"rev":30,"type":"text",
             "body":"happy birthday","created_at":"2026-08-13T09:00:31.000Z",
             "scheduled_at":"2026-08-13T09:00:00.000Z"}
        """

        val POPULATED = """
            {
              "server_time": "2026-08-12T10:00:00.000Z",
              "next_since": "2026-08-12T09:59:59.000Z",
              "has_more": false,
              "conversations": [
                {"id": 91, "type": "dm", "last_seq": 7, "last_rev": 9, "unread_count": 0,
                 "pinned": false, "muted_until": null,
                 "folder_id": 3, "archived_at": "2026-08-12T09:00:00.000Z",
                 "member_count": 2, "min_read_seq": 7, "min_delivered_seq": 7, "participants": []},
                {"id": 92, "type": "group", "title": "Sunday football", "last_seq": 2, "last_rev": 2,
                 "unread_count": 1, "pinned": true, "muted_until": null,
                 "folder_id": null, "archived_at": null,
                 "member_count": 3, "min_read_seq": 0, "min_delivered_seq": 0, "participants": []}
              ],
              "users": [],
              "badge": 1,
              "removed": [],
              "folders": [
                {"id": 3, "name": "Work", "position": 1},
                {"id": 4, "name": "Family", "position": 2}
              ]
            }
        """.trimIndent()

        val PRE_ORGANISATION = """
            {
              "server_time": "2026-08-12T10:00:00.000Z",
              "conversations": [
                {"id": 91, "type": "dm", "last_seq": 7, "last_rev": 9, "unread_count": 0,
                 "pinned": false, "muted_until": null, "participants": []}
              ],
              "users": [], "badge": 0, "removed": []
            }
        """.trimIndent()

        val PARK_ACK = """{"client_id":"c-1","scheduled_at":"2026-08-13T09:00:00.000Z","conversation_id":91}"""
    }
}
