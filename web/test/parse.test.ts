import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";
import { isMarkerPair, parse, type Run } from "../src/format/parse";
import { plain } from "../src/format/plain";

/** The web parser against the shared fixture. */

interface FixtureCase {
	input: string;
	runs: Run[];
	why: string;
}

const fixture = JSON.parse(
	readFileSync(
		new URL("../../tests/fixtures/formatting.json", import.meta.url),
		"utf8",
	),
) as { cases: FixtureCase[] };

/**
 * Grown BY HAND, in step with `MarkdownTest`'s constant of the same name. See the header.
 */
const CASE_COUNT = 61;

/** The four marker characters, removed from both sides of invariant 2. */
const MARKERS = /[*_~`]/g;

/**
 * A short, printable name for a case: the input, capped, plus the rule it pins. The `why` is
 * not decoration — it is what a red suite says instead of an array index.
 */
function label(testCase: FixtureCase): string {
	const input = JSON.stringify(testCase.input);
	const shown = input.length > 44 ? `${input.slice(0, 43)}…` : input;
	return `${shown} — ${testCase.why}`;
}

describe("the fixture census", () => {
	it("holds exactly the number of cases both clients have implemented", () => {
		expect(fixture.cases).toHaveLength(CASE_COUNT);
	});

	it("gives every case a reason, because the reason is the failure message", () => {
		expect(fixture.cases.filter((c) => c.why.trim().length === 0)).toEqual([]);
	});
});

describe("parse() reproduces tests/fixtures/formatting.json", () => {
	for (const testCase of fixture.cases) {
		it(label(testCase), () => {
			const runs = parse(testCase.input);

			// `toStrictEqual`, not `toEqual`: a run carrying `bold: undefined` would satisfy
			// the looser check and would NOT be the canonical shape D-FLAGS describes, which
			// is the shape the Android side compares against.
			expect(runs).toStrictEqual(testCase.runs);

			// Invariant 1 — the runs and the stripped string are the same grammar.
			expect(runs.map((run) => run.text).join("")).toBe(plain(testCase.input));

			// Invariant 2 — nothing but paired markers ever leaves the body. Stated as an
			// equality between two marker-free strings so it says "no character was invented,
			// reordered or dropped" rather than "the length went down by an even number".
			expect(plain(testCase.input).replace(MARKERS, "")).toBe(
				testCase.input.replace(MARKERS, ""),
			);

			// Invariant 3 — D-MONO-ISOLATED, held by the parser as well as by the schema.
			expect(
				runs.filter(
					(run) => run.mono && (run.bold || run.italic || run.strike),
				),
			).toEqual([]);
		});
	}
});

describe("the run list is canonical", () => {
	it("never emits an empty run and never leaves two neighbours with one style set", () => {
		// D-MERGE and D-EMPTY, asserted across the whole fixture at once: these are what let
		// two parsers be compared by equality of the whole list at all.
		for (const testCase of fixture.cases) {
			const runs = parse(testCase.input);
			expect(runs.some((run) => run.text.length === 0)).toBe(false);
			const styles = runs.map((run) =>
				[run.bold, run.italic, run.strike, run.mono].join(","),
			);
			expect(styles.some((style, index) => style === styles[index - 1])).toBe(
				false,
			);
		}
	});
});

describe("isMarkerPair: the composer's question, answered by the grammar", () => {
	// The parser's half of the format bar's unwrap. It is here rather than beside
	// `toggleMarker` because it is a statement about the GRAMMAR — "are these two characters
	// one span's pair" — and because Android asks its parser the identical question through
	// `Markdown.isPair`.

	it("says yes to a real span's own two markers", () => {
		expect(isMarkerPair("say *word* now", 4, 9, "*")).toBe(true);
		// A nested pair: the question is about this marker, not about the styles it carries.
		expect(isMarkerPair("*_both_*", 0, 7, "*")).toBe(true);
		expect(isMarkerPair("*_both_*", 1, 6, "_")).toBe(true);
	});

	it("says no to two markers that merely sit around the selection", () => {
		// `a*b*c`: the first is preceded by a letter, so it never opens and the body is one
		// plain run. Stripping this pair would delete two characters the user typed.
		expect(isMarkerPair("a*b*c", 1, 3, "*")).toBe(false);
		// D-DOUBLE: `` is literal, so an empty pair is not a span at any position.
		expect(isMarkerPair("say ~~", 4, 5, "~")).toBe(false);
		// Inside an opaque URL run, decided by a scheme that is outside the selection — the
		// case that makes this a question about the whole body rather than about a substring.
		expect(isMarkerPair("see https://ex.com/x*b* now", 20, 22, "*")).toBe(
			false,
		);
	});

	it("refuses two markers that belong to two different spans", () => {
		// Both ARE span markers, and pairing them would take one asterisk off each of two
		// spans — which is what select-all over a styled draft looks like.
		expect(isMarkerPair("*a* *b*", 0, 6, "*")).toBe(false);
		expect(isMarkerPair("*a* *b*", 0, 2, "*")).toBe(true);
		expect(isMarkerPair("*a* *b*", 4, 6, "*")).toBe(true);
	});
});

/**
 * The quickest of many runs, in milliseconds. A busy machine makes some runs slow and none of
 * them fast, so the minimum is about the code where a mean is also about the machine.
 */
function fastest(work: () => unknown): number {
	let best = Number.POSITIVE_INFINITY;
	for (let i = 0; i < 100; i += 1) {
		const started = performance.now();
		work();
		best = Math.min(best, performance.now() - started);
	}
	return best;
}

describe("a 4,000-code-point body parses in under a millisecond", () => {
	it("parses the fixture's long case inside the budget", () => {
		// The fixture's own long case rather than a body invented here, so the thing being
		// timed is the thing being tested for correctness two describes above.
		const longest = fixture.cases.reduce((worst, testCase) =>
			[...testCase.input].length > [...worst.input].length ? testCase : worst,
		);
		expect([...longest.input].length).toBe(4000);

		const each = fastest(() => parse(longest.input));
		expect(each).toBeLessThan(1);
	});

	it("does not degrade on a body that is nothing but openers", () => {
		const adversarial: [string, string][] = [
			["never-closing openers on one line", `${"*a ".repeat(1333)}a`],
			["never-closing openers then a line break", `${"*a ".repeat(1332)}\nabc`],
			[
				"two long lines of never-closing openers",
				`${"*a ".repeat(666)}\n${"*a ".repeat(666)}abc`,
			],
		];
		for (const [shape, body] of adversarial) {
			expect(body, shape).toHaveLength(4000);
			expect(
				fastest(() => parse(body)),
				shape,
			).toBeLessThan(5);
		}
	});
});
