package chat.skein.search

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [toFts5Match] round-tripped through a real FTS5 table, one hostile token at a time. */
class Fts5EscaperTest {

    /** Hostile tokens that carry at least one indexable character, so they must MATCH. */
    private val hostile = listOf(
        "foo\"bar", "a AND b", "NEAR(x y)", "^start", "-neg", "(paren)", "a:b",
        "привет", "世界", "नमस्ते", "مرحبا",
    )

    /**
     * Hostile tokens made only of characters FTS5's tokeniser discards. They must run and must
     * match nothing — never throw, and never be read as query syntax. `*` is the one that
     * matters: unescaped it is "match every prefix", and quoted it is simply a term with no
     * tokens in it. The server behaves identically, because a punctuation-only token produces
     * an empty lexeme there too.
     */
    private val inert = listOf("*", "'", "^", "-", "()")

    @Test
    fun `every hostile token matches its own body and throws on none of them`() {
        withFts5 { insert, matches ->
            hostile.forEachIndexed { i, token -> insert(i + 1L, "sentinel$i $token tail$i") }

            hostile.forEachIndexed { i, token ->
                val hits = matches(listOf(token).toFts5Match())
                assertTrue(
                    (i + 1L) in hits,
                    "token <$token> escaped to ${listOf(token).toFts5Match()} did not match the row containing it",
                )
            }
        }
    }

    @Test
    fun `a token of pure punctuation runs, matches nothing, and is never read as query syntax`() {
        withFts5 { insert, matches ->
            insert(1L, "alpha beta")
            insert(2L, "gamma delta")
            for (token in inert) {
                assertEquals(
                    emptyList(),
                    matches(listOf(token).toFts5Match()),
                    "<$token> must be inert; unescaped, `*` alone would have matched everything",
                )
            }
        }
    }

    @Test
    fun `non-Latin tokens survive escaping with their code points intact`() {
        for (token in listOf("привет", "世界", "👍", "नमस्ते", "مرحبا")) {
            val match = listOf(token).toFts5Match()
            assertEquals("\"$token\"*", match, "a whitelist would have emptied this")
            assertTrue(token.all { it in match }, "every code point must survive")
        }
        withFts5 { insert, matches ->
            insert(1L, "reaction 👍 here")
            assertEquals(emptyList(), matches(listOf("👍").toFts5Match()))
            assertEquals(listOf(1L), matches(listOf("react").toFts5Match()))
        }
    }

    @Test
    fun `an internal double quote is doubled, not stripped`() {
        assertEquals("\"foo\"\"bar\"*", listOf("foo\"bar").toFts5Match())
        // And it still matches, rather than terminating the string early and erroring.
        withFts5 { insert, matches ->
            insert(1L, "a foo\"bar b")
            assertTrue(1L in matches(listOf("foo\"bar").toFts5Match()))
        }
    }

    @Test
    fun `an empty token produces an empty quoted string and matches nothing without throwing`() {
        assertEquals("\"\"*", listOf("").toFts5Match())
        withFts5 { insert, matches ->
            insert(1L, "anything")
            assertEquals(emptyList(), matches("\"\"*"))
        }
    }

    @Test
    fun `terms are AND-ed explicitly and the conjunction is required, not optional`() {
        assertEquals("\"a\"* AND \"b\"*", listOf("a", "b").toFts5Match())
        withFts5 { insert, matches ->
            insert(1L, "alpha beta")
            insert(2L, "alpha only")
            assertEquals(listOf(1L), matches(listOf("alp", "bet").toFts5Match()), "AND, not OR")
            assertEquals(listOf(1L, 2L), matches(listOf("alp").toFts5Match()))
        }
    }

    @Test
    fun `a term matches a word prefix and not a substring`() {
        withFts5 { insert, matches ->
            insert(1L, "catalogue")
            insert(2L, "concatenate")
            assertEquals(listOf(1L), matches(listOf("cat").toFts5Match()))
            assertEquals(emptyList(), matches(listOf("eeting").toFts5Match()))
        }
    }

    /** A throwaway FTS5 table, plus `insert` and `matches` closures over it. */
    private fun withFts5(block: (insert: (Long, String) -> Unit, matches: (String) -> List<Long>) -> Unit) {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        driver.execute(null, "CREATE VIRTUAL TABLE t USING fts5(body)", 0)
        val insert: (Long, String) -> Unit = { rowid, body ->
            driver.execute(null, "INSERT INTO t(rowid, body) VALUES (?, ?)", 2) {
                bindLong(0, rowid)
                bindString(1, body)
            }
        }
        val matches: (String) -> List<Long> = { match ->
            driver.executeQuery(
                identifier = null,
                sql = "SELECT rowid FROM t WHERE t MATCH ? ORDER BY rowid",
                mapper = { cursor ->
                    val out = mutableListOf<Long>()
                    while (cursor.next().value) out += cursor.getLong(0)!!
                    QueryResult.Value(out.toList())
                },
                parameters = 1,
            ) { bindString(0, match) }.value
        }
        try {
            block(insert, matches)
        } finally {
            driver.close()
        }
    }
}
