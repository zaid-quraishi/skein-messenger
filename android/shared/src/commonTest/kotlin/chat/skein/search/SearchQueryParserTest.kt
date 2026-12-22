package chat.skein.search

import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The degrade table, asserted as a table — one row per case.
 *
 * The property under test is not "the parser understands operators"; it is that no input is
 * refused for its grammar.
 */
class SearchQueryParserTest {

    private val zone = TimeZone.of("UTC")

    /** One held Alice, two held Sams, no one else. */
    private val users = SearchResolver { value ->
        when (value.lowercase()) {
            "alice" -> SearchResolution.One("u-alice")

            "sam" -> SearchResolution.Many(
                listOf(SearchCandidate("u-sam1", "Sam One"), SearchCandidate("u-sam2", "Sam Two")),
            )

            else -> SearchResolution.None
        }
    }

    private val conversations = SearchResolver { value ->
        if (value.lowercase() == "work") SearchResolution.One("c-work") else SearchResolution.None
    }

    private fun parse(raw: String, chosen: Map<String, String> = emptyMap(), dismissed: Set<String> = emptySet()) =
        SearchQueryParser.parse(raw, users, conversations, zone, chosen, dismissed)

    // ---------------------------------------------------------------- operators, alone

    @Test
    fun `each operator alone`() {
        assertEquals("u-alice", parse("from:alice").query.fromUserId)
        assertEquals("c-work", parse("in:work").query.conversationId)
        assertTrue(parse("has:link").query.hasLink)
        // Both bounds EXCLUSIVE of the named day: before is the start of D, after is the start
        // of D+1. 2026-01-02T00:00Z = 1_767_312_000_000.
        assertEquals(1_767_312_000_000L, parse("before:2026-01-02").query.beforeMs)
        assertEquals(1_767_312_000_000L, parse("after:2026-01-01").query.afterMs)
    }

    @Test
    fun `a resolved operator contributes no term`() {
        assertContentEquals(emptyList(), parse("from:alice").query.terms)
        assertContentEquals(emptyList(), parse("in:work").query.terms)
        assertContentEquals(emptyList(), parse("has:link").query.terms)
        assertContentEquals(emptyList(), parse("before:2026-01-02").query.terms)
    }

    @Test
    fun `all five operators combine with bare terms, in any order`() {
        val a = parse("has:link from:alice budget in:work before:2026-03-01 after:2026-01-01 report")
        val b = parse("report after:2026-01-01 before:2026-03-01 in:work budget from:alice has:link")
        assertEquals(a.query.copy(terms = a.query.terms.sorted()), b.query.copy(terms = b.query.terms.sorted()))
        assertEquals("u-alice", a.query.fromUserId)
        assertEquals("c-work", a.query.conversationId)
        assertTrue(a.query.hasLink)
        assertContentEquals(listOf("budget", "report"), a.query.terms.sorted())
    }

    // ---------------------------------------------------------------- the degrade table

    @Test
    fun `an unresolvable name degrades to its VALUE, never to the whole token`() {
        val parsed = parse("from:nobody")
        assertNull(parsed.query.fromUserId)
        assertContentEquals(listOf("nobody"), parsed.query.terms)
        assertTrue("from:nobody" !in parsed.query.terms, "requiring `from` in the body guarantees nothing matches")
    }

    @Test
    fun `an unreadable date degrades to its value and emits no bound`() {
        val parsed = parse("before:2026-13-45")
        assertNull(parsed.query.beforeMs)
        assertContentEquals(listOf("2026-13-45"), parsed.query.terms)
    }

    @Test
    fun `a known keyword carrying no value contributes nothing at all`() {
        for (raw in listOf("from:", "in:", "before:", "after:", "has:")) {
            val parsed = parse(raw)
            assertEquals(SearchQuery(), parsed.query, "`$raw` must contribute neither operator nor term")
        }
    }

    @Test
    fun `has with a value other than link degrades to that value`() {
        assertContentEquals(listOf("attachment"), parse("has:attachment").query.terms)
        assertTrue(!parse("has:attachment").query.hasLink)
    }

    @Test
    fun `an unknown keyword before a colon is ordinary text, exactly as typed`() {
        assertContentEquals(listOf("ratio:", "3"), parse("ratio: 3").query.terms)
        assertContentEquals(listOf("ratio:3"), parse("ratio:3").query.terms)
        // A leading colon has no keyword before it, so it is not an operator either.
        assertContentEquals(listOf(":30"), parse(":30").query.terms)
        assertContentEquals(listOf("http://example.com"), parse("http://example.com").query.terms)
    }

    @Test
    fun `keywords are recognised case-insensitively`() {
        assertEquals("u-alice", parse("FROM:alice").query.fromUserId)
        assertTrue(parse("Has:LINK").query.hasLink)
    }

    // ---------------------------------------------------------------- the picker

    @Test
    fun `an ambiguous name yields a picker and the parser does not guess`() {
        val parsed = parse("from:sam budget")
        assertEquals(1, parsed.pickers.size)
        assertEquals("from", parsed.pickers.single().keyword)
        assertEquals(listOf("u-sam1", "u-sam2"), parsed.pickers.single().candidates.map { it.id })
        assertNull(parsed.query.fromUserId, "an outstanding picker contributes no id")
        assertContentEquals(listOf("budget"), parsed.query.terms, "and no term either")
    }

    @Test
    fun `choosing settles the picker and dismissing degrades it`() {
        val chose = parse("from:sam", chosen = mapOf("sam" to "u-sam2"))
        assertEquals("u-sam2", chose.query.fromUserId)
        assertTrue(chose.pickers.isEmpty())

        val dismissed = parse("from:sam", dismissed = setOf("sam"))
        assertNull(dismissed.query.fromUserId)
        assertContentEquals(listOf("sam"), dismissed.query.terms)
        assertTrue(dismissed.pickers.isEmpty(), "a dismissed picker must not come back on the next parse")
    }

    // ---------------------------------------------------------------- terms

    @Test
    fun `bare terms are conjunctive and order-independent`() {
        assertContentEquals(listOf("alpha", "beta"), parse("alpha beta").query.terms)
        assertContentEquals(listOf("beta", "alpha"), parse("beta alpha").query.terms)
        assertEquals(
            parse("alpha beta").query.terms.toSet(),
            parse("beta alpha").query.terms.toSet(),
        )
    }

    @Test
    fun `v1 has no phrase queries - quotation marks are ordinary characters`() {
        val parsed = parse("\"three word phrase\"")
        assertContentEquals(listOf("\"three", "word", "phrase\""), parsed.query.terms)
    }

    @Test
    fun `emoji and non-Latin terms survive with their code points intact`() {
        val parsed = parse("привет 世界 👍 नमस्ते")
        assertContentEquals(listOf("привет", "世界", "👍", "नमस्ते"), parsed.query.terms)
    }

    @Test
    fun `the caps match the server's config exactly`() {
        val many = parse((1..20).joinToString(" ") { "t$it" })
        assertEquals(SearchLimits.MAX_TERMS, many.query.terms.size)
        assertContentEquals((1..8).map { "t$it" }, many.query.terms)

        val long = parse("x".repeat(400))
        assertEquals(SearchLimits.TERM_MAX_CHARS, long.query.terms.single().length)
    }

    @Test
    fun `runs of whitespace collapse and a blank query is simply not runnable`() {
        assertContentEquals(listOf("a", "b"), parse("   a \t\n  b   ").query.terms)
        assertTrue(!parse("    ").query.isRunnable)
        assertTrue(!parse("").query.isRunnable)
    }

    // ---------------------------------------------------------------- the whole mess

    @Test
    fun `the whole-mess query runs and returns a usable structured query`() {
        // Unbalanced quotes, a stray colon, an empty operator value and an unresolvable name,
        // together.
        val parsed = parse("\"unbalanced from: ratio: from:nobody in:work has:link budget")
        assertTrue(parsed.query.isRunnable, "no query is ever refused for its grammar")
        assertEquals("c-work", parsed.query.conversationId)
        assertTrue(parsed.query.hasLink)
        assertNull(parsed.query.fromUserId)
        assertContentEquals(
            listOf("\"unbalanced", "ratio:", "nobody", "budget"),
            parsed.query.terms,
            "the empty `from:` vanishes; `ratio:` is ordinary text; `from:nobody` leaves its VALUE",
        )
    }

    // ---------------------------------------------------------------- snippets

    @Test
    fun `the snippet highlights prefix occurrences at word starts and ellipsises what it cut`() {
        val (text, spans) = snippetOf("the catalogue is long", listOf("cat"), window = 120)
        assertEquals("the catalogue is long", text)
        assertEquals(listOf(4..6), spans)

        // A substring that is not at a word start is not emphasised — the prefix rule.
        assertEquals(emptyList(), snippetOf("concatenate", listOf("cat")).second)

        val long = "x".repeat(400) + " needle " + "y".repeat(400)
        val (excerpt, hits) = snippetOf(long, listOf("needle"), window = 40)
        assertTrue(excerpt.startsWith("…") && excerpt.endsWith("…"))
        assertEquals(1, hits.size)
        assertEquals("needle", excerpt.substring(hits.single()))
    }
}
