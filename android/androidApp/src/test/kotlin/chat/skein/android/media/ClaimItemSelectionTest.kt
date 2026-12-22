package chat.skein.android.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [firstClaimableItemIndex] on its own — a plain JVM test, like
 * [chat.skein.android.DeepLinksTest]: no `ClipData`/`ClipDescription` instance is needed,
 * because the fixed rule never indexes into one.
 */
class ClaimItemSelectionTest {

    @Test
    fun `the first item that carries a uri is picked`() {
        val hasUri = listOf(false, false, true, true)
        assertEquals(2, firstClaimableItemIndex(hasUri.size) { hasUri[it] })
    }

    @Test
    fun `the very first item is picked when it already carries a uri`() {
        assertEquals(0, firstClaimableItemIndex(3) { index -> index == 0 })
    }

    @Test
    fun `no item carrying a uri returns null, not a crash`() {
        assertNull(firstClaimableItemIndex(2) { false })
    }

    @Test
    fun `an empty clip returns null`() {
        assertNull(firstClaimableItemIndex(0) { error("must not be called for an empty item list") })
    }

    @Test
    fun `two non-media items against one declared type finds nothing, and does not throw`() {
        assertNull(firstClaimableItemIndex(itemCount = 2) { false })
    }
}
