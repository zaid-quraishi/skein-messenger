package chat.skein.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import java.text.Bidi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The single styling pass: formatting runs and mention runs over one body.
 *
 * `MarkdownTest` proves the grammar against the shared fixture; this proves the composition,
 * which the fixture cannot see. The bug it exists to catch is a specific one: `mentionRuns`
 * returns ranges into the string it is handed, and the string on screen is the body with the
 * paired markers removed — so a mention pass fed the raw body highlights the wrong characters,
 * by exactly the number of markers the parser stripped, and does it silently.
 */
class StyledBodyTest {

    @Test
    fun `a handle inside a bold span is drawn no lighter than the words around it`() {
        // The defect this replaces was invisible to "two spans cover the handle": two
        // `SpanStyle`s setting `fontWeight` over the same characters cannot both apply — the
        // later one wins — so a fixed SemiBold over a handle inside a BOLD run resolved to W600
        // against its W700 neighbours, the mention pass DE-emphasising the one token it exists
        // to emphasise. The assertion is therefore the RESOLVED weight over the handle rather
        // than the number of spans over it, which is the thing a reader actually sees.
        val styled = styledBody("*hi @asha*", GROUND)

        assertEquals("hi @asha", styled.text, "the markers are gone from what is drawn")
        assertEquals(FontWeight.Bold, weightAt(styled, styled.text.indexOf("@asha")), "the handle")
        assertEquals(FontWeight.Bold, weightAt(styled, 0), "and the word beside it, at the same weight")
    }

    @Test
    fun `a handle in an unstyled run carries the mention pass's own weight`() {
        val styled = styledBody("hi @asha", GROUND)

        assertEquals(FontWeight.SemiBold, weightAt(styled, styled.text.indexOf("@asha")))
        assertEquals(null, weightAt(styled, 0), "and an ordinary word carries no weight span at all")
    }

    @Test
    fun `a handle that straddles a run boundary is emboldened along its whole length`() {
        // `*@bob*_smith` parses to `B[@bob]` then `_smith` — the closing `*` is followed by
        // `_`, which is a closing flank — and what the reader sees is one handle, `@bob_smith`.
        // The mention pass therefore runs over the JOINED text and its ranges are cut at the
        // run boundaries; a pass run PER RUN finds the handle in neither half, which is how
        // this client and the web came to render one body two ways. The shared fixture cannot
        // see it: the fixture describes `parse()`, and this is the composition on top of it.
        val styled = styledBody("*@bob*_smith", GROUND)

        assertEquals("@bob_smith", styled.text)
        assertEquals(FontWeight.Bold, weightAt(styled, 0), "inside the bold run, the run's own weight")
        assertEquals(FontWeight.SemiBold, weightAt(styled, "@bob_smith".lastIndex), "and past its edge, the mention's")
    }

    @Test
    fun `the mention span lands on the handle and not where it sat in the raw body`() {
        // `_@asha_` is the trap in one line: in the BODY the handle starts at index 1, in the
        // drawn text it starts at 0. A pass fed the body would highlight "asha" and the
        // closing marker's old seat instead of the handle.
        val styled = styledBody("_@asha_", GROUND)

        assertEquals("@asha", styled.text)
        val mention = styled.spanStyles.single { it.item.fontWeight == FontWeight.SemiBold }
        assertEquals(0, mention.start)
        assertEquals("@asha".length, mention.end)
    }

    @Test
    fun `each marker produces its own attribute and mono produces a face and a ground`() {
        assertEquals(FontStyle.Italic, styledBody("_x_", GROUND).spanStyles.single().item.fontStyle)
        assertEquals(TextDecoration.LineThrough, styledBody("~x~", GROUND).spanStyles.single().item.textDecoration)

        val mono = styledBody("`x`", GROUND).spanStyles.single().item
        assertEquals(FontFamily.Monospace, mono.fontFamily)
        assertEquals(GROUND, mono.background, "the ground is the caller's content colour, never a fixed tint")
        assertNotNull(mono.fontFamily)
    }

    @Test
    fun `a body with nothing to style carries no spans at all`() {
        val styled = styledBody("2*3 and a plain sentence", GROUND)

        assertEquals("2*3 and a plain sentence", styled.text, "an unmatched marker is kept as typed")
        assertTrue(styled.spanStyles.isEmpty(), "the common body allocates no span")
    }

    @Test
    fun `an override before a link cannot reverse how the link reads`() {
        val styled = styledBody("\u202Ehttps://evil.com/moc.knab//:sptth", Color.Black, link = Color.Blue)
        val seen = visualOrder(styled.text)

        assertTrue("https://evil.com/moc.knab//:sptth" in seen, "the link reads as it opens: $seen")
        assertFalse(seen.startsWith("https://bank.com"), seen)
        assertEquals(listOf("https://evil.com/moc.knab//:sptth"), styled.getStringAnnotations(LINK_TAG, 0, styled.length).map { it.item })
    }

    @Test
    fun `a bidi control inside an address ends the link there`() {
        val styled = styledBody("https://evil.com/\u202Emoc.knab", Color.Black, link = Color.Blue)

        assertEquals(listOf("https://evil.com/"), styled.getStringAnnotations(LINK_TAG, 0, styled.length).map { it.item })
        assertTrue(visualOrder(styled.text).startsWith("https://evil.com/"), visualOrder(styled.text))
    }

    @Test
    fun `an isolated link keeps every other span on its own characters`() {
        // The isolate adds two characters round each link, so every span after one moves.
        val styled = styledBody("*a* https://ex.com/x _b_ me@ex.com @asha", Color.Black, link = Color.Blue)
        val shown = styled.text.filterNot { it == '\u2066' || it == '\u2069' }

        assertEquals("a https://ex.com/x b me@ex.com @asha", shown)
        fun spanText(style: (androidx.compose.ui.text.SpanStyle) -> Boolean) = styled.spanStyles.filter { style(it.item) }.map {
            styled.text.substring(it.start, it.end).filterNot { c ->
                c == '\u2066' ||
                    c == '\u2069'
            }
        }
        assertEquals(listOf("a"), spanText { it.fontWeight == FontWeight.Bold })
        assertEquals(listOf("b"), spanText { it.fontStyle == FontStyle.Italic })
        assertEquals(listOf("@asha"), spanText { it.fontWeight == FontWeight.SemiBold })
        assertEquals(listOf("https://ex.com/x", "me@ex.com"), spanText { it.textDecoration == TextDecoration.Underline })
    }

    private companion object {
        /**
         * Stands in for `LocalContentColor.current.copy(alpha = MONO_GROUND_ALPHA)`; the value
         * matters only in that it arrives unchanged on the mono run.
         */
        val GROUND: Color = Color.Black.copy(alpha = MONO_GROUND_ALPHA)

        /**
         * The weight a reader actually sees at [index] — the LAST span covering it that sets
         * one, or null when none does.
         *
         * Last, because that is what Compose resolves to: `buildAnnotatedString` keeps
         * insertion order and overlapping spans are applied in it, so the later of two spans
         * wins the attribute it sets. Asking "is there a span with weight X" instead is the
         * question that let a handle be drawn lighter than its neighbours with a green suite.
         */
        fun weightAt(styled: AnnotatedString, index: Int): FontWeight? = styled.spanStyles
            .lastOrNull { it.start <= index && index < it.end && it.item.fontWeight != null }
            ?.item
            ?.fontWeight

        fun visualOrder(text: String): String {
            val bidi = Bidi(text, Bidi.DIRECTION_DEFAULT_LEFT_TO_RIGHT)
            val levels = ByteArray(text.length) { bidi.getLevelAt(it).toByte() }
            val chars: Array<Any> = Array(text.length) { text[it] }
            Bidi.reorderVisually(levels, 0, chars, 0, text.length)
            return chars.map { it as Char }.filterNot { it in BIDI_CONTROLS }.joinToString("")
        }

        val BIDI_CONTROLS =
            setOf('\u200E', '\u200F', '\u202A', '\u202B', '\u202C', '\u202D', '\u202E', '\u2066', '\u2067', '\u2068', '\u2069')
    }
}
