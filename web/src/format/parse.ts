/** The inline-formatting parser. */

export interface Run {
	text: string;
	bold?: true;
	italic?: true;
	strike?: true;
	mono?: true;
}

const BOLD = 1;
const ITALIC = 2;
const STRIKE = 4;
const MONO = 8;

const ASTERISK = 0x2a;
const UNDERSCORE = 0x5f;
const TILDE = 0x7e;
const BACKTICK = 0x60;

/** Before the first code point and after the last. In no set below, which is the point. */
const OUTSIDE = -1;

function styleOf(point: number): number {
	switch (point) {
		case ASTERISK:
			return BOLD;
		case UNDERSCORE:
			return ITALIC;
		case TILDE:
			return STRIKE;
		case BACKTICK:
			return MONO;
		default:
			return 0;
	}
}

const WHITESPACE = new Set([
	0x09, 0x0a, 0x0b, 0x0c, 0x0d, 0x20, 0xa0, 0x1680, 0x2000, 0x2001, 0x2002,
	0x2003, 0x2004, 0x2005, 0x2006, 0x2007, 0x2008, 0x2009, 0x200a, 0x2028,
	0x2029, 0x202f, 0x205f, 0x3000,
]);

const LINE_BREAKS = new Set([0x0a, 0x0d]);

const OPENING_FLANK = new Set([
	0x28, 0x5b, 0x7b, 0x3c, 0x22, 0x27, 0x201c, 0x2018, 0x2a, 0x5f, 0x7e, 0x60,
]);

const CLOSING_FLANK = new Set([
	0x2e, 0x2c, 0x3b, 0x3a, 0x21, 0x3f, 0x2d, 0x29, 0x5d, 0x7d, 0x3e, 0x22, 0x27,
	0x201d, 0x2019, 0x2026, 0x2014, 0x2013, 0x0964, 0x0965, 0x2a, 0x5f, 0x7e,
	0x60,
]);

const URL_STOP = new Set([
	...WHITESPACE,
	0x3c,
	0x3e,
	0x22,
	0x27,
	0x200e,
	0x200f,
	0x202a,
	0x202b,
	0x202c,
	0x202d,
	0x202e,
	0x2066,
	0x2067,
	0x2068,
	0x2069,
]);

const URL_TRIM = new Set([
	0x2e, 0x2c, 0x3b, 0x3a, 0x21, 0x3f, 0x29, 0x5d, 0x7d, 0x27, 0x22, 0x2a, 0x5f,
	0x7e, 0x60,
]);

/**
 * ASCII-only lower-casing for the scheme test. `String.toLowerCase()` is not usable here: it
 * can change a string's LENGTH (U+0130 becomes two code points), and every index in this file
 * would then point one place to the left of what it names.
 */
function lowerAscii(point: number): number {
	return point >= 0x41 && point <= 0x5a ? point + 0x20 : point;
}

/** `http` — the four code points the scheme test opens with. */
const HTTP = [0x68, 0x74, 0x74, 0x70];

interface MarkerPair {
	open: number;
	close: number;
}

export function parse(body: string): Run[] {
	return analyse(body, urlRuns(body), null);
}

export function urlRuns(body: string): Array<[number, number]> {
	const at = (index: number): number =>
		index >= 0 && index < body.length ? body.charCodeAt(index) : OUTSIDE;
	const runs: Array<[number, number]> = [];
	for (let index = 0; index < body.length; ) {
		const scheme = schemeLengthAt(at, index);
		if (scheme === 0) {
			index += 1;
			continue;
		}
		let end = index + scheme;
		while (end < body.length && !URL_STOP.has(at(end))) end += 1;
		// Where the NEXT search resumes: the untrimmed end, so runs cannot overlap. The
		// trimmed tail is punctuation only and can hold no second scheme, so this loses
		// nothing.
		const resume = end;
		while (end > index && URL_TRIM.has(at(end - 1))) end -= 1;
		runs.push([index, end]);
		index = resume;
	}
	return runs;
}

/**
 * The scheme test: `http://` or `https://`, case-insensitively, at `index`. Zero when there is
 * none. No left boundary, matching the server's own detector.
 */
function schemeLengthAt(at: (index: number) => number, index: number): number {
	for (let step = 0; step < HTTP.length; step += 1) {
		if (lowerAscii(at(index + step)) !== HTTP[step]) return 0;
	}
	let after = index + HTTP.length;
	if (lowerAscii(at(after)) === 0x73) after += 1; // the optional `s`
	if (at(after) !== 0x3a) return 0; // `:`
	if (at(after + 1) !== 0x2f) return 0; // `/`
	if (at(after + 2) !== 0x2f) return 0; // `/`
	return after + 3 - index;
}

/** The runs AND the URL runs, from one pass — the bubble's renderer. */
export function parseWithLinks(body: string): {
	runs: Run[];
	links: Array<[number, number]>;
} {
	const urls = urlRuns(body);
	const pairs: MarkerPair[] = [];
	const runs = analyse(body, urls, pairs);
	if (urls.length === 0) return { runs, links: [] };
	const markers = pairs.flatMap((pair) => [pair.open, pair.close]);
	const before = (offset: number) =>
		markers.filter((marker) => marker < offset).length;
	return {
		runs,
		links: urls.map(([start, end]) => {
			const shift = before(start);
			return [start - shift, end - shift];
		}),
	};
}

/**
 * Whether the body reads `open` and `close` as one span's marker pair — the composer's
 * question, answered by the same parse the bubble is drawn from.
 *
 * {@link toggleMarker} is the only caller and it asks twice per press: once about the
 * characters just outside the selection and once about its first and last. Both have to be
 * asked of the whole body rather than of the selection, because the facts that decide them are
 * not inside it: `a*b*c` with `b` selected has a marker on each side and no span at all, and
 * `https://ex.com/x*b*` has two markers that style nothing because they sit in an opaque URL
 * run named by a scheme further left. A parse of `b` on its own says "one bold run" to both.
 */
export function isMarkerPair(
	body: string,
	open: number,
	close: number,
	marker: string,
): boolean {
	if (open < 0 || close <= open || close >= body.length) return false;
	if (body[open] !== marker || body[close] !== marker) return false;
	const pairs: MarkerPair[] = [];
	analyse(body, urlRuns(body), pairs);
	return pairs.some((pair) => pair.open === open && pair.close === close);
}

/**
 * The parse itself. `urls` is {@link urlRuns}' answer for this body, passed in so a caller
 * that also draws the links computes it once. `pairs` is an optional collector for the marker
 * offsets of every span found; a caller that wants runs and nothing else passes null, so the
 * cost of carrying it is one null check per span. The offsets cannot be recovered from the run
 * list afterwards — a run carries the text a span holds, never where its markers were.
 */
function analyse(
	body: string,
	urls: ReadonlyArray<[number, number]>,
	pairs: MarkerPair[] | null,
): Run[] {
	// D-EMPTY: `parse("")` is `[]`, never a single empty run, so a caption-less attachment
	// renders nothing rather than an empty styled node.
	if (body.length === 0) return [];

	const points: number[] = [];
	const offsets: number[] = [];
	for (let unit = 0; unit < body.length; ) {
		const point = body.codePointAt(unit) ?? 0;
		points.push(point);
		offsets.push(unit);
		unit += point > 0xffff ? 2 : 1;
	}
	offsets.push(body.length);
	const length = points.length;

	const pointAt = (index: number): number => points[index] ?? OUTSIDE;
	const slice = (from: number, to: number): string =>
		body.slice(offsets[from] ?? body.length, offsets[to] ?? body.length);

	/*
	 * Step 1: mark the URL runs. Every code point inside one is opaque for the rest of the
	 * parse — it can neither open nor close — which is the whole of "a URL run is opaque".
	 */
	const opaque: boolean[] = new Array(length).fill(false);
	let point = 0;
	for (const [start, end] of urls) {
		while (point < length && (offsets[point] ?? body.length) < start)
			point += 1;
		while (point < length && (offsets[point] ?? body.length) < end) {
			opaque[point] = true;
			point += 1;
		}
	}

	/*
	 * The index of the first line break at or after each position, computed once from the
	 * right. A span may not contain one, so every closer search is bounded by it — and looking
	 * the bound up rather than re-scanning for it is what keeps a body full of never-closing
	 * openers from costing a second O(n) factor.
	 */
	const nextBreak: number[] = new Array(length + 1);
	nextBreak[length] = length;
	for (let index = length - 1; index >= 0; index -= 1) {
		nextBreak[index] = LINE_BREAKS.has(pointAt(index))
			? index
			: (nextBreak[index + 1] ?? length);
	}

	const runs: Run[] = [];
	/** The style set of the last run pushed, so D-MERGE is one comparison. */
	let lastStyles = -1;

	function emit(text: string, styles: number): void {
		// A run is never empty (D-MERGE), so an empty flush is simply not a run.
		if (text.length === 0) return;
		const previous = runs[runs.length - 1];
		if (previous && lastStyles === styles) {
			previous.text += text;
			return;
		}
		// Key order is `text`, `bold`, `italic`, `strike`, `mono` — the fixture's order, so a
		// failure prints two objects a reader can diff by eye.
		const run: Run = { text };
		if (styles & BOLD) run.bold = true;
		if (styles & ITALIC) run.italic = true;
		if (styles & STRIKE) run.strike = true;
		if (styles & MONO) run.mono = true;
		runs.push(run);
		lastStyles = styles;
	}

	/**
	 * D-DOUBLE: a marker touching another of the same character never opens and never closes.
	 * This is what makes `not bold` literal, and `23` and `~~x~~` with it.
	 */
	function touchingSame(index: number, marker: number): boolean {
		return pointAt(index - 1) === marker || pointAt(index + 1) === marker;
	}

	/**
	 * D-FLANK-BODY: flanking is judged against the neighbouring code points of the whole body,
	 * never of the enclosing span. That is what lets `_both_` work without a second rule about
	 * span edges — the inner `_` is preceded by `*`, which is in the opening set.
	 */
	function canOpen(index: number): boolean {
		const before = pointAt(index - 1);
		const opens =
			index === 0 || WHITESPACE.has(before) || OPENING_FLANK.has(before);
		// "…and is followed by a non-space". The end of the body is not a non-space, which is
		// why `* not bold *`'s trailing marker cannot open either.
		return opens && index + 1 < length && !WHITESPACE.has(pointAt(index + 1));
	}

	function canClose(index: number): boolean {
		if (index === 0 || WHITESPACE.has(pointAt(index - 1))) return false;
		const after = pointAt(index + 1);
		return (
			index + 1 === length || WHITESPACE.has(after) || CLOSING_FLANK.has(after)
		);
	}

	/**
	 * The bounds of the last search that failed, per marker — `[from, limit)`, a half-open
	 * range this parse has already proved holds no valid closer for that marker.
	 */
	const failed = new Map<number, [number, number]>();

	/**
	 * D-FIRST-CLOSER: the first valid same-character marker wins, chosen before the content is
	 * parsed. No backtracking — backtracking is where two implementations drift.
	 */
	function findCloser(from: number, marker: number, limit: number): number {
		const known = failed.get(marker);
		if (known && from + 1 >= known[0] && limit <= known[1]) return -1;
		for (let index = from + 1; index < limit; index += 1) {
			if (
				pointAt(index) === marker &&
				!opaque[index] &&
				!touchingSame(index, marker) &&
				canClose(index)
			) {
				return index;
			}
		}
		failed.set(marker, [from + 1, limit]);
		return -1;
	}

	function scan(from: number, to: number, styles: number): void {
		let bufferStart = from;
		let index = from;
		while (index < to) {
			const point = pointAt(index);
			const style = styleOf(point);
			if (
				style !== 0 &&
				!opaque[index] &&
				(styles & style) === 0 &&
				// D-MONO-ISOLATED: a backtick opens only when no style is active, so monospace
				// nests nothing and is nested in nothing.
				(point !== BACKTICK || styles === 0) &&
				!touchingSame(index, point) &&
				canOpen(index)
			) {
				const limit = Math.min(to, nextBreak[index + 1] ?? length);
				const closer = findCloser(index, point, limit);
				if (closer >= 0) {
					emit(slice(bufferStart, index), styles);
					pairs?.push({
						open: offsets[index] ?? 0,
						close: offsets[closer] ?? 0,
					});
					if (point === BACKTICK) {
						// Monospace content is emitted VERBATIM as one run: inside backticks
						// every other marker is literal, which is what the style is for.
						emit(slice(index + 1, closer), MONO);
					} else {
						scan(index + 1, closer, styles | style);
					}
					index = closer + 1;
					bufferStart = index;
					continue;
				}
			}
			// An unmatched marker is literal and stays exactly as typed — it is simply part of
			// the buffer, which is what keeps the buffer contiguous.
			index += 1;
		}
		emit(slice(bufferStart, to), styles);
	}

	scan(0, length, 0);
	return runs;
}
