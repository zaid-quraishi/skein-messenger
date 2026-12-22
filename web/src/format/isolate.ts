import { urlRuns } from "./parse";

/**
 * Every link in a body inside a left-to-right isolate, for the surfaces that draw message text
 * as a plain string.
 */
export function isolateLinks(text: string): string {
	const runs = linkRuns(text);
	if (runs.length === 0) return text;
	let out = "";
	let from = 0;
	for (const [start, end] of runs) {
		out += `${text.slice(from, start)}${LRI}${text.slice(start, end)}${PDI}`;
		from = end;
	}
	return out + text.slice(from);
}

/** U+2066 LEFT-TO-RIGHT ISOLATE and U+2069 POP DIRECTIONAL ISOLATE. */
export const LRI = "\u2066";
export const PDI = "\u2069";

export function linkRuns(text: string): Array<[number, number]> {
	const taken = urlRuns(text);
	const free = ([start, end]: [number, number]) =>
		taken.every(([from, to]) => end <= from || to <= start);
	const emails = [...text.matchAll(EMAIL)].map(range).filter(free);
	taken.push(...emails);
	const phones = [...text.matchAll(PHONE)]
		.filter((match) => {
			const digits = match[0].replace(/\D/g, "").length;
			return digits >= 7 && digits <= 15 && !DATE.test(match[0]);
		})
		.map(range)
		.filter(free);
	return [...taken, ...phones].sort((a, b) => a[0] - b[0]);
}

function range(match: RegExpMatchArray): [number, number] {
	const start = match.index ?? 0;
	return [start, start + match[0].length];
}

/**
 * Bounded and anchored: a local part cannot start inside another, and each part has RFC 5321's
 * length cap, so a long token with no `@` scans in linear time.
 */
const EMAIL =
	/(?<![A-Za-z0-9._%+-])[A-Za-z0-9._%+-]{1,64}@[A-Za-z0-9.-]{1,253}\.[A-Za-z]{2,63}/g;

/** A number neither starts nor ends inside a word, a `@handle` or an alphanumeric code. */
const PHONE = /(?<![\w@+])\+?\d[\d \-()]{5,}\d(?!\w)/g;

/**
 * Dates the phone pattern would read as a number: ISO, day-month-year (dashed or spaced), and
 * a year range. Whole-match, as Kotlin's `Regex.matches` is.
 */
const DATE =
	/^(?:\d{4}[- ]\d{1,2}[- ]\d{1,2}|\d{1,2}[- ]\d{1,2}[- ]\d{2,4}|\d{4} ?- ?\d{4})$/;
