package chat.skein.format

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.measureTime

class MarkdownTest {

    @Test
    fun `the fixture holds exactly the cases both clients have agreed to`() {
        assertEquals(
            FIXTURE_CASES,
            cases.size,
            "tests/fixtures/formatting.json has changed. Bump this constant AND the web's, so the " +
                "client that has not implemented the new rule goes red — that is the point of it.",
        )
        assertTrue(cases.all { it.why.isNotBlank() }, "every case carries the `why` a failure prints")
    }

    @Test
    fun `every fixture case parses to its runs`() {
        cases.forEach { case ->
            assertEquals(case.runs.map(FixtureRun::toRun), Markdown.parse(case.input), case.label())
        }
    }

    @Test
    fun `plain is the runs concatenated and never loses a character the user typed`() {
        cases.forEach { case ->
            val plain = Markdown.plain(case.input)
            // Invariant 1: one grammar, so a preview and a bubble cannot disagree about a
            // marker.
            assertEquals(case.runs.joinToString("") { it.text }, plain, "runs vs plain — ${case.label()}")
            // Invariant 2: nothing but PAIRED markers may differ between the body and the
            // strip. An unmatched marker survives, and no character is invented, reordered or
            // dropped.
            assertEquals(case.input.withoutMarkers(), plain.withoutMarkers(), "text survived — ${case.label()}")
        }
    }

    @Test
    fun `a mono run carries no other style`() {
        cases.forEach { case ->
            Markdown.parse(case.input).filter { it.mono }.forEach { run ->
                assertFalse(run.bold || run.italic || run.strike, "mono is exclusive — ${case.label()}")
            }
        }
    }

    @Test
    fun `a run is never empty and two neighbours never share a style set`() {
        cases.forEach { case ->
            val runs = Markdown.parse(case.input)
            assertTrue(runs.none { it.text.isEmpty() }, "no empty run — ${case.label()}")
            runs.zipWithNext { a, b ->
                assertFalse(styleBits(a) == styleBits(b), "runs are maximal — ${case.label()}")
            }
        }
    }

    @Test
    fun `a 4,000-code-point body parses in under a millisecond`() {
        val long = cases.maxBy { it.input.length }
        assertEquals(LONG_BODY, long.input.length, "the fixture's long case is the timing input")
        val best = bestOf(long.input)
        assertTrue(best < 1.milliseconds, "4,000 code points took $best, budget 1ms")
    }

    @Test
    fun `a body of openers that never close stays inside the same budget`() {
        adversarialBodies.forEach { (shape, body) ->
            assertEquals(LONG_BODY, body.length, "the adversarial body is the size the budget names — $shape")
            val best = bestOf(body)
            assertTrue(best < 1.milliseconds, "4,000 code points of $shape took $best, budget 1ms")
        }
    }

    /**
     * The composer's half: wrap, and press again to unwrap.
     *
     * The round trip is the assertion that matters — a wrap whose selection does not come back
     * where the unwrap expects it is a bar that inserts a second pair on the second press,
     * which is what the returned offsets exist to prevent.
     */
    @Test
    fun `toggleMarker wraps a selection and a second press unwraps it`() {
        val wrapped = Markdown.toggleMarker("say hello now", 4, 9, '*')
        assertEquals("say *hello* now", wrapped.text)
        assertEquals("hello", wrapped.text.substring(wrapped.start, wrapped.end), "the same characters stay selected")

        val back = Markdown.toggleMarker(wrapped.text, wrapped.start, wrapped.end, '*')
        assertEquals("say hello now", back.text, "a second press is an undo, not a second pair")
        assertEquals("hello", back.text.substring(back.start, back.end))

        // A selection dragged over the markers themselves is the same "already wrapped" state.
        val outside = Markdown.toggleMarker("say *hello* now", 4, 11, '*')
        assertEquals("say hello now", outside.text)
        assertEquals("hello", outside.text.substring(outside.start, outside.end))

        // Nothing selected: an empty pair with the caret between. Android never draws the bar
        // in this state, the web does, and the rule is the same on both.
        val empty = Markdown.toggleMarker("ab", 1, 1, '`')
        assertEquals("a``b", empty.text)
        assertEquals(2, empty.start)
        assertEquals(2, empty.end)
    }

    /**
     * Select-all over a draft that already holds two spans, which is the ordinary way to style
     * a whole message and the input that broke the old rule.
     *
     * `*bold* and *more*` begins and ends with `*`, so a test of the two END characters called
     * it "already wrapped" and deleted the outer asterisk from each end — two characters of
     * the user's own text gone, in a field with no undo, on a gesture as innocent as Ctrl+A
     * then B. The rule is now the grammar's: unwrap from inside only when [Markdown.parse]
     * reads the selection as ONE run of that style.
     */
    @Test
    fun `a selection that merely begins and ends with the marker is not already wrapped`() {
        val draft = "*bold* and *more*"
        val pressed = Markdown.toggleMarker(draft, 0, draft.length, '*')

        assertEquals("**bold* and *more**", pressed.text, "the pair is added; nothing of the user's is removed")
        assertEquals(draft, pressed.text.substring(pressed.start, pressed.end), "and the same characters stay selected")
        // A second press adds a second pair rather than taking the first back, because what
        // the first press left is not a span either — the trade the toggle's docblock names.
        // It is the additive direction, which is the one a user can see and undo with a
        // backspace.
        val again = Markdown.toggleMarker(pressed.text, pressed.start, pressed.end, '*')
        assertEquals("***bold* and *more***", again.text, "still additive; still nothing of the user's removed")

        // `ab` with the two asterisks selected: D-DOUBLE leaves them literal, so they are not
        // a span and stripping them would delete text the parser never claimed.
        assertEquals("a****b", Markdown.toggleMarker("a**b", 1, 3, '*').text)

        // What DOES unwrap from inside: one real span, markers dragged in with it — including
        // a nested pair, where the run carries two styles and the question is only about this
        // one.
        assertEquals("bold", Markdown.toggleMarker("*bold*", 0, 6, '*').text)
        assertEquals("_both_", Markdown.toggleMarker("*_both_*", 0, 8, '*').text)
    }

    /** The outside half of the same rule, which a positional test could not get right. */
    @Test
    fun `two markers around the selection are not a pair unless the grammar says so`() {
        assertEquals("a**b**c", Markdown.toggleMarker("a*b*c", 2, 3, '*').text, "no span, so nothing is removed")

        val url = "see https://ex.com/x*b* now"
        val at = url.indexOf('b')
        assertEquals(
            "see https://ex.com/x**b** now",
            Markdown.toggleMarker(url, at, at + 1, '*').text,
            "the markers sit in an opaque URL run and style nothing, which only the body can say",
        )

        assertEquals("say hello now", Markdown.toggleMarker("say *hello* now", 5, 10, '*').text)
    }

    @Test
    fun `the fixture writes a style flag only when it is true`() {
        val raw = fixtureFile().readText()
        assertFalse(raw.contains("false"), "D-FLAGS: a style flag appears only when it is true")
    }

    private fun String.withoutMarkers(): String = filterNot { it in "*_~`" }

    @Serializable
    private data class Fixture(val cases: List<FixtureCase>)

    @Serializable
    private data class FixtureCase(val input: String, val runs: List<FixtureRun>, val why: String) {
        /**
         * What a failing assertion prints. The `why` is the rule that broke, which is a better
         * first line than an array index; a long input is truncated so the 4,000-character
         * case cannot bury the message under a wall of a's.
         */
        fun label(): String = "\"${input.take(LABEL_CHARS)}${if (input.length > LABEL_CHARS) "…" else ""}\" — $why"
    }

    @Serializable
    private data class FixtureRun(
        val text: String,
        val bold: Boolean = false,
        val italic: Boolean = false,
        val strike: Boolean = false,
        val mono: Boolean = false,
    ) {
        fun toRun(): Run = Run(text, bold, italic, strike, mono)
    }

    private companion object {
        const val FIXTURE_CASES = 61

        const val LONG_BODY = 4_000
        const val LABEL_CHARS = 60
        const val WARMUP = 200
        const val SAMPLES = 20

        /** `"*a "` is three code points; 1,333 of them plus one more character is [LONG_BODY]. */
        const val PATHOLOGICAL_REPEATS = 1_333

        /** 1,332 of them plus the four-character tail `"\nabc"` is [LONG_BODY] again. */
        const val BROKEN_LINE_REPEATS = 1_332

        /**
         * Two runs of 666 with a break between and a three-character tail: [LONG_BODY] once
         * more.
         */
        const val HALF_LINE_REPEATS = 666

        /**
         * The three shapes the budget is timed against, each exactly [LONG_BODY] code points
         * and each carrying nothing but openers that never close — see the timing test for why
         * the last two exist and what the first alone could not see.
         */
        val adversarialBodies: List<Pair<String, String>> = listOf(
            "never-closing openers on one line" to "*a ".repeat(PATHOLOGICAL_REPEATS) + "a",
            "never-closing openers then a line break" to "*a ".repeat(BROKEN_LINE_REPEATS) + "\nabc",
            "two long lines of never-closing openers" to
                "*a ".repeat(HALF_LINE_REPEATS) + "\n" + "*a ".repeat(HALF_LINE_REPEATS) + "abc",
        )

        /**
         * The best of [SAMPLES] parses after [WARMUP] warm-ups.
         *
         * Best-of rather than mean, which is how a micro-benchmark is made non-flaky instead
         * of by inflating the budget: the JIT needs the warm-up to compile the scan at all,
         * and the best sample is the only one not also measuring a GC pause or a descheduled
         * thread.
         */
        fun bestOf(body: String): Duration {
            repeat(WARMUP) { Markdown.parse(body) }
            var best = Duration.INFINITE
            repeat(SAMPLES) {
                val took = measureTime { Markdown.parse(body) }
                if (took < best) best = took
            }
            return best
        }

        /**
         * `$schema` is a key of the file and not of a case, so unknown keys are tolerated at
         * the top level; everything inside a case is required by the schema.
         */
        val json = Json { ignoreUnknownKeys = true }

        val cases: List<FixtureCase> = json.decodeFromString<Fixture>(fixtureFile().readText()).cases

        /**
         * The fixture, from the path Gradle points at (`shared/build.gradle.kts`). It is the
         * file at the repo root and not a copy: one contract, two clients.
         */
        fun fixtureFile(): File {
            val dir = requireNotNull(System.getProperty("skein.fixtures")) {
                "skein.fixtures is unset. Run through Gradle (`:shared:jvmTest`), which points it at tests/fixtures."
            }
            return File(dir, "formatting.json").also {
                require(it.isFile) { "the shared formatting fixture is missing at ${it.absolutePath}" }
            }
        }

        fun styleBits(run: Run): Int = (if (run.bold) 1 else 0) or
            (if (run.italic) 2 else 0) or
            (if (run.strike) 4 else 0) or
            (if (run.mono) 8 else 0)
    }
}
