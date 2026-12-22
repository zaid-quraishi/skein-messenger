package chat.skein.android

import chat.skein.data.inviteCodeFrom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DeepLinksTest {

    @Test
    fun `conversation link still resolves to the conversation`() {
        assertEquals(
            DeepLinks.Target.Conversation("c-123"),
            DeepLinks.resolve("skein", "c", listOf("c-123")),
        )
    }

    @Test
    fun `a linking url is a warning and never a confirmation`() {
        assertEquals(DeepLinks.Target.LinkWarning, DeepLinks.resolve("skein", "link", emptyList()))
    }

    /**
     * The heart of it: every shape an attacker could use to smuggle a code — in the path, in
     * several segments, in something that looks like a query already split off — lands on the
     * same fieldless target. Nothing submitted, nothing pre-filled.
     */
    @Test
    fun `a linking url carrying a code discards the code`() {
        val shapes = listOf(
            listOf("ABCD1234"),
            listOf("code", "ABCD1234"),
            listOf("confirm", "ABCD1234", "now"),
            listOf(""),
        )
        for (segments in shapes) {
            assertEquals(
                "a linking URL with segments $segments must resolve to the bare warning",
                DeepLinks.Target.LinkWarning,
                DeepLinks.resolve("skein", "link", segments),
            )
        }
    }

    /**
     * The type-level half of the same property, written as a test so it fails loudly if
     * `LinkWarning` ever gains a field: two warnings from completely different URLs must be
     * indistinguishable, which they can only be while the target carries nothing.
     */
    @Test
    fun `two linking urls with different codes are indistinguishable`() {
        assertEquals(
            DeepLinks.resolve("skein", "link", listOf("AAAA1111")),
            DeepLinks.resolve("skein", "link", listOf("BBBB2222")),
        )
    }

    @Test
    fun `a foreign scheme is not ours`() {
        assertNull(DeepLinks.resolve("https", "link", listOf("ABCD1234")))
        assertNull(DeepLinks.resolve(null, "link", emptyList()))
    }

    @Test
    fun `an unknown host does nothing`() {
        assertNull(DeepLinks.resolve("skein", "pair", listOf("ABCD1234")))
        assertNull(DeepLinks.resolve("skein", null, emptyList()))
    }

    @Test
    fun `a conversation link with no id does nothing`() {
        assertNull(DeepLinks.resolve("skein", "c", emptyList()))
        assertNull(DeepLinks.resolve("skein", "c", listOf("")))
    }

    // The host is passed explicitly throughout rather than left to `BuildConfig.WEB_HOST`, so
    // these assertions say what they mean on a machine that builds with `-Pskein.webHost=…`.

    @Test
    fun `a profile link on our own scheme opens the preview`() {
        assertEquals(
            DeepLinks.Target.UserPreview("asha"),
            DeepLinks.resolve("skein", "u", listOf("asha"), HOST),
        )
    }

    @Test
    fun `a profile link on our https host opens the preview`() {
        assertEquals(
            DeepLinks.Target.UserPreview("asha"),
            DeepLinks.resolve("https", HOST, listOf("app", "u", "asha"), HOST),
        )
    }

    /** Android lowercases a URI's host, but an Intent handed over directly need not have. */
    @Test
    fun `the https host is matched case-insensitively`() {
        assertEquals(
            DeepLinks.Target.UserPreview("asha"),
            DeepLinks.resolve("https", "Skein.Example", listOf("app", "u", "asha"), HOST),
        )
    }

    /**
     * The manifest's App Link filter already constrains what the system routes here. This is
     * the second fence, and it is the one that holds when an Intent is handed to this Activity
     * directly: another deployment's host — or an attacker's — is not ours to open.
     */
    @Test
    fun `another host is not ours however well-formed its path is`() {
        assertNull(DeepLinks.resolve("https", "evil.example", listOf("app", "u", "asha"), HOST))
        assertNull(DeepLinks.resolve("https", "skein.example.evil.example", listOf("app", "u", "asha"), HOST))
        assertNull(DeepLinks.resolve("https", null, listOf("app", "u", "asha"), HOST))
    }

    /** `http` is not registered and is not accepted: the App Link is an https claim. */
    @Test
    fun `plain http is not ours`() {
        assertNull(DeepLinks.resolve("http", HOST, listOf("app", "u", "asha"), HOST))
    }

    @Test
    fun `a malformed handle is ignored on both schemes`() {
        val bad = listOf("a__b", "_asha", "asha_", "a", "as.ha", "", "a".repeat(31))
        for (handle in bad) {
            assertNull(
                "skein://u/$handle must not resolve",
                DeepLinks.resolve("skein", "u", listOf(handle), HOST),
            )
            assertNull(
                "https://$HOST/app/u/$handle must not resolve",
                DeepLinks.resolve("https", HOST, listOf("app", "u", handle), HOST),
            )
        }
    }

    /** Exactly `/app/{u|join}/{value}`. A trailing or missing segment is a different URL. */
    @Test
    fun `only the two claimed app paths resolve`() {
        assertNull(DeepLinks.resolve("https", HOST, listOf("app", "u", "asha", "extra"), HOST))
        assertNull(DeepLinks.resolve("https", HOST, listOf("app", "u"), HOST))
        assertNull(DeepLinks.resolve("https", HOST, listOf("u", "asha"), HOST))
        assertNull(DeepLinks.resolve("https", HOST, listOf("app", "settings", "asha"), HOST))
        assertNull(DeepLinks.resolve("https", HOST, emptyList(), HOST))
    }

    /**
     * The same rule on our own scheme, which is where it was broken: `firstOrNull` accepted a
     * trailing segment, so `skein://u/asha/extra` opened a profile as an intent while
     * `ProfileLinks.usernameFromLink` — the scanner's parser, pinned by `ProfileLinksTest` —
     * refused the identical string and offered it as a pairing code. One string, one answer.
     */
    @Test
    fun `a trailing segment is not a profile link on our own scheme either`() {
        assertNull(DeepLinks.resolve("skein", "u", listOf("asha", "extra"), HOST))
        assertNull(DeepLinks.resolve("skein", "u", listOf("asha", ""), HOST))
        assertNull(DeepLinks.resolve("skein", "u", emptyList(), HOST))
    }

    @Test
    fun `an invite link carries its code to the join preview`() {
        assertEquals(
            DeepLinks.Target.JoinInvite("ABCDEFGH12"),
            DeepLinks.resolve("https", HOST, listOf("app", "join", "ABCDEFGH12"), HOST),
        )
        assertNull(DeepLinks.resolve("https", HOST, listOf("app", "join", "short"), HOST))
    }

    @Test
    fun `the paste field and the App Link agree on what a code is`() {
        val table = listOf(
            "8Xk2_qL0aB-3cD4eF5gH6i" to true, // what the server actually mints
            "ABCDEFGH12" to true, // the floor: eight characters of the alphabet
            "short" to false, // under the floor
            "" to false, // `/app/join/` with nothing after it
            "has spaces" to false, // a truncated paste
            "has/slash" to false, // a deeper path wearing the join prefix
            "punct.uation" to false, // outside base64url
        )

        for ((code, shaped) in table) {
            val pasted = inviteCodeFrom("https://$HOST/app/join/$code")
            val intent = DeepLinks.resolve("https", HOST, listOf("app", "join", code), HOST)
            assertEquals("the paste field on '$code'", shaped, pasted == code)
            assertEquals("the App Link on '$code'", shaped, intent == DeepLinks.Target.JoinInvite(code))
        }
    }

    @Test
    fun `no new path can carry a pairing code`() {
        assertEquals(DeepLinks.Target.LinkWarning, DeepLinks.resolve("skein", "link", listOf("ABCD1234"), HOST))
        assertNull(DeepLinks.resolve("https", HOST, listOf("app", "link"), HOST))
        assertNull(DeepLinks.resolve("https", HOST, listOf("app", "link", "ABCD1234"), HOST))
    }

    private companion object {
        /** What `skein.webHost` defaults to, written out so these tests do not depend on it. */
        const val HOST = "skein.example"
    }
}
