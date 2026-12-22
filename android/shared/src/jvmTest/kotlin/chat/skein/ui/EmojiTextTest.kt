package chat.skein.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class EmojiTextTest {

    @Test
    fun `one cluster each for a skin tone, a family, a flag, a keycap and a heart`() {
        assertEquals(1, jumboEmojiCount("👍🏽"), "thumbs up, medium skin tone")
        assertEquals(1, jumboEmojiCount("👨‍👩‍👧"), "family, ZWJ-joined")
        assertEquals(1, jumboEmojiCount("🇮🇳"), "flag: India")
        assertEquals(1, jumboEmojiCount("1️⃣"), "keycap 1")
        assertEquals(1, jumboEmojiCount("❤️"), "red heart")
    }

    @Test
    fun `one to three emoji count, four do not`() {
        assertEquals(3, jumboEmojiCount("😂😂😂"))
        assertNull(jumboEmojiCount("😂😂😂😂"))
    }

    @Test
    fun `text beside an emoji is not jumbo, whitespace is ignored`() {
        assertNull(jumboEmojiCount("hi 😂"))
        assertEquals(1, jumboEmojiCount("  😂  "))
        assertNull(jumboEmojiCount(""))
        assertNull(jumboEmojiCount(null))
    }

    @Test
    fun `a long body of text is not decoded whole`() {
        val latin = "Hello " + "x".repeat(4_090)
        val devanagari = "नमस्ते " + "क".repeat(4_000)
        val before = codePointDecodes
        assertNull(jumboEmojiCount(latin))
        assertNull(jumboEmojiCount(devanagari))
        assertNull(jumboEmojiCount("😂 that was " + "funny ".repeat(600)))
        assertEquals(before, codePointDecodes, "no whole-body decode")
    }

    @Test
    fun `plain punctuation and arrows are not emoji`() {
        assertNull(jumboEmojiCount("–"), "en dash")
        assertNull(jumboEmojiCount("→"), "rightwards arrow")
        assertNull(jumboEmojiCount("7"), "a bare digit is not a keycap")
    }
}
