package chat.skein.format

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The handle expression and the link parser.
 *
 * `a pairing payload is not a profile link`. The scanner has exactly one string to classify and
 * two things it could be, and the two overlap: a pairing code such as `ABCD1234` satisfies the
 * username expression on its own. If [ProfileLinks.usernameFromLink] ever grew a "bare handle"
 * arm, every linking QR in the product would start opening a stranger's profile instead of the
 * pairing confirmation — silently, on a path no compiler checks.
 */
class ProfileLinksTest {

    @Test
    fun `the link is web_url plus the app path plus the handle`() {
        assertEquals("https://skein.example/app/u/asha", ProfileLinks.link("https://skein.example", "asha"))
    }

    /**
     * The server rtrims `APP_URL` already; this is what keeps a mis-set one from doubling the
     * slash.
     */
    @Test
    fun `a trailing slash on web_url does not double`() {
        assertEquals("https://skein.example/app/u/asha", ProfileLinks.link("https://skein.example/", "asha"))
    }

    @Test
    fun `the users CHECK is what decides a handle`() {
        for (good in listOf("asha", "a_b", "Asha_99", "a".repeat(30))) {
            assertTrue(ProfileLinks.isUsername(good), "$good is a valid handle")
        }
        for (bad in listOf("", "a", "ab", "_asha", "9asha", "asha_", "a__b", "as.ha", "as ha", "a".repeat(31))) {
            assertFalse(ProfileLinks.isUsername(bad), "$bad is not a valid handle")
        }
    }

    @Test
    fun `an https profile link yields its handle`() {
        assertEquals("asha", ProfileLinks.usernameFromLink("https://skein.example/app/u/asha"))
        assertEquals("asha", ProfileLinks.usernameFromLink("  https://skein.example/app/u/asha  "))
        assertEquals("asha", ProfileLinks.usernameFromLink("https://skein.example/app/u/asha?utm_source=x"))
        assertEquals("asha", ProfileLinks.usernameFromLink("https://skein.example/app/u/asha#top"))
        assertEquals("asha", ProfileLinks.usernameFromLink("http://localhost:5173/app/u/asha"))
    }

    /** The fallback that works on a handset whose App Link verification never ran. */
    @Test
    fun `the skein scheme link yields its handle`() {
        assertEquals("asha", ProfileLinks.usernameFromLink("skein://u/asha"))
        assertEquals("asha", ProfileLinks.usernameFromLink("SKEIN://u/asha"))
        /* A query and a fragment are cut on this arm too. */
        assertEquals("asha", ProfileLinks.usernameFromLink("skein://u/asha?utm=x"))
        assertEquals("asha", ProfileLinks.usernameFromLink("skein://u/asha#top"))
    }

    @Test
    fun `the path is anchored and a trailing slash is not a handle`() {
        for (link in listOf(
            "https://skein.example/app/u/asha/",
            "https://skein.example/help/app/u/mallory",
            "https://skein.example/app/u/asha/extra/",
            "skein://u/asha/",
            // A path is case-sensitive, on both clients.
            "https://skein.example/APP/U/asha",
        )) {
            assertNull(ProfileLinks.usernameFromLink(link), "$link must not yield a handle")
        }
    }

    /**
     * THE SCANNER'S DISAMBIGUATION. A pairing code is a valid handle by shape, so nothing but
     * "it must look like a link" separates the two — and pairing must keep working.
     */
    @Test
    fun `a pairing payload is not a profile link`() {
        for (payload in listOf("ABCD1234", "ABCD-EFGH", "asha", "@asha", "skein://link?code=ABCD1234")) {
            assertNull(ProfileLinks.usernameFromLink(payload), "$payload must not classify as a profile link")
        }
    }

    @Test
    fun `a malformed handle in a link is ignored`() {
        for (link in listOf(
            "https://skein.example/app/u/a__b",
            "https://skein.example/app/u/_asha",
            "https://skein.example/app/u/",
            "https://skein.example/app/u/asha/extra",
            "https://skein.example/app/join/ABCDEFGH",
            "https://skein.example/u/asha",
            "https://skein.example",
            "not a url at all",
            "",
        )) {
            assertNull(ProfileLinks.usernameFromLink(link), "$link must not yield a handle")
        }
    }
}
