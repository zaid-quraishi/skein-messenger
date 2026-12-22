package chat.skein.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The whole of [SkeinWallpapers.resolve].
 *
 * Two rules, and both are about what a stored value means rather than about what is drawn.
 * Override beats default beats none, so a conversation the user has decided about wins over one
 * they have not.
 */
class WallpaperResolutionTest {

    private val first = SkeinWallpapers.ALL.first()
    private val second = SkeinWallpapers.ALL[1]

    @Test
    fun `the conversation override wins over the global default`() {
        assertEquals(second, SkeinWallpapers.resolve(conversationWallpaperId = second.id, globalDefaultId = first.id))
    }

    @Test
    fun `the global default applies where the conversation has no override`() {
        assertEquals(first, SkeinWallpapers.resolve(conversationWallpaperId = null, globalDefaultId = first.id))
    }

    @Test
    fun `neither level set means no background, which is today's appearance`() {
        assertNull(SkeinWallpapers.resolve(conversationWallpaperId = null, globalDefaultId = null))
    }

    @Test
    fun `an unrecognised override falls through to the default rather than throwing`() {
        assertEquals(
            first,
            SkeinWallpapers.resolve(conversationWallpaperId = "aurora-from-a-later-build", globalDefaultId = first.id),
            "an id this build cannot draw must not hide a default it can",
        )
    }

    @Test
    fun `an unrecognised id at either level with nothing behind it resolves to no background`() {
        assertNull(SkeinWallpapers.resolve(conversationWallpaperId = "removed-in-a-later-build", globalDefaultId = null))
        assertNull(SkeinWallpapers.resolve(conversationWallpaperId = null, globalDefaultId = "never-existed"))
        assertNull(SkeinWallpapers.resolve(conversationWallpaperId = "", globalDefaultId = ""))
    }

    @Test
    fun `byId is the only lookup and it answers null rather than raising`() {
        assertEquals(first, SkeinWallpapers.byId(first.id))
        assertNull(SkeinWallpapers.byId(null))
        assertNull(SkeinWallpapers.byId("not-an-option"))
    }

    @Test
    fun `a one-stop option is a solid and a two-stop option is a gradient, read through one accessor`() {
        SkeinWallpapers.ALL.forEach {
            assertEquals(it.light, it.stopsFor(darkTheme = false))
            assertEquals(it.dark, it.stopsFor(darkTheme = true))
        }
    }
}
