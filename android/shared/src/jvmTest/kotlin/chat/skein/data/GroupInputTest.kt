package chat.skein.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The client-side pre-flight for a group's title and avatar.
 *
 * These mirror the server's rules so the common mistakes cost a keystroke instead of a round
 * trip.
 */
class GroupInputTest {

    @Test
    fun `an empty, whitespace-only or zero-width-only title is refused`() {
        assertNotNull(GroupTitle.validate(""))
        assertNotNull(GroupTitle.validate("   "))
        assertNotNull(GroupTitle.validate("\u200B\u200C\uFEFF"))
        assertNotNull(GroupTitle.validate("\t\n "))
    }

    /**
     * A title renders on ONE line, which is why a line break is refused rather than collapsed
     * — the server refuses too rather than silently rewriting what was typed.
     */
    @Test
    fun `a title containing a line break is refused rather than collapsed`() {
        assertNotNull(GroupTitle.validate("Sunday\nfootball"))
        assertNotNull(GroupTitle.validate("Sunday\r\nfootball"))
    }

    /** Exactly 120 code points is accepted; 121 is refused, and nothing is truncated. */
    @Test
    fun `the boundary is 120 code points and an over-length title is refused not truncated`() {
        val at = "a".repeat(GroupTitle.MAX_CODE_POINTS)
        val over = "a".repeat(GroupTitle.MAX_CODE_POINTS + 1)

        assertNull(GroupTitle.validate(at))
        assertNotNull(GroupTitle.validate(over))
        assertEquals(over, GroupTitle.normalise(over), "normalise trims; it never shortens")
    }

    @Test
    fun `an astral emoji costs one code point and not two`() {
        val ball = "🏈"
        val emoji = ball.repeat(GroupTitle.MAX_CODE_POINTS)
        assertEquals(GroupTitle.MAX_CODE_POINTS * 2, emoji.length, "…which is what makes the naive check wrong")
        assertNull(GroupTitle.validate(emoji))
        assertNotNull(GroupTitle.validate(emoji + ball))
    }

    @Test
    fun `a title is trimmed exactly as the server trims it`() {
        assertEquals("Sunday football", GroupTitle.normalise("  Sunday football  "))
        assertNull(GroupTitle.validate("  Sunday football  "))
    }

    // --- the avatar ------------------------------------------------------------

    /**
     * Blank means "no avatar", which the server models as an explicit null — never an error,
     * because clearing is a legitimate operation.
     */
    @Test
    fun `a blank avatar clears rather than failing`() {
        assertNull(GroupAvatar.validate(""))
        assertNull(GroupAvatar.normalise("   "))
    }

    @Test
    fun `a relative reference is refused and an absolute one accepted`() {
        assertNotNull(GroupAvatar.validate("images/team.png"))
        assertNotNull(GroupAvatar.validate("example.com/team.png"))
        assertNull(GroupAvatar.validate("https://example.com/team.png"))
    }

    @Test
    fun `the length bound is 2048 characters`() {
        val long = "https://example.com/" + "a".repeat(GroupAvatar.MAX_LENGTH)
        assertNotNull(GroupAvatar.validate(long))
        assertNull(GroupAvatar.validate("https://example.com/" + "a".repeat(GroupAvatar.MAX_LENGTH - 20)))
    }
}
