package chat.skein.data

import kotlin.test.Test
import kotlin.test.assertEquals

/** The invite link's two directions. */
class InviteLinkTest {

    private val code = "8Xk2_qL0aB-3cD4eF5gH6i"

    @Test
    fun `a link's code is extracted only when the path is exactly the join path`() {
        val table = listOf(
            // input to what it is
            Triple("https://skein.example/app/join/$code", code, "the link both clients build"),
            Triple("http://10.0.2.2:8000/app/join/$code", code, "a dev origin with a port"),
            Triple("https://skein.example/app/join/$code?from=sms", code, "a link a messaging app appended to"),
            Triple("https://skein.example/app/join/$code#x", code, "a link with a fragment"),
            Triple("HTTPS://skein.example/app/join/$code", code, "an upper-case scheme"),
            Triple(code, code, "a bare code, which the field still accepts"),
            Triple("  $code  ", code, "a bare code with the paste's whitespace"),
        )

        table.forEach { (input, expected, what) ->
            assertEquals(expected, inviteCodeFrom(input), what)
        }
    }

    @Test
    fun `every other shape comes back untouched for the server to refuse`() {
        val table = listOf(
            "skein://link?code=123456" to "a device-PAIRING code, which must never reach the join endpoint",
            "https://skein.example/app/link?code=123456" to "the same pairing code wearing an https URL",
            "https://skein.example/app/join/short" to "too few characters to be a minted code",
            "https://skein.example/app/join/$code/extra" to "a trailing segment, so the path is not the join path",
            "https://skein.example/app/join/$code/" to "a trailing slash, refused exactly as the browser refuses it",
            "https://skein.example/app/joins/$code" to "a path that merely starts like the join path",
            "https://skein.example/" to "an origin with no path at all",
            "/app/join/$code" to "a path with no URL around it",
            "" to "an empty field",
        )

        table.forEach { (input, what) ->
            assertEquals(input.trim(), inviteCodeFrom(input), what)
        }
    }

    /**
     * The forward direction. `web_url` is trimmed of its trailing slash server-side already,
     * so the third row is belt-and-braces against a hand-configured `APP_URL` — a doubled
     * slash produces a path the browser's parser does not match, which is a link nobody can
     * open.
     */
    @Test
    fun `the link is the origin plus the join path plus the code`() {
        assertEquals("https://skein.example/app/join/$code", inviteLinkFor("https://skein.example", code))
        assertEquals("https://skein.example/app/join/$code", inviteLinkFor("https://skein.example/", code))
        assertEquals("https://skein.example/app/join/$code", inviteLinkFor("  https://skein.example  ", code))
    }

    /**
     * A `/config` that could not be read leaves the section showing the bare code rather than
     * nothing: it still joins, because the paste field on both clients takes one.
     */
    @Test
    fun `an unknown origin degrades to the bare code`() {
        assertEquals(code, inviteLinkFor(null, code))
        assertEquals(code, inviteLinkFor("", code))
        assertEquals(code, inviteLinkFor("   ", code))
    }

    /** What the phone shows and what the phone accepts back are the same string. */
    @Test
    fun `a built link parses back to the code it was built from`() {
        assertEquals(code, inviteCodeFrom(inviteLinkFor("https://skein.example", code)))
    }
}
