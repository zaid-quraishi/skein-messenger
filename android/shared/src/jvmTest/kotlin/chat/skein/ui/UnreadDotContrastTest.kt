package chat.skein.ui

import kotlin.test.Test
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class UnreadDotContrastTest {

    @Test
    fun `a muted dot is visible against the list in light and dark`() {
        for ((mode, colors) in listOf("light" to SkeinLightColors, "dark" to SkeinDarkColors)) {
            val ratio = contrastRatio(unreadDotColor(colors, muted = true), colors.background)
            assertTrue(ratio >= NON_TEXT_FLOOR, "$mode: the muted dot is %.2f:1 against the list, under 3:1".format(ratio))
        }
    }

    @Test
    fun `an alerting dot is visible too, and the muted one differs from it`() {
        for ((mode, colors) in listOf("light" to SkeinLightColors, "dark" to SkeinDarkColors)) {
            val ratio = contrastRatio(unreadDotColor(colors, muted = false), colors.background)
            assertTrue(ratio >= NON_TEXT_FLOOR, "$mode: the alerting dot is %.2f:1".format(ratio))
            assertNotEquals(unreadDotColor(colors, muted = false), unreadDotColor(colors, muted = true), "$mode: mute shows")
        }
    }

    private companion object {
        const val NON_TEXT_FLOOR = 3.0
    }
}
