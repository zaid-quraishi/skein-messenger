package chat.skein.data

import chat.skein.db.SkeinDb
import chat.skein.platform.JvmPlatform
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The system-message body parser and its roster effects.
 *
 * Every fixture is literal JSON, deliberately: encoding a [SystemEvent] instead would prove
 * nothing, because `SkeinJson` sets `explicitNulls = false` and `encodeDefaults`, so the exact
 * absences this parser must tolerate would never appear in the fixture at all. The
 * `t`-is-omitted case in particular is a real server behaviour, not a hypothetical — the key
 * is dropped entirely when an operation has no targets.
 */
class SystemEventTest {

    private fun db(): SkeinDb = SkeinDb(JvmPlatform().sqlDriver())

    private fun system(seq: Long, body: String) = LocalMessage(
        localId = "srv-$seq",
        serverId = "srv-$seq",
        conversationId = "g1",
        senderId = null,
        parentId = null,
        seq = seq,
        rev = seq,
        type = "system",
        body = body,
        createdAt = 1_000,
        editedAt = null,
        deletedAt = null,
    )

    private fun SkeinDb.seed(vararg userIds: String) {
        conversationQueries.insertStubIfAbsent("g1", "group")
        userIds.forEach { participantQueries.upsertRosterMember("g1", it, "member", 1L) }
    }

    private fun SkeinDb.roster() = participantQueries.byConversation("g1").executeAsList().associateBy { it.user_id }

    // --- the parse ------------------------------------------------------------

    @Test
    fun `every kind parses`() {
        val bodies = mapOf(
            "group_created" to """{"k":"group_created","a":7,"v":"Sunday football"}""",
            "member_added" to """{"k":"member_added","a":7,"t":[42,55,61]}""",
            "member_removed" to """{"k":"member_removed","a":7,"t":[55]}""",
            "member_left" to """{"k":"member_left","a":42}""",
            "member_promoted" to """{"k":"member_promoted","a":7,"t":[42],"r":"admin"}""",
            "member_demoted" to """{"k":"member_demoted","a":7,"t":[42],"r":"member"}""",
            "title_changed" to """{"k":"title_changed","a":7,"v":"Sunday football ⚽"}""",
            "avatar_changed" to """{"k":"avatar_changed","a":7}""",
            "timer_changed" to """{"k":"timer_changed","a":7,"v":"86400"}""",
            "member_joined" to """{"k":"member_joined","a":42}""",
            "description_changed" to """{"k":"description_changed","a":7}""",
            "permissions_changed" to """{"k":"permissions_changed","a":7,"v":"members_can_send=off"}""",
        )
        bodies.forEach { (kind, body) ->
            val event = assertNotNull(SystemEvent.parse(body), "$kind must parse")
            assertEquals(kind, event.kind)
            assertTrue(event.known, "$kind is in the vocabulary")
        }
        assertEquals(SystemEvent.KINDS.size, bodies.size, "the vocabulary and the fixtures must not drift apart")
    }

    /**
     * The server OMITS `t` when there are no targets, so the parser defaults it — that is what
     * keeps "always an array, one branch fewer on both sides" true on this side too.
     */
    @Test
    fun `a body with no t defaults to an empty target list`() {
        val event = assertNotNull(SystemEvent.parse("""{"k":"member_left","a":42}"""))
        assertEquals(emptyList(), event.targets)
        assertEquals("42", event.actor)
    }

    /**
     * Ids arrive as JSON numbers and are modelled as String, which is the entire reason
     * `SkeinJson.isLenient` is set.
     */
    @Test
    fun `numeric ids decode into string ids`() {
        val event = assertNotNull(SystemEvent.parse("""{"k":"member_added","a":7,"t":[42,55]}"""))
        assertEquals("7", event.actor)
        assertEquals(listOf("42", "55"), event.targets)
    }

    /** A null actor means the server acted — succession promotes with no human actor. */
    @Test
    fun `a null actor parses as the server acting`() {
        val event = assertNotNull(SystemEvent.parse("""{"k":"member_promoted","a":null,"t":[42]}"""))
        assertNull(event.actor)
        assertEquals("admin", event.roleFor, "the role is derivable from the kind when `r` is absent")
    }

    @Test
    fun `an unknown kind parses but is not known`() {
        val event = assertNotNull(SystemEvent.parse("""{"k":"member_approved","a":7,"t":[42]}"""))
        assertEquals("member_approved", event.kind)
        assertTrue(!event.known)
    }

    @Test
    fun `a malformed or empty body is null rather than a throw`() {
        assertNull(SystemEvent.parse(null))
        assertNull(SystemEvent.parse(""))
        assertNull(SystemEvent.parse("not json at all {{{"))
        assertNull(SystemEvent.parse("""{"a":7}"""), "no `k`, no event")
    }

    // --- the roster effects ---------------------------------------------------

    @Test
    fun `member_added inserts every target as a member`() {
        val db = db()
        db.seed("7")

        db.applySystemEvents("g1", listOf(system(2, """{"k":"member_added","a":7,"t":[42,55]}""")), now = 500)

        assertEquals(setOf("7", "42", "55"), db.roster().keys)
        assertEquals("member", assertNotNull(db.roster()["42"]).role)
    }

    @Test
    fun `member_removed and member_left drop the right row`() {
        val db = db()
        db.seed("7", "42", "55")

        db.applySystemEvents(
            "g1",
            listOf(
                system(2, """{"k":"member_removed","a":7,"t":[55]}"""),
                system(3, """{"k":"member_left","a":42}"""),
            ),
            now = 500,
        )

        assertEquals(setOf("7"), db.roster().keys)
    }

    @Test
    fun `promote and demote set the role, deriving it from the kind when r is absent`() {
        val db = db()
        db.seed("7", "42")

        db.applySystemEvents("g1", listOf(system(2, """{"k":"member_promoted","a":null,"t":[42]}""")), now = 500)
        assertEquals("admin", assertNotNull(db.roster()["42"]).role)

        db.applySystemEvents("g1", listOf(system(3, """{"k":"member_demoted","a":7,"t":[42]}""")), now = 500)
        assertEquals("member", assertNotNull(db.roster()["42"]).role)
    }

    /**
     * Batch order is `rev` order, not `seq` order — an edit at seq 12 can follow a new message
     * at seq 501. Replaying membership in arrival order would resurrect a departed member, so
     * [applySystemEvents] sorts.
     */
    @Test
    fun `roster effects are applied in seq order regardless of batch order`() {
        val db = db()
        db.seed("7")

        db.applySystemEvents(
            "g1",
            listOf(
                system(9, """{"k":"member_removed","a":7,"t":[42]}"""),
                system(4, """{"k":"member_added","a":7,"t":[42]}"""),
            ),
            now = 500,
        )

        assertEquals(setOf("7"), db.roster().keys, "added at 4 then removed at 9 — the removal is the later truth")
    }

    /**
     * The forward-compatibility rule, at the store: an unrecognised kind changes no roster
     * state and is never an error.
     */
    @Test
    fun `an unknown kind leaves the roster untouched and does not throw`() {
        val db = db()
        db.seed("7", "42")

        db.applySystemEvents(
            "g1",
            listOf(
                system(2, """{"k":"member_approved","a":7,"t":[99]}"""),
                system(3, """{"k":"something_from_2027","t":[42]}"""),
                system(4, "not json at all"),
            ),
            now = 500,
        )

        assertEquals(setOf("7", "42"), db.roster().keys)
    }

    @Test
    fun `the group-info kinds take nobody out of the roster`() {
        val db = db()
        db.seed("7", "42")

        db.applySystemEvents(
            "g1",
            listOf(
                system(2, """{"k":"member_joined","a":7}"""),
                system(3, """{"k":"description_changed","a":7}"""),
                system(4, """{"k":"permissions_changed","a":7,"v":"members_can_send=off"}"""),
            ),
            now = 500,
        )

        assertEquals(setOf("7", "42"), db.roster().keys)
        assertEquals("member", assertNotNull(db.roster()["42"]).role)
    }

    /** Non-system rows never reach the roster, and a pending row has no `seq` to order by. */
    @Test
    fun `ordinary messages are ignored`() {
        val db = db()
        db.seed("7")

        val text = system(2, """{"k":"member_added","a":7,"t":[42]}""").copy(type = "text")
        val pending = system(3, """{"k":"member_added","a":7,"t":[55]}""").copy(seq = null)
        db.applySystemEvents("g1", listOf(text, pending), now = 500)

        assertEquals(setOf("7"), db.roster().keys)
    }

    /**
     * `member_count` has two authoritative sources — the delta aggregate and the roster
     * snapshot — and the log is not allowed to become a third. Before the first snapshot the
     * local set is only the requester, so a count re-derived here would overwrite a correct
     * server value with a wrong smaller one.
     */
    @Test
    fun `the log does not touch member_count`() {
        val db = db()
        db.seed("7")
        db.conversationQueries.setMemberCount(500, "g1")

        db.applySystemEvents("g1", listOf(system(2, """{"k":"member_added","a":7,"t":[42]}""")), now = 500)

        assertEquals(500L, db.conversationQueries.byId("g1").executeAsOne().member_count)
    }
}
