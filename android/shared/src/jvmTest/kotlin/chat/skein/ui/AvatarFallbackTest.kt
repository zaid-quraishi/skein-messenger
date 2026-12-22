package chat.skein.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AvatarFallbackTest {

    /**
     * A subject with no avatar renders exactly what it rendered before avatars existed: two
     * initials from the display name, and the spool hashed from that same name.
     */
    @Test
    fun `a null avatar url renders today's initials and today's colour`() {
        val render = avatarRender("Asha Ravi", null)

        assertEquals("AR", render.initials)
        assertEquals(SkeinPalette.spoolFor("Asha Ravi"), render.spool)
        // A name with no avatar has always fallen back to "?" rather than to "#", and a group
        // with neither name nor avatar is the only way to reach either.
        assertEquals("?", avatarRender(null, null).initials)
        assertEquals("#", avatarRender("   ", "https://skein.test/api/v1/avatars/ab/u1").initials)
    }

    /**
     * A failed load is not a state this composable has: nothing here reads whether the image
     * arrived, so a subject whose bytes cannot be fetched renders the identical monogram to
     * the same subject before the request was issued — and there is no error field for a
     * screen to surface, which is what "no error is surfaced to the user" means in code.
     */
    @Test
    fun `a subject whose image fails to load renders the monogram and surfaces no error`() {
        val loading = avatarRender("Ravi", "https://skein.test/api/v1/avatars/ab/gone")
        val fallen = avatarRender("Ravi", null)

        assertEquals(fallen.initials, loading.initials)
        assertEquals(fallen.spool, loading.spool)
    }

    /**
     * The colour is identical before and after an image loads, because it is derived from the
     * name and the name does not change when bytes arrive. Asserted across the whole spool
     * rack rather than for one name, so a future derivation that reached for the URL — which
     * *would* recolour a row mid-scroll — fails here.
     */
    @Test
    fun `the colour is identical before and after an image loads`() {
        listOf("Asha", "Ravi Kumar", "Ola", "  Bo  ", "Zed", "Q", "Mira Sen", "Ines").forEach { name ->
            assertEquals(
                avatarRender(name, null).spool,
                avatarRender(name, "https://skein.test/api/v1/avatars/cd/$name").spool,
                "spool moved when an image arrived for $name",
            )
        }
    }

    /**
     * The Settings device row. A device is not a subject with a face, so it passes a literal
     * null — and a null reference is the whole of the fetch decision, so the row renders a
     * monogram and issues no request at all.
     */
    @Test
    fun `the device row renders a monogram with no fetch attempted`() {
        val render = avatarRender("Pixel 8", null)

        assertNull(render.imageUrl)
        assertEquals("P8", render.initials)
        // And the converse, so the assertion above is about null and not about everything: a
        // subject that does hold a reference fetches exactly that reference and no other.
        val own = "https://skein.test/api/v1/avatars/ab/9f2"
        assertEquals(own, avatarRender("Asha", own).imageUrl)
    }

    @Test
    fun `a word that starts with an emoji gives no initial and no half character`() {
        assertEquals("प", avatarRender("परिवार 👨‍👩‍👧", null).initials)
        assertEquals("?", avatarRender("🎉🎉", null).initials)
        assertEquals("AR", avatarRender("Asha 🌸 Ravi", null).initials)
    }
}
