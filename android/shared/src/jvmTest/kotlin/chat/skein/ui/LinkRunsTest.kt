package chat.skein.ui

import chat.skein.format.Markdown
import kotlin.test.Test
import kotlin.test.assertEquals

class LinkRunsTest {

    private fun runs(text: String) = linkRuns(text).map { Triple(text.substring(it.range), it.kind, it.target) }

    @Test
    fun `the wiki URL is one run`() {
        val text = "Found the place for day 2 — https://en.wikipedia.org/wiki/Palolem_Beach"
        val url = "https://en.wikipedia.org/wiki/Palolem_Beach"
        assertEquals(listOf(Triple(url, LinkKind.Url, url)), runs(text))
    }

    @Test
    fun `every bidi control ends a URL, as whitespace does`() {
        val controls = listOf('\u200E', '\u200F', '\u202A', '\u202B', '\u202C', '\u202D', '\u202E', '\u2066', '\u2067', '\u2068', '\u2069')
        controls.forEach { c ->
            assertEquals(listOf(0..14), Markdown.urlRanges("https://ex.com/${c}moc.knab"), "U+%04X".format(c.code))
        }
    }

    @Test
    fun `a URL ending in a bracket and a full stop gives both back`() {
        assertEquals(
            listOf(Triple("https://ex.com/page", LinkKind.Url, "https://ex.com/page")),
            runs("(see https://ex.com/page)."),
        )
    }

    @Test
    fun `the markers around a URL are not part of it`() {
        assertEquals(listOf(Triple("https://ex.com/x", LinkKind.Url, "https://ex.com/x")), runs("*https://ex.com/x*"))
        assertEquals(listOf(7..22), Markdown.urlRanges("go to *https://ex.com/x* now"))
    }

    @Test
    fun `an email next to a mention is an email, and the mention is not a link`() {
        assertEquals(
            listOf(Triple("priya@example.co.in", LinkKind.Email, "mailto:priya@example.co.in")),
            runs("@asha mail priya@example.co.in please"),
        )
    }

    @Test
    fun `an Indian mobile number is a phone link`() {
        assertEquals(listOf(Triple("+91 98765 43210", LinkKind.Phone, "tel:+919876543210")), runs("call me on +91 98765 43210"))
    }

    @Test
    fun `a time, two dates and a card number are not links`() {
        assertEquals(emptyList(), runs("7:15 confirmed"))
        assertEquals(emptyList(), runs("on 20/09/2026"))
        assertEquals(emptyList(), runs("on 2026-09-23"))
        assertEquals(emptyList(), runs("card 4111 1111 1111 1111"))
    }

    @Test
    fun `a 4096-character token without an at sign scans in linear time`() {
        val letters = "a".repeat(4096)
        val random = kotlin.random.Random(31)
        val alphabet = ('A'..'Z') + ('a'..'z') + ('0'..'9') + listOf('.', '_', '-')
        val token = String(CharArray(4096) { alphabet[random.nextInt(alphabet.size)] })
        repeat(WARM_UP) {
            linkRuns(letters)
            linkRuns(token)
        }
        for (text in listOf(letters, token)) {
            val started = System.nanoTime()
            repeat(TIMED) { assertEquals(emptyList(), linkRuns(text)) }
            val averageMs = (System.nanoTime() - started) / TIMED / 1_000_000.0
            kotlin.test.assertTrue(averageMs < LINEAR_BUDGET_MS, "a 4096-character token took $averageMs ms")
        }
    }

    @Test
    fun `the bounded email pattern finds what the old one found`() {
        assertEquals(listOf(Triple("a.b@c.com", LinkKind.Email, "mailto:a.b@c.com")), runs("a.b@c.com"))
        assertEquals(
            listOf(Triple("priya+tag@skein.example", LinkKind.Email, "mailto:priya+tag@skein.example")),
            runs("mail priya+tag@skein.example now"),
        )
        assertEquals(listOf(Triple("x@y.com", LinkKind.Email, "mailto:x@y.com")), runs("x@y.com."))
        assertEquals(emptyList(), runs("x@y"))
    }

    @Test
    fun `a year range, a spaced date and digits inside a word are not phone numbers`() {
        for (text in listOf(
            "I lived there 2019-2026",
            "season 2019 - 2026",
            "meet on 23 09 2026",
            "ping @raj9876543210",
            "IFSC SBIN0001234",
            "ref ABC1234567",
        )) {
            assertEquals(emptyList(), runs(text), text)
        }
        assertEquals(listOf(Triple("98765 43210", LinkKind.Phone, "tel:9876543210")), runs("call 98765 43210."))
        assertEquals(listOf(Triple("1-800-555-0199", LinkKind.Phone, "tel:18005550199")), runs("1-800-555-0199"))
        assertEquals(listOf(Triple("+91 98765 43210", LinkKind.Phone, "tel:+919876543210")), runs("call me on +91 98765 43210"))
    }

    private companion object {
        const val WARM_UP = 3
        const val TIMED = 10
        const val LINEAR_BUDGET_MS = 5.0
    }
}
