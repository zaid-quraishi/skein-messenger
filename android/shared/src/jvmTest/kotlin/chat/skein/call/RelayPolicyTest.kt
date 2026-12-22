package chat.skein.call

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RelayPolicyTest {

    private val real = CallMediaPlatform.IceConfig(
        username = "1780000000:u7",
        credential = "hmac",
        uris = listOf("stun:turn.skein.example:3478", "turn:turn.skein.example:3478?transport=udp"),
    )

    @Test
    fun `off is unchanged behaviour - the credentials are used and no policy is forced`() {
        val plan = assertIs<RelayPolicy.Plan.Open>(RelayPolicy.plan(relayOnly = false, fetched = real))

        assertEquals(real.uris, plan.ice.uris)
        assertFalse(plan.ice.relayOnly, "nothing is forced when the setting is off")
    }

    @Test
    fun `off with no credentials at all still opens, host-only`() {
        val plan = assertIs<RelayPolicy.Plan.Open>(RelayPolicy.plan(relayOnly = false, fetched = null))

        assertTrue(plan.ice.uris.isEmpty())
        assertFalse(plan.ice.relayOnly)
    }

    @Test
    fun `on with a usable relay opens relay-only`() {
        val plan = assertIs<RelayPolicy.Plan.Open>(RelayPolicy.plan(relayOnly = true, fetched = real))

        assertTrue(plan.ice.relayOnly, "the policy the media seam carries to libwebrtc")
        assertEquals(real.uris, plan.ice.uris, "the servers are untouched; only the transport policy changes")
        assertEquals(real.username, plan.ice.username)
        assertEquals(real.credential, plan.ice.credential)
    }

    /**
     * The fail-fast branch, and the reason this file exists: a failed `turnCredentials()`
     * while the setting is on must NOT become an open with an empty list, which is a direct
     * call wearing the setting's badge.
     */
    @Test
    fun `on with a failed credential fetch refuses to open anything`() {
        assertEquals(RelayPolicy.Plan.Unavailable, RelayPolicy.plan(relayOnly = true, fetched = null))
    }

    /**
     * A successful fetch is not the same as a relay. Each of these answered — with a STUN-only
     * server, or with a relay this device cannot allocate on — and each is unusable under a
     * RELAY policy, which would gather no candidate at all and leave the call ringing until it
     * timed out. Refusing at once says the same thing, in time for the user to hear it.
     */
    @Test
    fun `on with credentials that name no usable relay refuses too`() {
        val stunOnly = real.copy(uris = listOf("stun:turn.skein.example:3478"))
        val noServers = real.copy(uris = emptyList())
        val noUser = real.copy(username = null)
        val noSecret = real.copy(credential = "")

        assertEquals(RelayPolicy.Plan.Unavailable, RelayPolicy.plan(relayOnly = true, fetched = stunOnly), "stun relays nothing")
        assertEquals(RelayPolicy.Plan.Unavailable, RelayPolicy.plan(relayOnly = true, fetched = noServers), "no server at all")
        assertEquals(RelayPolicy.Plan.Unavailable, RelayPolicy.plan(relayOnly = true, fetched = noUser), "cannot allocate")
        assertEquals(RelayPolicy.Plan.Unavailable, RelayPolicy.plan(relayOnly = true, fetched = noSecret), "cannot allocate")
    }

    /**
     * URI schemes are case-insensitive; a privacy switch must not hinge on which case this
     * server happens to emit today. `turns:` is a relay as much as `turn:`.
     */
    @Test
    fun `a relay is recognised whatever the case, over TLS as well`() {
        val shouted = real.copy(uris = listOf("TURN:turn.skein.example:3478"))
        val tls = real.copy(uris = listOf("turns:turn.skein.example:5349?transport=tcp"))

        assertIs<RelayPolicy.Plan.Open>(RelayPolicy.plan(relayOnly = true, fetched = shouted))
        assertIs<RelayPolicy.Plan.Open>(RelayPolicy.plan(relayOnly = true, fetched = tls))
    }

    /**
     * The predicate on its own, because it now has a second caller no JVM test can reach:
     * `AndroidCallMedia` attaches the username and password to exactly the URIs this returns
     * true for. That is the whole reason it is public.
     */
    @Test
    fun `a relay uri is any turn scheme in any case, and never a stun one`() {
        assertTrue(RelayPolicy.isRelayUri("turn:turn.skein.example:3478?transport=udp"))
        assertTrue(RelayPolicy.isRelayUri("turns:turn.skein.example:5349?transport=tcp"))
        assertTrue(RelayPolicy.isRelayUri("TURN:turn.skein.example:3478"), "RFC 3986 §3.1")
        assertTrue(RelayPolicy.isRelayUri("TURNS:turn.skein.example:5349"))
        assertFalse(RelayPolicy.isRelayUri("stun:turn.skein.example:3478"), "stun relays nothing")
        assertFalse(RelayPolicy.isRelayUri(""))
    }

    /**
     * The reason the controller writes into `CallState.Ended` and `CallScreen` matches on.
     * Pinned as a value because a typo in either spelling would silently fall through to "Call
     * ended" — the one wording that would tell the user nothing went wrong.
     */
    @Test
    fun `the ending reason is one named word, not a literal in two files`() {
        assertEquals("relay_unavailable", RelayPolicy.UNAVAILABLE_REASON)
    }

    /** The shared table, and the reason this file grew a JSON loader. */
    @Test
    fun `the relay fixture holds exactly the cases both clients have agreed to`() {
        assertEquals(FIXTURE_CASES, cases.size, "grow the constant here AND in call-relay.test.ts, or the tripwire is half-armed")
    }

    @Test
    fun `every shared case decides the same way here as it does in the browser`() {
        for (case in cases) {
            val fetched = CallMediaPlatform.IceConfig(case.username, case.credential, case.uris)
            val plan = RelayPolicy.plan(relayOnly = true, fetched = fetched)

            if (case.usable) {
                val open = assertIs<RelayPolicy.Plan.Open>(plan, case.why)
                assertTrue(open.ice.relayOnly, case.why)
            } else {
                assertEquals(RelayPolicy.Plan.Unavailable, plan, case.why)
            }
        }
    }

    /**
     * The other arm over the same table: with the setting off nothing is ever refused, whatever
     * the credentials look like.
     */
    @Test
    fun `no shared case refuses anything while the setting is off`() {
        for (case in cases) {
            val fetched = CallMediaPlatform.IceConfig(case.username, case.credential, case.uris)
            val open = assertIs<RelayPolicy.Plan.Open>(RelayPolicy.plan(relayOnly = false, fetched = fetched), case.why)

            assertFalse(open.ice.relayOnly, case.why)
        }
    }

    @Serializable
    private data class Fixture(val cases: List<FixtureCase>)

    @Serializable
    private data class FixtureCase(
        val username: String,
        val credential: String,
        val uris: List<String>,
        val usable: Boolean,
        /** What a failing assertion prints: the rule that broke, which beats an array index. */
        val why: String,
    )

    private companion object {
        const val FIXTURE_CASES = 13

        val cases: List<FixtureCase> = Json.decodeFromString<Fixture>(fixtureFile().readText()).cases

        /**
         * The fixture, from the path Gradle points at (`shared/build.gradle.kts`). The file at
         * the repo root and not a copy: one contract, two clients. It fails loudly when the
         * property is absent rather than skipping, so a run that bypasses Gradle cannot report
         * green over zero cases.
         */
        fun fixtureFile(): File {
            val dir = requireNotNull(System.getProperty("skein.fixtures")) {
                "skein.fixtures is unset. Run through Gradle (`:shared:jvmTest`), which points it at tests/fixtures."
            }
            return File(dir, "relay.json").also {
                require(it.isFile) { "the shared relay fixture is missing at ${it.absolutePath}" }
            }
        }
    }
}
